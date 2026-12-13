package net.programmierecke.radiodroid2.station.live.metadata;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import com.squareup.picasso.Picasso;

import net.programmierecke.radiodroid2.station.live.metadata.lastfm.LfmMetadataSearcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

public final class TrackMetadataSearcher {
    private final LfmMetadataSearcher lastFm;
    private final MusicBrainz musicBrainz;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    // Main-thread only. Picasso caches images on disk, keep just two decoded covers here.
    private final LruCache<String, TrackMetadata> recent = new LruCache<>(2);
    private final Map<String, List<TrackMetadataCallback>> pending = new HashMap<>();

    public TrackMetadataSearcher(OkHttpClient httpClient) {
        lastFm = new LfmMetadataSearcher(httpClient);
        musicBrainz = new MusicBrainz(httpClient.newBuilder().callTimeout(9, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).build());
    }

    public void fetchTrackMetadata(String apiKey, String artist, String track, TrackMetadataCallback callback) {
        String key = apiKey == null ? "" : apiKey.trim();
        String id = artist.trim() + "\n" + track.trim() + "\n" + !key.isEmpty();
        TrackMetadata cached = recent.get(id);
        if (cached != null) {
            callback.onSuccess(cached);
            return;
        }
        List<TrackMetadataCallback> listeners = pending.get(id);
        if (listeners != null) {
            listeners.add(callback);
            return;
        }
        listeners = new ArrayList<>();
        listeners.add(callback);
        pending.put(id, listeners);
        worker.execute(() -> {
            try {
                for (String url : musicBrainz.find(artist.trim(), track.trim())) {
                    if (load(id, url)) return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                finish(id, null);
                return;
            } catch (IOException | RuntimeException ignored) {
                // An unavailable index or malformed response should not interrupt playback.
            }
            if (!useLastFm(key)) {
                finish(id, null);
                return;
            }
            lastFm.fetchTrackMetadata(key, artist, track, new TrackMetadataCallback() {
                @Override public void onFailure(FailureType failureType) { finish(id, null); }
                @Override public void onSuccess(TrackMetadata data) {
                    worker.execute(() -> {
                        for (TrackMetadata.AlbumArt art : data.getAlbumArts()) {
                            if (art.url != null && art.url.startsWith("https://") && load(id, art.url)) return;
                        }
                        finish(id, null);
                    });
                }
            });
        });
    }

    static boolean useLastFm(String key) {
        return key != null && !key.trim().isEmpty();
    }

    private boolean load(String id, String url) {
        try {
            Bitmap image = Picasso.get().load(url).resize(500, 500).centerInside().onlyScaleDown().get();
            if (image == null) return false;
            TrackMetadata result = new TrackMetadata();
            result.cover = image;
            result.setAlbumArts(Collections.singletonList(
                    new TrackMetadata.AlbumArt(TrackMetadata.AlbumArtSize.EXTRA_LARGE, url)));
            finish(id, result);
            return true;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private void finish(String id, TrackMetadata result) {
        main.post(() -> {
            List<TrackMetadataCallback> listeners = pending.remove(id);
            if (listeners == null) return;
            if (result != null) recent.put(id, result);
            for (TrackMetadataCallback listener : listeners) {
                if (result == null) listener.onFailure(TrackMetadataCallback.FailureType.UNRECOVERABLE);
                else listener.onSuccess(result);
            }
        });
    }
}
