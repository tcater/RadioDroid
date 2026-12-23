package net.programmierecke.radiodroid2.station.live.metadata;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import net.programmierecke.radiodroid2.R;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Opt-in, local-only stream diagnostics. No audio, request headers or full URLs. */
public final class StreamMetadataDiagnostics {
    public static final String PREF = "stream_metadata_diagnostics";
    public static final String MUTE_PREF = "stream_mute_inserted_ads";
    private static final long WEEK = 7L * 86400000L;
    private static final int MAX_ROWS = 10000;
    private static final Pattern MOUNT = Pattern.compile("^(ARN_WSFM(?:AAC)?|CAI_4CA(?:AAC)?)(?:_SC|\\.aac|\\.mp3)?$", Pattern.CASE_INSENSITIVE);
    private static StreamMetadataDiagnostics instance;
    private final Context app;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private SQLiteDatabase db;
    private long rowsSincePrune;

    public static synchronized StreamMetadataDiagnostics get(Context context) {
        if (instance == null) instance = new StreamMetadataDiagnostics(context.getApplicationContext());
        return instance;
    }

    private StreamMetadataDiagnostics(Context context) {
        app = context;
        io.execute(() -> {
            try {
                db = SQLiteDatabase.openOrCreateDatabase(new File(ContextCompat.getNoBackupFilesDir(app), "stream-metadata.db"), null);
                db.execSQL("CREATE TABLE IF NOT EXISTS events (ts INTEGER, session TEXT, source TEXT, kind TEXT, detail TEXT)");
                prune();
            } catch (RuntimeException e) {
                db = null;
                Log.w("RadioDroidStream", "Diagnostics unavailable");
            }
        });
    }

    private void prune() {
        db.delete("events", "ts < ?", new String[]{Long.toString(System.currentTimeMillis() - WEEK)});
        db.execSQL("DELETE FROM events WHERE rowid <= (SELECT max(rowid) FROM events) - " + MAX_ROWS);
        rowsSincePrune = 0;
    }

    static String clean(String detail) {
        if (detail == null) return "";
        String sanitized = detail.replaceAll("(?i)(?:https?://|www\\.)[^\\s\"'<>]+", "[link]")
                .replaceAll("[\\p{Cntrl}]+", " ");
        return sanitized.substring(0, Math.min(4096, sanitized.length()));
    }

    static String mount(HttpUrl url) {
        if (url == null) return null;
        String host = url.host();
        if (!host.equals("playerservices.streamtheworld.com") && !host.endsWith(".live.streamtheworld.com")) return null;
        java.util.List<String> segments = url.pathSegments();
        if (segments.isEmpty()) return null;
        Matcher m = MOUNT.matcher(segments.get(segments.size() - 1));
        return m.matches() ? m.group(1) : null;
    }

    /** Only progressive stations with recognized, timed sideband metadata are supported. */
    public static String fillerStation(String streamUrl) {
        String name = mount(HttpUrl.parse(streamUrl));
        if (name == null) return null;
        return name.toUpperCase(Locale.US).replaceFirst("AAC$", "");
    }

    static HttpUrl metadataUrl(HttpUrl finalAudioUrl, String mount, String id) {
        if (finalAudioUrl == null || !finalAudioUrl.host().endsWith(".live.streamtheworld.com")
                || !mount.equalsIgnoreCase(mount(finalAudioUrl))) return null;
        return finalAudioUrl.newBuilder().encodedPath("/" + mount + "_SBM")
                .query(null).fragment(null).addQueryParameter("sbmid", id).build();
    }

    public interface CueListener {
        void onConnection(Probe probe);
        void onCue(Probe probe, TritonCue cue);
        void onClose(Probe probe);
    }

    public Session begin(String streamUrl, boolean hls, CueListener cueListener) {
        boolean logging = PreferenceManager.getDefaultSharedPreferences(app).getBoolean(PREF, false);
        HttpUrl url = HttpUrl.parse(streamUrl);
        String name = mount(url);
        String source = name != null ? name : (url != null && url.host().equals("ais-arn.streamguys1.com") ? "StreamGuys ARN" : "other stream");
        if (!logging && (hls || name == null)) return null;
        Session session = new Session(this, source, hls, cueListener, logging);
        session.event("START", hls ? "HLS" : "progressive");
        return session;
    }

    private void writeEvent(String session, String source, String kind, String detail) {
        long time = System.currentTimeMillis();
        String safeDetail = clean(detail);
        io.execute(() -> {
            if (db == null) return;
            try {
                db.execSQL("INSERT INTO events VALUES (?,?,?,?,?)", new Object[]{time, session, source, kind, safeDetail});
                if (++rowsSincePrune >= 100) prune();
            } catch (RuntimeException e) {
                Log.w("RadioDroidStream", "Skipped diagnostic event");
            }
        });
    }

    public void export(Uri destination) {
        io.execute(() -> {
            int message;
            try {
                if (db == null) throw new IOException();
                prune();
                OutputStream stream = app.getContentResolver().openOutputStream(destination, "wt");
                if (stream == null) throw new IOException();
                SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US);
                try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(stream, "UTF-8"));
                     Cursor c = db.rawQuery("SELECT * FROM events ORDER BY rowid", null)) {
                    out.write("RadioDroid " + app.getString(R.string.GIT_HASH) + " | Stream metadata diagnostics\n");
                    out.write("Local time\tSession\tSource\tEvent\tDetail\n");
                    while (c.moveToNext()) {
                        out.write(format.format(new Date(c.getLong(0))));
                        for (int i = 1; i <= 4; i++) out.write("\t" + c.getString(i));
                        out.newLine();
                    }
                }
                message = R.string.stream_diag_saved;
            } catch (IOException | RuntimeException e) {
                message = R.string.stream_diag_failed;
            }
            final int toast = message;
            new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, toast, Toast.LENGTH_LONG).show());
        });
    }

    public static final class Session {
        private final StreamMetadataDiagnostics log;
        private final String id = UUID.randomUUID().toString().substring(0, 8);
        private final String source;
        private final boolean hls;
        private final boolean logging;
        private final CueListener cueListener;
        private volatile boolean closed;

        Session(StreamMetadataDiagnostics log, String source, boolean hls, CueListener cueListener, boolean logging) {
            this.log = log;
            this.source = source;
            this.hls = hls;
            this.logging = logging;
            this.cueListener = cueListener;
        }

        public void event(String kind, String detail) {
            if (!closed && logging) log.writeEvent(id, source, kind, detail);
        }

        public void end(String reason) {
            event("END", reason);
            closed = true;
        }

        public Probe probe(HttpUrl url) {
            String name = mount(url);
            if (closed || hls || name == null || url.queryParameter("sbmid") != null) return null;
            return new Probe(this, url, name);
        }
    }

    /** A fresh sideband UUID per audio connection; cancellation follows the data source. */
    public static final class Probe {
        private final Session log;
        private final String mount;
        private final String id = UUID.randomUUID().toString();
        public final HttpUrl requestUrl;
        private Call call;
        private volatile boolean closed;

        Probe(Session log, HttpUrl audioUrl, String mount) {
            this.log = log;
            this.mount = mount;
            requestUrl = audioUrl.newBuilder().addQueryParameter("sbmid", id).build();
        }

        public boolean isActiveFor(Session session) {
            return log == session && !closed && !log.closed;
        }

        public synchronized void connect(OkHttpClient client, HttpUrl finalAudioUrl) {
            if (closed || call != null) return;
            HttpUrl endpoint = metadataUrl(finalAudioUrl, mount, id);
            if (endpoint == null || !id.equals(finalAudioUrl.queryParameter("sbmid"))) {
                log.event("SBM_UNAVAILABLE", "No matching resolved Triton connection");
                return;
            }
            log.event("SBM_CONNECT", "Opening metadata endpoint for " + mount);
            if (log.cueListener != null) log.cueListener.onConnection(this);
            // The event stream is intentionally long-lived. Cancel it when audio closes.
            call = client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).followRedirects(false).followSslRedirects(false)
                    .build().newCall(new Request.Builder().url(endpoint).header("Accept", "text/event-stream").build());
            call.enqueue(new Callback() {
                @Override public void onFailure(Call c, IOException e) {
                    if (!c.isCanceled()) log.event("SBM_ERROR", e.getClass().getSimpleName());
                    close();
                }

                @Override public void onResponse(Call c, Response response) {
                    try (Response r = response) {
                        log.event("SBM_HTTP", Integer.toString(r.code()));
                        if (!r.isSuccessful() || r.body() == null) return;
                        SseEventAssembler assembler = new SseEventAssembler();
                        while (!c.isCanceled() && !r.body().source().exhausted()) {
                            String line = r.body().source().readUtf8LineStrict(16384);
                            String event = assembler.accept(line);
                            if (event == null || closed || log.closed) continue;
                            log.event("SBM_EVENT", event);
                            try {
                                TritonCue cue = TritonCue.parse(event);
                                if (cue != null && cue.isTimedCue() && log.cueListener != null) {
                                    log.cueListener.onCue(Probe.this, cue);
                                }
                            } catch (RuntimeException malformed) {
                                log.event("SBM_PARSE_ERROR", malformed.getClass().getSimpleName());
                            }
                        }
                        if (!c.isCanceled()) log.event("SBM_END", "Server closed event stream");
                    } catch (IOException | RuntimeException e) {
                        if (!c.isCanceled()) log.event("SBM_ERROR", e.getClass().getSimpleName());
                    } finally {
                        close();
                    }
                }
            });
        }

        public synchronized void close() {
            if (closed) return;
            closed = true;
            if (call != null) call.cancel();
            if (log.cueListener != null) log.cueListener.onClose(this);
        }
    }
}
