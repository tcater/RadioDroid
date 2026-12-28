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
    private static final int SONG_FADE_MS = 750;
    private static final int PRELOAD_MS = 4000;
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
    private ExoPlayer playback, standby, outgoing, returningLive;
    private FillerCache.Song playbackSong, standbySong;
    private boolean active, presenting, closed, preparing, loading, attempted;
    private float targetVolume;
    private int generation;
    private Runnable ramp;
    private final Runnable transitionTicker = this::checkTransition;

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
        if (playback != null && active && ramp == null) playback.setVolume(volume);
    }

    /** Prepares the decoder without starting or consuming the selected cached song. */
    void prepareBreak() {
        if (closed || active || returningLive != null) return;
        preparing = true;
        requestStandby();
    }

    void cancelPreparation() {
        if (!active && returningLive == null && preparing) {
            preparing = false;
            discardStandby();
        }
    }

    void startBreak(float volume) {
        if (closed) return;
        if (active || returningLive != null) stopImmediate();
        preparing = false;
        targetVolume = volume;
        active = true;
        event("FILLER_BREAK", "Selecting previously cached music");
        if (ready(standby)) promote(false, 0);
        else if (standby == null && !loading) {
            attempted = false;
            requestStandby();
        }
    }

    private static boolean ready(ExoPlayer p) {
        return p != null && p.getPlaybackState() == Player.STATE_READY;
    }

    private void requestStandby() {
        if ((!active && !preparing) || standby != null || loading || attempted) return;
        attempted = true;
        loading = true;
        final int token = generation;
        IO.execute(() -> {
            long now = System.currentTimeMillis();
            FillerCache.Selection selection = cache.selectWithStats(station, now);
            FillerCache.Song song = selection.song;
            event("FILLER_CACHE_SELECTION", "total=" + selection.total
                    + " stationTracks=" + selection.available + " unused=" + selection.unused
                    + " bytes=" + selection.bytes + " capacityBytes=" + FillerCache.MAX_BYTES
                    + (song == null ? " selected=none" : " ageMs=" + (now - song.recorded)
                    + " reused=" + (song.used != 0)));
            handler.post(() -> {
                if (closed || token != generation || (!active && !preparing)) return;
                loading = false;
                if (song == null) {
                    if (active && playback == null) event("FILLER_EMPTY", "No confirmed track for this station; keeping live audio muted");
                    return;
                }
                prepare(song);
            });
        });
    }

    private void prepare(FillerCache.Song song) {
        try {
            ExoPlayer secondary = new ExoPlayer.Builder(context).build();
            standby = secondary;
            standbySong = song;
            secondary.setAudioAttributes(new AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA).build(), false);
            secondary.setVolume(0f);
            secondary.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (standby == secondary && state == Player.STATE_READY) {
                        event("FILLER_PREPARED", song.artist + " - " + song.title);
                        if (active && playback == null) promote(false, 0);
                        else if (active) checkTransition();
                    } else if (playback == secondary && active && state == Player.STATE_ENDED) {
                        currentEnded();
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    event("FILLER_ERROR", error.getErrorCodeName());
                    if (standby == secondary) {
                        failedStandby(song);
                    } else if (playback == secondary && active) {
                        IO.execute(() -> cache.remove(song));
                        currentEnded();
                    } else if (outgoing == secondary) {
                        releaseOutgoing();
                    }
                }
            });
            secondary.setMediaItem(MediaItem.fromUri(Uri.fromFile(song.audio)));
            secondary.setPlayWhenReady(false);
            secondary.prepare();
        } catch (RuntimeException failure) {
            event("FILLER_ERROR", failure.getClass().getSimpleName());
            failedStandby(song);
        }
    }

    private void failedStandby(FillerCache.Song song) {
        releaseStandby();
        // Remove a broken entry so reuse cannot repeatedly select it.
        IO.execute(() -> cache.remove(song));
        attempted = false;
        requestStandby();
    }

    private void currentEnded() {
        cancelRamp();
        releaseOutgoing();
        releasePlayback();
        if (ready(standby)) promote(false, 0);
        else {
            requestStandby();
            if (standby == null && !loading) event("FILLER_EMPTY", "No further confirmed track; keeping live audio muted");
        }
    }

    private void promote(boolean overlap, int fadeMs) {
        if (!active || !ready(standby)) return;
        cancelRamp();
        releaseOutgoing();
        if (overlap && playback != null) outgoing = playback;
        else releasePlayback();
        playback = standby;
        playbackSong = standbySong;
        standby = null;
        standbySong = null;
        attempted = false;
        final FillerCache.Song song = playbackSong;
        IO.execute(() -> cache.markUsed(song, System.currentTimeMillis()));
        presenting = true;
        metadata.show(new StreamLiveInfo(song.artist, song.title));
        event("FILLER_PLAYING", song.artist + " - " + song.title
                + " ageMs=" + (System.currentTimeMillis() - song.recorded));
        playback.setPlayWhenReady(true);
        if (outgoing != null) {
            event("FILLER_CROSSFADE", "durationMs=" + fadeMs + " into " + song.artist + " - " + song.title);
        }
        fadeToCurrent(outgoing != null ? fadeMs : FADE_MS);
        checkTransition();
    }

    private void checkTransition() {
        handler.removeCallbacks(transitionTicker);
        if (!active || playback == null) return;
        long duration = playback.getDuration();
        if (duration <= 0 || duration == C.TIME_UNSET) duration = playbackSong.durationMs;
        long remaining = duration - playback.getCurrentPosition();
        if (remaining <= PRELOAD_MS) requestStandby();
        if (remaining > 0 && remaining <= SONG_FADE_MS && ready(standby) && ready(playback)) {
            promote(true, (int) Math.max(1, remaining));
            return;
        }
        long delay = remaining <= PRELOAD_MS ? 40 : Math.min(1000, remaining - PRELOAD_MS);
        handler.postDelayed(transitionTicker, Math.max(40, delay));
    }

    private void fadeToCurrent(int duration) {
        final long start = SystemClock.elapsedRealtime();
        final float outgoingGain = outgoing == null ? 0f : outgoing.getVolume();
        ramp = new Runnable() {
            @Override public void run() {
                if (!active || playback == null) { ramp = null; return; }
                float progress = Math.min(1f, (SystemClock.elapsedRealtime() - start) / (float) duration);
                playback.setVolume(targetVolume * progress);
                if (outgoing != null) outgoing.setVolume(Math.min(outgoingGain, targetVolume) * (1f - progress));
                if (progress < 1f) handler.postDelayed(this, 25);
                else {
                    ramp = null;
                    releaseOutgoing();
                }
            }
        };
        ramp.run();
    }

    /** The established 400 ms return-to-live crossfade is unchanged. */
    boolean endBreak(ExoPlayer live, float volume, boolean smooth) {
        boolean canFade = smooth && active && presenting && ready(playback);
        active = false;
        preparing = false;
        discardStandby();
        handler.removeCallbacks(transitionTicker);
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
        final float outgoingGain = outgoing == null ? 0f : outgoing.getVolume();
        ramp = new Runnable() {
            @Override public void run() {
                if (returningLive != live || playback == null) return;
                float progress = Math.min(1f, (SystemClock.elapsedRealtime() - start) / (float) FADE_MS);
                live.setVolume(targetVolume * progress);
                playback.setVolume(Math.min(startingGain, targetVolume) * (1f - progress));
                if (outgoing != null) outgoing.setVolume(Math.min(outgoingGain, targetVolume) * (1f - progress));
                if (progress < 1f) handler.postDelayed(this, 40);
                else {
                    returningLive = null;
                    ramp = null;
                    releasePlayback();
                    releaseOutgoing();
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
    }

    private void releaseStandby() {
        ExoPlayer previous = standby;
        standby = null;
        standbySong = null;
        if (previous != null) previous.release();
    }

    private void discardStandby() {
        generation++;
        loading = false;
        attempted = false;
        releaseStandby();
    }

    private void releasePlayback() {
        ExoPlayer previous = playback;
        playback = null;
        playbackSong = null;
        if (previous != null) previous.release();
    }

    private void releaseOutgoing() {
        ExoPlayer previous = outgoing;
        outgoing = null;
        if (previous != null) previous.release();
    }

    void stopImmediate() {
        active = false;
        preparing = false;
        discardStandby();
        handler.removeCallbacks(transitionTicker);
        cancelRamp();
        if (returningLive != null) {
            returningLive.setVolume(targetVolume);
            returningLive = null;
        }
        releasePlayback();
        releaseOutgoing();
        if (presenting) {
            presenting = false;
            metadata.restore();
        }
    }

    void close() {
        closed = true;
        invalidateCapture();
        stopImmediate();
    }
}
