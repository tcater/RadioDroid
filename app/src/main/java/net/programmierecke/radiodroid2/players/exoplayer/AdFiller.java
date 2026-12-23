package net.programmierecke.radiodroid2.players.exoplayer;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.audio.AudioAttributes;
import net.programmierecke.radiodroid2.station.live.StreamLiveInfo;
import net.programmierecke.radiodroid2.station.live.metadata.StreamMetadataDiagnostics;
import net.programmierecke.radiodroid2.station.live.metadata.TritonCue;
import java.io.File;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Main-thread playback coordinator, with disk operations isolated on a single worker. */
final class AdFiller {
    static final String PREF = "stream_fill_inserted_ads";
    private static final int FADE_MS = 400;
    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor();
    private static FillerCache sharedCache;
    private static synchronized FillerCache cache(Context context) {
        if (sharedCache == null) {
            sharedCache = new FillerCache(new File(context.getCacheDir(), "ad-filler-v1"));
            IO.scheduleWithFixedDelay(() -> sharedCache.prune(System.currentTimeMillis()), 0, 1, TimeUnit.MINUTES);
        }
        return sharedCache;
    }

    interface Metadata {
        void show(StreamLiveInfo info);
        void restore();
    }

    final FillerFrames frames = new FillerFrames();
    private final Context context;
    private final Handler handler;
    private final String station;
    private final FillerCache cache;
    private final StreamMetadataDiagnostics.Session diagnostics;
    private final Metadata metadata;
    private TritonCue track;
    private long trackStart;
    private long previousCue = -1;
    private ExoPlayer playback, returningLive;
    private boolean active, presenting, closed, rampingIn;
    private float targetVolume;
    private int generation;
    private Runnable ramp;

    AdFiller(Context context, Handler handler, String station,
             StreamMetadataDiagnostics.Session diagnostics, Metadata metadata) {
        this.context = context.getApplicationContext();
        this.handler = handler;
        this.station = station;
        this.diagnostics = diagnostics;
        this.metadata = metadata;
        cache = cache(this.context);
    }

    private void event(String type, String detail) { if (diagnostics != null) diagnostics.event(type, detail); }

    void invalidateCapture() {
        track = null;
        frames.invalidate();
    }

    /** Only a subsequent timed cue can confirm the previous song's ending. */
    void onCue(TritonCue cue, long anchor, long position) {
        if (closed) return;
        long time = anchor + cue.timestampMs;
        if (time == previousCue) return;
        if (time < previousCue || anchor > 1000) { invalidateCapture(); return; }
        previousCue = time;
        if (track != null) {
            final TritonCue finished = track;
            track = null;
            long declared = trackDuration(finished);
            FillerFrames.Clip clip = frames.confirmedSong(trackStart, time, declared);
            if (clip != null) {
                long recorded = System.currentTimeMillis();
                IO.execute(() -> {
                    boolean saved = cache.store(station, finished.artist, finished.title, recorded, clip, System.currentTimeMillis());
                    event(saved ? "FILLER_CACHED" : "FILLER_CACHE_SKIPPED",
                            finished.artist + " - " + finished.title + " durationMs=" + clip.durationMs);
                });
            } else {
                event("FILLER_TRACK_REJECTED", finished.artist + " - " + finished.title);
            }
        }
        // A timestamp-zero cue can describe a song already playing when we joined.
        if (cue.hasTrack() && cue.timestampMs > 0 && trackDuration(cue) >= 30000
                && position - time <= 1500) {
            track = cue;
            trackStart = time;
        }
    }

    private static long trackDuration(TritonCue cue) {
        try {
            double duration = Double.parseDouble(cue.duration);
            if (duration < 30 || duration > 600) return 0;
            return Math.round(duration * 1000);
        } catch (NumberFormatException ignored) { return 0; }
    }

    boolean isPresenting() { return presenting; }
    boolean isReturning() { return returningLive != null; }

    void setVolume(float volume) {
        targetVolume = volume;
        if (playback != null && active && !rampingIn) playback.setVolume(volume);
    }

    void startBreak(float volume) {
        if (closed) return;
        stopImmediate();
        targetVolume = volume;
        active = true;
        event("FILLER_BREAK", "Selecting previously cached music");
        nextSong();
    }

    private void nextSong() {
        final int token = generation;
        IO.execute(() -> {
            FillerCache.Song song = cache.take(station, System.currentTimeMillis());
            handler.post(() -> {
                if (closed || !active || token != generation) return;
                if (song == null) { event("FILLER_EMPTY", "No unused confirmed track; keeping live audio muted"); return; }
                play(song);
            });
        });
    }

    private void play(FillerCache.Song song) {
        try {
            ExoPlayer secondary = new ExoPlayer.Builder(context).build();
            playback = secondary;
            secondary.setAudioAttributes(new AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA).build(), false);
            secondary.setVolume(0f);
            secondary.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (playback != secondary || !active) return;
                    if (state == Player.STATE_READY && !presenting) {
                        presenting = true;
                        metadata.show(new StreamLiveInfo(song.artist, song.title));
                        event("FILLER_PLAYING", song.artist + " - " + song.title
                                + " ageMs=" + (System.currentTimeMillis() - song.recorded));
                        fadeIn();
                    } else if (state == Player.STATE_ENDED) {
                        releaseSecondary();
                        nextSong();
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    if (playback != secondary || !active) return;
                    event("FILLER_ERROR", error.getErrorCodeName());
                    releaseSecondary();
                    nextSong();
                }
            });
            secondary.setMediaItem(MediaItem.fromUri(Uri.fromFile(song.audio)));
            secondary.prepare();
            secondary.setPlayWhenReady(true);
        } catch (RuntimeException failure) {
            event("FILLER_ERROR", failure.getClass().getSimpleName());
            releaseSecondary();
            nextSong();
        }
    }

    private void fadeIn() {
        cancelRamp();
        rampingIn = true;
        long start = SystemClock.elapsedRealtime();
        ramp = new Runnable() {
            @Override public void run() {
                if (!active || playback == null) { rampingIn = false; return; }
                float progress = Math.min(1f, (SystemClock.elapsedRealtime() - start) / (float) FADE_MS);
                playback.setVolume(targetVolume * progress);
                if (progress < 1f) handler.postDelayed(this, 40);
                else rampingIn = false;
            }
        };
        ramp.run();
    }

    /** Returns true when the live player's gain is being restored by a crossfade. */
    boolean endBreak(ExoPlayer live, float volume, boolean smooth) {
        boolean canFade = smooth && active && presenting && playback != null
                && playback.getPlaybackState() == Player.STATE_READY;
        active = false;
        generation++;
        cancelRamp();
        if (!canFade) {
            stopImmediate();
            return false;
        }
        presenting = false;
        metadata.restore();
        returningLive = live;
        targetVolume = volume;
        long start = SystemClock.elapsedRealtime();
        final float startingGain = playback.getVolume();
        ramp = new Runnable() {
            @Override public void run() {
                if (returningLive != live || playback == null) return;
                float progress = Math.min(1f, (SystemClock.elapsedRealtime() - start) / (float) FADE_MS);
                live.setVolume(targetVolume * progress);
                playback.setVolume(Math.min(startingGain, targetVolume) * (1f - progress));
                if (progress < 1f) handler.postDelayed(this, 40);
                else {
                    returningLive = null;
                    releaseSecondary();
                }
            }
        };
        event("FILLER_RETURN_LIVE", "Crossfade");
        ramp.run();
        return true;
    }

    private void cancelRamp() {
        if (ramp != null) handler.removeCallbacks(ramp);
        ramp = null;
        rampingIn = false;
    }

    private void releaseSecondary() {
        cancelRamp();
        ExoPlayer previous = playback;
        playback = null;
        if (previous != null) previous.release();
        if (presenting) {
            presenting = false;
            metadata.restore();
        }
    }

    void stopImmediate() {
        active = false;
        generation++;
        if (returningLive != null) {
            returningLive.setVolume(targetVolume);
            returningLive = null;
        }
        releaseSecondary();
    }

    void close() {
        closed = true;
        invalidateCapture();
        stopImmediate();
    }
}
