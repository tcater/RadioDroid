package net.programmierecke.radiodroid2.station.live.metadata;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import net.programmierecke.radiodroid2.R;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Interceptor;
import okhttp3.Response;

/** Private, bounded, serial log. Never record request URLs, headers or network identifiers. */
public final class ArtworkDiagnostics implements Interceptor {
    private final Context app;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private SQLiteDatabase db;
    private long lastCleanup;
    private static final long WEEK = 7L * 86400000L;

    public ArtworkDiagnostics(Context context) {
        app = context.getApplicationContext();
        io.execute(() -> {
            try {
                File file = new File(ContextCompat.getNoBackupFilesDir(app), "artwork.db");
                db = SQLiteDatabase.openOrCreateDatabase(file, null);
                db.execSQL("CREATE TABLE IF NOT EXISTS events (ts INTEGER, ref TEXT, kind TEXT, detail TEXT, network TEXT)");
                prune();
            } catch (RuntimeException e) {
                db = null;
                Log.w("RadioDroidArt", "Diagnostics unavailable");
            }
        });
    }

    private void prune() {
        lastCleanup = System.currentTimeMillis();
        db.delete("events", "ts < ?", new String[]{Long.toString(lastCleanup - WEEK)});
        db.execSQL("DELETE FROM events WHERE rowid <= (SELECT max(rowid) FROM events) - 50000");
    }

    private String network() {
        try {
            ConnectivityManager m = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT >= 23) {
                Network n = m.getActiveNetwork();
                if (n == null) return "offline";
                NetworkCapabilities c = m.getNetworkCapabilities(n);
                if (c == null) return "unknown";
                String type = c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "VPN"
                        : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular"
                        : c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi" : "other";
                return type + (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        ? " validated" : " unvalidated");
            }
            NetworkInfo i = m.getActiveNetworkInfo();
            return i == null ? "offline" : i.getTypeName();
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    static String clean(String s) {
        if (s == null) return "";
        return s.substring(0, Math.min(512, s.length())).replaceAll("[\\p{Cntrl}]+", " ")
                .replaceAll("(?i)(?:https?://|www\\.)\\S+", "[link]");
    }

    public void event(String ref, String kind, String detail) {
        long time = System.currentTimeMillis();
        io.execute(() -> {
            if (db == null) return;
            try {
                if (time - lastCleanup > 3600000L) prune();
                db.execSQL("INSERT INTO events VALUES (?,?,?,?,?)",
                        new Object[]{time, ref, kind, clean(detail), network()});
            } catch (RuntimeException e) {
                Log.w("RadioDroidArt", "Skipped diagnostic event");
            }
        });
    }

    static String provider(String host) {
        if ("musicbrainz.org".equals(host)) return "MusicBrainz";
        if ("coverartarchive.org".equals(host)) return "CoverArtArchive";
        if ("api.deezer.com".equals(host)) return "Deezer";
        if (host.endsWith(".dzcdn.net")) return "DeezerCover";
        if ("ws.audioscrobbler.com".equals(host) || host.endsWith(".last.fm")) return "Last.fm";
        return null;
    }

    @Override public Response intercept(Chain chain) throws IOException {
        String source = provider(chain.request().url().host());
        if (source == null) return chain.proceed(chain.request());
        long start = System.nanoTime();
        String result = "error";
        try {
            Response response = chain.proceed(chain.request());
            result = "HTTP " + response.code() + (response.networkResponse() == null ? " cached" : "");
            return response;
        } catch (IOException failure) {
            result = failure.getClass().getSimpleName();
            throw failure;
        } finally {
            event("-", "HTTP", source + " " + result + " " + ((System.nanoTime() - start) / 1000000) + "ms");
        }
    }

    static String summary(int hits, int misses, int cancelled, int skipped) {
        int completed = hits + misses;
        String rate = completed == 0 ? "n/a" : String.format(Locale.US, "%.1f%%", 100.0 * hits / completed);
        return hits + "/" + completed + " completed lookups found art (" + rate + "). "
                + cancelled + " cancelled, " + skipped + " missing artist/title.";
    }

    private String totals() {
        if (db == null) return "Diagnostics unavailable";
        prune();
        try (Cursor c = db.rawQuery("SELECT sum(kind='HIT'), sum(kind='MISS'), sum(kind='CANCEL'), sum(kind='SKIP') FROM events", null)) {
            c.moveToFirst();
            return summary(c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3));
        }
    }

    public interface SummaryListener { void show(String summary); }

    public void readSummary(SummaryListener listener) {
        io.execute(() -> {
            try {
                String result = totals();
                new Handler(Looper.getMainLooper()).post(() -> listener.show(result));
            } catch (RuntimeException e) {
                Log.w("RadioDroidArt", "Cannot read totals");
            }
        });
    }

    public void export(Uri destination) {
        io.execute(() -> {
            int message;
            try {
                write(destination);
                message = R.string.art_export_ok;
            } catch (IOException | RuntimeException e) {
                message = R.string.art_export_failed;
            }
            final int toast = message;
            new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, toast, Toast.LENGTH_LONG).show());
        });
    }

    private void write(Uri destination) throws IOException {
        if (db == null) throw new IOException();
        String summary = totals();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US);
        OutputStream stream = app.getContentResolver().openOutputStream(destination, "wt");
        if (stream == null) throw new IOException();
        try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(stream, "UTF-8"));
             Cursor c = db.rawQuery("SELECT * FROM events ORDER BY rowid", null)) {
            out.write("RadioDroid Auto " + app.getString(R.string.GIT_HASH) + " | last seven days\n" + summary + "\n");
            out.write("Local time\tLookup\tEvent\tDetail\tDefault connection\n");
            while (c.moveToNext()) {
                out.write(format.format(new Date(c.getLong(0))));
                for (int i = 1; i <= 4; i++) out.write("\t" + c.getString(i));
                out.newLine();
            }
        }
    }
}
