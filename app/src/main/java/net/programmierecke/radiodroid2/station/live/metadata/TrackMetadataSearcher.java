package net.programmierecke.radiodroid2.station.live.metadata;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;

import com.squareup.picasso.Picasso;
import com.squareup.picasso.Target;

import net.programmierecke.radiodroid2.station.live.metadata.lastfm.LfmMetadataSearcher;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

public final class TrackMetadataSearcher {
    private static final String TAG = "RadioDroidArt";
    private static final long[] DELAYS = {10000, 30000, 60000};
    private final LfmMetadataSearcher lastFm;
    private final MusicBrainz musicBrainz;
    private final SharedPreferences saved, prefs;
    private final ArtworkDiagnostics diagnostics;
    private final DeezerSearch deezer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LruCache<String, TrackMetadata> recent = new LruCache<>(2);
    private Lookup current;

    public TrackMetadataSearcher(OkHttpClient httpClient, SharedPreferences saved,
                                 ArtworkDiagnostics diagnostics, SharedPreferences prefs) {
        this.diagnostics = diagnostics;
        this.prefs = prefs;
        deezer = new DeezerSearch(httpClient.newBuilder().callTimeout(7, TimeUnit.SECONDS).build());
        this.saved = saved;
        lastFm = new LfmMetadataSearcher(httpClient);
        musicBrainz = new MusicBrainz(httpClient.newBuilder().callTimeout(9, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).build());
    }

    static boolean useLastFm(String key) {
        return key != null && !key.trim().isEmpty();
    }

    static long retryDelay(int attempt, long cooldown) {
        return attempt >= DELAYS.length ? -1 : Math.max(DELAYS[attempt], cooldown);
    }

    // The service owns the sole lookup. UI readers never trigger network requests.
    public Bitmap currentCover(String artist, String track) {
        if (current == null || !current.artist.equals(artist) || !current.track.equals(track)) return null;
        return current.image;
    }

    public void clearCurrent() {
        Lookup old = current;
        current = null;
        if (old == null) return;
        main.removeCallbacks(old.retryTask);
        if (old.search != null) old.search.cancel(true);
        musicBrainz.cancel();
        deezer.cancel();
        old.end("CANCEL", "playback changed");
        if (old.target != null) Picasso.get().cancelRequest(old.target);
    }

    public void fetchTrackMetadata(String apiKey, String station, String artist, String track, TrackMetadataCallback listener) {
        clearCurrent();
        String key = apiKey == null ? "" : apiKey.trim();
        String id = UUID.nameUUIDFromBytes((artist.trim() + "\n" + track.trim() + "\n" + useLastFm(key)
                + (prefs.getBoolean("art_deezer", true) ? "" : "-no-deezer"))
                .getBytes(Charset.forName("UTF-8"))).toString();
        current = new Lookup(id, key, artist, track, listener);
        diagnostics.event(current.ref, "START", station + " | " + artist + " - " + track);
        TrackMetadata cached = recent.get(id);
        if (cached != null) current.finish(cached);
        else current.start();
    }

    private final class Lookup {
        final String id, key, artist, track;
        final TrackMetadataCallback listener;
        final Runnable retryTask = this::start;
        int attempt;
        boolean triedLastFm, triedDeezer, finished;
        String source = "memory";
        final long started = android.os.SystemClock.elapsedRealtime();
        final String ref = UUID.randomUUID().toString().substring(0, 8);

        void end(String kind, String detail) {
            if (finished) return;
            finished = true;
            diagnostics.event(ref, kind, detail + " " + (android.os.SystemClock.elapsedRealtime() - started) + "ms");
        }
        List<String> candidates = Collections.emptyList();
        Future<?> search;
        Target target;
        Bitmap image;

        Lookup(String id, String key, String artist, String track, TrackMetadataCallback listener) {
            this.id = id;
            this.key = key;
            this.artist = artist;
            this.track = track;
            this.listener = listener;
        }

        void log(String message) {
            diagnostics.event(ref, "STEP", (attempt + 1) + " " + message);
            Log.d(TAG, ref + " attempt " + (attempt + 1) + ": " + message);
        }

        boolean active() { return current == this && listener.isActive(); }

        void start() {
            if (!active()) return;
            String url = attempt == 0 ? saved.getString(id, null) : null;
            if (url != null) load(Collections.singletonList(url), 0, this::searchIndex);
            else searchIndex();
        }

        void searchIndex() {
            if (!active()) return;
            if (!candidates.isEmpty()) {
                tryCovers();
                return;
            }
            search = worker.submit(() -> {
                try {
                    List<String> urls = musicBrainz.find(artist.trim(), track.trim());
                    main.post(() -> {
                        if (!active()) return;
                        candidates = urls;
                        tryCovers();
                    });
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException | RuntimeException e) {
                    log("search unavailable: " + e.getClass().getSimpleName());
                    main.post(this::fallback);
                }
            });
        }

        void tryCovers() {
            log("MusicBrainz candidates: " + candidates.size());
            load(MusicBrainz.window(candidates, attempt), 0, this::fallback);
        }

        void fallback() {
            if (!active()) return;
            if (!triedDeezer && prefs.getBoolean("art_deezer", true)) {
                triedDeezer = true;
                search = worker.submit(() -> {
                    try {
                        List<String> urls = deezer.find(artist, track);
                        main.post(() -> {
                            if (!active()) return;
                            log("Deezer candidates: " + urls.size());
                            load(urls, 0, this::fallback);
                        });
                    } catch (IOException | RuntimeException e) {
                        log("Deezer unavailable: " + e.getClass().getSimpleName());
                        main.post(this::fallback);
                    }
                });
                return;
            }
            if (!useLastFm(key) || triedLastFm) {
                retry();
                return;
            }
            triedLastFm = true;
            lastFm.fetchTrackMetadata(key, artist, track, new TrackMetadataCallback() {
                @Override public void onFailure(FailureType failure) { main.post(Lookup.this::retry); }
                @Override public void onSuccess(TrackMetadata data) {
                    List<String> urls = new ArrayList<>();
                    for (TrackMetadata.AlbumArt art : data.getAlbumArts()) {
                        if (art.url != null && art.url.startsWith("https://")) urls.add(art.url);
                    }
                    main.post(() -> load(urls, 0, Lookup.this::retry));
                }
            });
        }

        void retry() {
            if (!active()) return;
            long delay = retryDelay(attempt, candidates.isEmpty() ? musicBrainz.waitMillis() : 0);
            if (delay < 0) {
                end("MISS", "no usable artwork");
                listener.onFailure(TrackMetadataCallback.FailureType.UNRECOVERABLE);
                return;
            }
            log("retry in " + delay + " ms");
            attempt++;
            main.postDelayed(retryTask, delay);
        }

        // Picasso downloads asynchronously. A station change detaches the old target
        // immediately, even if the previous cover server is taking a long time.
        void load(List<String> urls, int index, Runnable exhausted) {
            if (!active()) return;
            if (index >= urls.size()) {
                exhausted.run();
                return;
            }
            String url = urls.get(index);
            okhttp3.HttpUrl parsed = okhttp3.HttpUrl.parse(url);
            String provider = parsed == null ? null : ArtworkDiagnostics.provider(parsed.host());
            source = provider == null ? "other cover" : provider;
            target = new Target() {
                @Override public void onBitmapLoaded(Bitmap bitmap, Picasso.LoadedFrom from) {
                    if (!active() || target != this) return;
                    target = null;
                    TrackMetadata result = new TrackMetadata();
                    result.cover = bitmap;
                    result.setAlbumArts(Collections.singletonList(
                            new TrackMetadata.AlbumArt(TrackMetadata.AlbumArtSize.EXTRA_LARGE, url)));
                    worker.execute(() -> {
                        if (!saved.contains(id) && saved.getAll().size() >= 500) {
                            saved.edit().remove(saved.getAll().keySet().iterator().next()).apply();
                        }
                        saved.edit().putString(id, url).apply();
                    });
                    log("cover decoded from " + from);
                    finish(result);
                }

                @Override public void onBitmapFailed(Exception e, Drawable error) {
                    if (!active() || target != this) return;
                    target = null;
                    log(source + " failed " + index + " " + (e == null ? "" : e.getClass().getSimpleName()));
                    load(urls, index + 1, exhausted);
                }

                @Override public void onPrepareLoad(Drawable placeholder) {}
            };
            Picasso.get().load(url).resize(500, 500).centerInside().onlyScaleDown()
                    .priority(Picasso.Priority.HIGH).into(target);
        }

        void finish(TrackMetadata result) {
            if (!active()) return;
            end("HIT", source);
            image = result.getCover();
            recent.put(id, result);
            listener.onSuccess(result);
        }
    }
}
