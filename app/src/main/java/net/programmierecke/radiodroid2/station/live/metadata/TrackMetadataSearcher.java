package net.programmierecke.radiodroid2.station.live.metadata;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;

import com.squareup.picasso.Picasso;

import net.programmierecke.radiodroid2.station.live.metadata.lastfm.LfmMetadataSearcher;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

public final class TrackMetadataSearcher {
    private static final String TAG = "RadioDroidArt";
    private static final long[] DELAYS = {10000, 30000, 60000};
    private final LfmMetadataSearcher lastFm;
    private final MusicBrainz musicBrainz;
    private final SharedPreferences saved;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LruCache<String, TrackMetadata> recent = new LruCache<>(2);
    private final Map<String, Lookup> pending = new HashMap<>();

    public TrackMetadataSearcher(OkHttpClient httpClient, SharedPreferences saved) {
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

    // The phone and media session share a lookup, including its scheduled retries.
    public void fetchTrackMetadata(String apiKey, String artist, String track, TrackMetadataCallback listener) {
        String key = apiKey == null ? "" : apiKey.trim();
        String id = UUID.nameUUIDFromBytes((artist.trim() + "\n" + track.trim() + "\n" + useLastFm(key))
                .getBytes(Charset.forName("UTF-8"))).toString();
        TrackMetadata cached = recent.get(id);
        if (cached != null) {
            listener.onSuccess(cached);
            return;
        }
        Lookup lookup = pending.get(id);
        if (lookup == null) {
            lookup = new Lookup(id, key, artist.trim(), track.trim());
            pending.put(id, lookup);
            lookup.listeners.add(listener);
            lookup.start();
        } else {
            lookup.listeners.add(listener);
        }
    }

    private final class Lookup {
        final String id, key, artist, track;
        final List<TrackMetadataCallback> listeners = new ArrayList<>();
        int attempt;
        boolean triedLastFm;
        List<String> candidates = Collections.emptyList();

        Lookup(String id, String key, String artist, String track) {
            this.id = id;
            this.key = key;
            this.artist = artist;
            this.track = track;
        }

        void log(String message) {
            Log.d(TAG, id.substring(0, 8) + " attempt " + (attempt + 1) + ": " + message);
        }

        // Only read UI and service lifecycle state on the main thread.
        boolean active() {
            for (int i = listeners.size() - 1; i >= 0; i--) {
                if (!listeners.get(i).isActive()) listeners.remove(i);
            }
            if (!listeners.isEmpty()) return true;
            pending.remove(id);
            return false;
        }

        void start() {
            if (active()) worker.execute(this::search);
        }

        void search() {
            if (attempt == 0) {
                String url = saved.getString(id, null);
                if (url != null && load(url, "saved cover")) return;
            }
            try {
                if (candidates.isEmpty()) candidates = musicBrainz.find(artist, track);
                log("MusicBrainz candidates: " + candidates.size());
                for (String url : MusicBrainz.window(candidates, attempt)) {
                    if (load(url, "Cover Art Archive")) return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                main.post(() -> finish(null));
                return;
            } catch (IOException | RuntimeException e) {
                log("search unavailable: " + e.getClass().getSimpleName());
            }
            main.post(this::fallback);
        }

        void fallback() {
            if (!active()) return;
            if (!useLastFm(key) || triedLastFm) {
                retry();
                return;
            }
            triedLastFm = true;
            lastFm.fetchTrackMetadata(key, artist, track, new TrackMetadataCallback() {
                @Override public void onFailure(FailureType failure) { main.post(Lookup.this::retry); }
                @Override public void onSuccess(TrackMetadata data) {
                    worker.execute(() -> {
                        for (TrackMetadata.AlbumArt art : data.getAlbumArts()) {
                            if (art.url != null && art.url.startsWith("https://") && load(art.url, "Last.fm")) return;
                        }
                        main.post(Lookup.this::retry);
                    });
                }
            });
        }

        void retry() {
            if (!active()) return;
            long delay = retryDelay(attempt, candidates.isEmpty() ? musicBrainz.waitMillis() : 0);
            if (delay < 0) {
                log("no usable artwork");
                finish(null);
                return;
            }
            log("retry in " + delay + " ms");
            attempt++;
            main.postDelayed(this::start, delay);
        }

        boolean load(String url, String source) {
            try {
                Bitmap image = Picasso.get().load(url).resize(500, 500).centerInside().onlyScaleDown().get();
                if (image == null) {
                    log(source + " returned no image");
                    return false;
                }
                TrackMetadata result = new TrackMetadata();
                result.cover = image;
                result.setAlbumArts(Collections.singletonList(
                        new TrackMetadata.AlbumArt(TrackMetadata.AlbumArtSize.EXTRA_LARGE, url)));
                // Only keep successful URLs. The image bytes use Picasso's existing disk cache.
                if (!saved.contains(id) && saved.getAll().size() >= 500) {
                    saved.edit().remove(saved.getAll().keySet().iterator().next()).apply();
                }
                saved.edit().putString(id, url).apply();
                log(source + " decoded");
                main.post(() -> finish(result));
                return true;
            } catch (IOException | RuntimeException e) {
                log(source + " download/decode failed: " + e.getClass().getSimpleName());
                return false;
            }
        }

        void finish(TrackMetadata result) {
            pending.remove(id);
            if (result != null) recent.put(id, result);
            for (TrackMetadataCallback listener : listeners) {
                if (result == null) listener.onFailure(TrackMetadataCallback.FailureType.UNRECOVERABLE);
                else listener.onSuccess(result);
            }
        }
    }
}
