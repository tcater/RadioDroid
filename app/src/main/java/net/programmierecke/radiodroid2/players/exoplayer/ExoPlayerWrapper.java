package net.programmierecke.radiodroid2.players.exoplayer;


import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.analytics.AnalyticsListener;
import com.google.android.exoplayer2.audio.AudioAttributes;
import com.google.android.exoplayer2.metadata.Metadata;
import com.google.android.exoplayer2.metadata.icy.IcyHeaders;
import com.google.android.exoplayer2.metadata.icy.IcyInfo;
import com.google.android.exoplayer2.metadata.id3.Id3Frame;
import com.google.android.exoplayer2.metadata.id3.TextInformationFrame;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.source.ProgressiveMediaSource;
import com.google.android.exoplayer2.source.hls.HlsMediaSource;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DefaultBandwidthMeter;
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy;
import com.google.android.exoplayer2.upstream.HttpDataSource;

import net.programmierecke.radiodroid2.BuildConfig;
import net.programmierecke.radiodroid2.R;
import net.programmierecke.radiodroid2.Utils;
import net.programmierecke.radiodroid2.players.PlayState;
import net.programmierecke.radiodroid2.players.PlayerWrapper;
import net.programmierecke.radiodroid2.recording.RecordableListener;
import net.programmierecke.radiodroid2.station.live.ShoutcastInfo;
import net.programmierecke.radiodroid2.station.live.StreamLiveInfo;
import net.programmierecke.radiodroid2.station.live.metadata.StreamMetadataDiagnostics;
import net.programmierecke.radiodroid2.station.live.metadata.InsertedAdMute;
import net.programmierecke.radiodroid2.station.live.metadata.TritonCue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;

import okhttp3.OkHttpClient;

public class ExoPlayerWrapper implements PlayerWrapper, IcyDataSource.IcyDataSourceListener, Player.Listener {

    final private String TAG = "ExoPlayerWrapper";

    private ExoPlayer player;
    private PlayListener stateListener;

    private String streamUrl;
    private StreamMetadataDiagnostics.Session streamDiagnostics;
    // These fields are accessed only on the ExoPlayer application/main thread.
    private StreamMetadataDiagnostics.Probe cueConnection;
    private final PriorityQueue<TritonCue> pendingCues =
            new PriorityQueue<>(11, (left, right) -> left.timestampMs < right.timestampMs ? -1 : (left.timestampMs == right.timestampMs ? 0 : 1));
    private long cueAnchorMs;
    private long cueLastPositionMs;
    private int cueConnectionCount;
    private final InsertedAdMute insertedAdMute = new InsertedAdMute();
    private boolean muteAllowed;
    private boolean adAudioMuted;
    private float restoreVolume;
    private AdFiller filler;
    private StreamLiveInfo latestLiveInfo;
    private final Runnable cueTicker = this::drainSidebandCues;
    private Runnable liveMuteRamp;
    private static final int AD_PRELOAD_MS = 4000;
    private static final int LIVE_FADE_OUT_MS = 120;

    private final StreamMetadataDiagnostics.CueListener cueListener =
            new StreamMetadataDiagnostics.CueListener() {
                @Override public void onConnection(StreamMetadataDiagnostics.Probe probe) {
                    playerThreadHandler.post(() -> {
                        if (player == null || !probe.isActiveFor(streamDiagnostics)) return;
                        clearSidebandCues();
                        cueConnection = probe;
                        long position = Math.max(0, player.getCurrentPosition());
                        long buffered = Math.max(position, player.getBufferedPosition());
                        // On reconnect, previously buffered samples can precede the new stream.
                        cueAnchorMs = cueConnectionCount++ == 0 ? position : buffered;
                        cueLastPositionMs = position;
                        streamDiagnostics.event("SBM_TIMELINE", "anchorMs=" + cueAnchorMs
                                + " playbackMs=" + position + " bufferedMs=" + buffered);
                    });
                }

                @Override public void onCue(StreamMetadataDiagnostics.Probe probe, TritonCue cue) {
                    playerThreadHandler.post(() -> {
                        if (player == null || probe != cueConnection || !probe.isActiveFor(streamDiagnostics)) return;
                        if (pendingCues.size() >= 512) {
                            streamDiagnostics.event("SBM_QUEUE_FULL", "Skipped " + cue.describe());
                            return;
                        }
                        pendingCues.add(cue);
                        streamDiagnostics.event("SBM_CUE_QUEUED", "playbackMs=" + player.getCurrentPosition()
                                + " anchorMs=" + cueAnchorMs + " " + cue.describe());
                        drainSidebandCues();
                    });
                }

                @Override public void onClose(StreamMetadataDiagnostics.Probe probe) {
                    playerThreadHandler.post(() -> {
                        if (probe == cueConnection) clearSidebandCues();
                    });
                }
            };

    private boolean muteEnabled() {
        return muteAllowed && context != null && PreferenceManager.getDefaultSharedPreferences(
                context.getApplicationContext()).getBoolean(StreamMetadataDiagnostics.MUTE_PREF, false);
    }

    // Player gain only. System/media volume and the live stream itself are unchanged.
    private void syncAdVolume(String reason) {
        boolean shouldMute = insertedAdMute.isMuted() && player != null;
        if (shouldMute == adAudioMuted) return;
        adAudioMuted = shouldMute;
        if (player != null) {
            if (shouldMute) {
                if (filler == null || !filler.isReturning()) restoreVolume = player.getVolume();
                if (filler != null && fillerEnabled()) filler.startBreak(restoreVolume);
                muteLive(reason.startsWith("early cue:"));
            } else {
                cancelLiveMuteRamp();
                boolean fading = filler != null && filler.endBreak(player, restoreVolume, reason.startsWith("cue:"));
                if (!fading) player.setVolume(restoreVolume);
            }
        }
        if (streamDiagnostics != null) streamDiagnostics.event(
                shouldMute ? "AD_MUTED" : "AD_UNMUTED", reason);
    }

    private void cancelLiveMuteRamp() {
        if (liveMuteRamp != null && playerThreadHandler != null)
            playerThreadHandler.removeCallbacks(liveMuteRamp);
        liveMuteRamp = null;
    }

    private void muteLive(boolean early) {
        cancelLiveMuteRamp();
        if (!early) {
            player.setVolume(0f);
            return;
        }
        final ExoPlayer live = player;
        final float startingGain = live.getVolume();
        final long started = SystemClock.elapsedRealtime();
        liveMuteRamp = new Runnable() {
            @Override public void run() {
                if (player != live || !adAudioMuted) return;
                float progress = Math.min(1f, (SystemClock.elapsedRealtime() - started) / (float) LIVE_FADE_OUT_MS);
                live.setVolume(Math.min(startingGain, restoreVolume) * (1f - progress));
                if (progress < 1f) playerThreadHandler.postDelayed(this, 20);
                else liveMuteRamp = null;
            }
        };
        liveMuteRamp.run();
    }

    private boolean fillerEnabled() {
        return muteEnabled() && PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext())
                .getBoolean(AdFiller.PREF, false);
    }

    private void resetAdMute(String reason) {
        insertedAdMute.reset();
        syncAdVolume(reason);
        if (filler != null) filler.stopImmediate();
    }

    private void clearSidebandCues() {
        if (filler != null && cueConnection != null) filler.invalidateCapture();
        resetAdMute("sideband cleared");
        if (playerThreadHandler != null) playerThreadHandler.removeCallbacks(cueTicker);
        pendingCues.clear();
        cueConnection = null;
    }

    private void drainSidebandCues() {
        playerThreadHandler.removeCallbacks(cueTicker);
        if (player == null || cueConnection == null || !cueConnection.isActiveFor(streamDiagnostics)) {
            clearSidebandCues();
            return;
        }
        long position = Math.max(0, player.getCurrentPosition());
        if (position + 1000 < cueLastPositionMs) {
            // A media-source reset restarts the relative presentation timeline.
            resetAdMute("timeline reset");
            if (filler != null) filler.invalidateCapture();
            cueAnchorMs = position;
            streamDiagnostics.event("SBM_TIMELINE_RESET", "anchorMs=" + cueAnchorMs);
        }
        cueLastPositionMs = position;
        boolean enabled = muteEnabled();
        if (filler != null && !fillerEnabled()) {
            filler.close();
            filler = null;
        }
        if (!enabled) resetAdMute("option disabled");
        while (!pendingCues.isEmpty() && pendingCues.peek().timestampMs <= position - cueAnchorMs) {
            if (!cueConnection.isActiveFor(streamDiagnostics)) {
                clearSidebandCues();
                return;
            }
            TritonCue cue = pendingCues.poll();
            streamDiagnostics.event("SBM_CUE_APPLIED", "playbackMs=" + position + " anchorMs=" + cueAnchorMs
                    + " " + cue.describe());
            if (filler != null) filler.onCue(cue, cueAnchorMs, position);
            if (cue.hasTrack()) onDataSourceStreamLiveInfo(new StreamLiveInfo(cue.artist, cue.title));
            if (enabled) {
                insertedAdMute.onCue(cue, position - cueAnchorMs, SystemClock.elapsedRealtime());
                syncAdVolume("cue: " + cue.title);
                // Never let an early fade remain audible at the real ad boundary.
                if (adAudioMuted && cue.insertedAdDurationMs() > 0 && liveMuteRamp != null) muteLive(false);
            }
        }
        // Keep ticking even with no queued cues, so missing metadata cannot leave audio muted.
        insertedAdMute.expire(position - cueAnchorMs, SystemClock.elapsedRealtime());
        syncAdVolume("ad duration watchdog");
        // The audio/metadata timeline remains intact. Look ahead only for a positively
        // identified inserted commercial, without advancing normal track/end cues.
        long delay = 250;
        if (enabled && filler != null && !insertedAdMute.isMuted()) {
            TritonCue upcoming = pendingCues.peek();
            long lead = upcoming == null ? Long.MAX_VALUE : upcoming.timestampMs - (position - cueAnchorMs);
            if (upcoming != null && upcoming.insertedAdDurationMs() > 0 && lead > 0 && lead <= AD_PRELOAD_MS) {
                filler.prepareBreak();
                if (player.isPlaying() && insertedAdMute.beginEarly(upcoming,
                        position - cueAnchorMs, SystemClock.elapsedRealtime())) {
                    streamDiagnostics.event("AD_PREMUTE", "leadMs=" + lead + " " + upcoming.describe());
                    syncAdVolume("early cue: " + upcoming.title);
                } else {
                    // Tighten the ticker only near an imminent commercial boundary.
                    delay = Math.min(delay, Math.max(20, lead - InsertedAdMute.EARLY_LEAD_MS));
                }
            } else filler.cancelPreparation();
        }
        if (!pendingCues.isEmpty() || insertedAdMute.isMuted()) {
            playerThreadHandler.postDelayed(cueTicker, delay);
        }
    }

    private final DefaultBandwidthMeter bandwidthMeter = new DefaultBandwidthMeter();

    private RecordableListener recordableListener;

    private long totalTransferredBytes;
    private long currentPlaybackTransferredBytes;

    private boolean isHls;
    private boolean isPlayingFlag;

    private Handler playerThreadHandler;

    private Context context;
    private MediaSource audioSource;

    private Runnable fullStopTask;

    private final BroadcastReceiver networkChangedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (fullStopTask != null && player != null && audioSource != null && Utils.hasAnyConnection(context)) {
                Log.i(TAG, "Regained connection. Resuming playback.");

                cancelStopTask();

                player.setMediaSource(audioSource);
                player.prepare();
                player.setPlayWhenReady(true);
            }
        }
    };

    @Override
    public void playRemote(@NonNull OkHttpClient httpClient, @NonNull String streamUrl, @NonNull Context context, boolean isAlarm) {
        // I don't know why, but it is still possible that streamUrl is null,
        // I still get exceptions from this from google
        if (!streamUrl.equals(this.streamUrl)) {
            currentPlaybackTransferredBytes = 0;
        }

        endStreamDiagnostics("new playback");
        this.context = context;
        this.streamUrl = streamUrl;

        cancelStopTask();

        stateListener.onStateChanged(PlayState.PrePlaying);

        if (player != null) {
            player.stop();
        }

        if (player == null) {
            player = new ExoPlayer.Builder(context).build();
            player.setAudioAttributes(new AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(isAlarm ? C.USAGE_ALARM : C.USAGE_MEDIA).build(), false);

            player.addListener(this);
            player.addAnalyticsListener(new AnalyticEventListener());
        }

        if (playerThreadHandler == null) {
            playerThreadHandler = new Handler(Looper.getMainLooper());
        }

        isHls = Utils.urlIndicatesHlsStream(streamUrl);

        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
        muteAllowed = !isAlarm;
        if (prefs.getBoolean(StreamMetadataDiagnostics.PREF, false)
                || (muteAllowed && prefs.getBoolean(StreamMetadataDiagnostics.MUTE_PREF, false))) {
            streamDiagnostics = StreamMetadataDiagnostics.get(context).begin(streamUrl, isHls, cueListener);
        }
        final int retryTimeout = prefs.getInt("settings_retry_timeout", 10);
        final int retryDelay = prefs.getInt("settings_retry_delay", 100);

        DataSource.Factory dataSourceFactory = new RadioDataSourceFactory(httpClient, bandwidthMeter, this, retryTimeout, retryDelay, streamDiagnostics);
        // Only recognized progressive stations with timed sideband metadata can collect filler.
        String fillerStation = StreamMetadataDiagnostics.fillerStation(streamUrl);
        if (!isHls && streamDiagnostics != null && fillerStation != null && fillerEnabled()) {
            filler = new AdFiller(context, playerThreadHandler, fillerStation, streamDiagnostics,
                    new AdFiller.Metadata() {
                        @Override public void show(StreamLiveInfo info) {
                            stateListener.onDataSourceStreamLiveInfo(info);
                        }
                        @Override public void restore() {
                            if (latestLiveInfo != null) stateListener.onDataSourceStreamLiveInfo(latestLiveInfo);
                        }
                    });
        }
        if (!isHls) {
            final AdFiller sessionFiller = filler;
            ProgressiveMediaSource.Factory factory = sessionFiller == null
                    ? new ProgressiveMediaSource.Factory(dataSourceFactory)
                    : new ProgressiveMediaSource.Factory(dataSourceFactory, playerId -> new FillerExtractor(sessionFiller.frames));
            audioSource = factory
                    .setLoadErrorHandlingPolicy(new CustomLoadErrorHandlingPolicy())
                    .createMediaSource(MediaItem.fromUri(Uri.parse(streamUrl)));
            player.setMediaSource(audioSource);
            player.prepare();
        } else {
            audioSource = new HlsMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(new CustomLoadErrorHandlingPolicy())
                    .createMediaSource(MediaItem.fromUri(Uri.parse(streamUrl)));
            player.setMediaSource(audioSource);
            player.prepare();
        }

        player.setPlayWhenReady(true);

        context.registerReceiver(networkChangedReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));

        // State changed will be called when audio session id is available.
    }

    @Override
    public void pause() {
        Log.i(TAG, "Pause. Stopping exoplayer.");
        endStreamDiagnostics("pause");

        cancelStopTask();

        if (player != null) {
            context.unregisterReceiver(networkChangedReceiver);
            player.stop();
            player.release();
            player = null;
        }
    }

    @Override
    public void stop() {
        Log.i(TAG, "Stopping exoplayer.");
        endStreamDiagnostics("stop");

        cancelStopTask();

        if (player != null) {
            context.unregisterReceiver(networkChangedReceiver);
            player.stop();
            player.release();
            player = null;
        }

        stopRecording();
    }

    @Override
    public boolean isPlaying() {
        return player != null && isPlayingFlag;
    }

    @Override
    public long getBufferedMs() {
        if (player != null) {
            return (int) (player.getBufferedPosition() - player.getCurrentPosition());
        }

        return 0;
    }

    @Override
    public int getAudioSessionId() {
        if (player != null) {
            return player.getAudioSessionId();
        }
        return 0;
    }

    @Override
    public long getTotalTransferredBytes() {
        return totalTransferredBytes;
    }

    @Override
    public long getCurrentPlaybackTransferredBytes() {
        return currentPlaybackTransferredBytes;
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public void setVolume(float newVolume) {
        if (player != null) {
            if (adAudioMuted || (filler != null && filler.isReturning())) {
                // Preserve audio-focus ducking/volume changes until the ad is over.
                restoreVolume = newVolume;
                if (filler != null) filler.setVolume(newVolume);
            } else {
                player.setVolume(newVolume);
            }
        }
    }

    @Override
    public void setStateListener(PlayListener listener) {
        stateListener = listener;
    }

    @Override
    public void onDataSourceConnected() {

    }

    @Override
    public void onDataSourceConnectionLost() {

    }

    private void endStreamDiagnostics(String reason) {
        clearSidebandCues();
        if (filler != null) {
            filler.close();
            filler = null;
        }
        latestLiveInfo = null;
        cueConnectionCount = 0;
        if (streamDiagnostics != null) {
            streamDiagnostics.end(reason);
            streamDiagnostics = null;
        }
    }

    @Override
    public void onMetadata(@NonNull Metadata metadata) {
        if (BuildConfig.DEBUG) Log.d(TAG, "META: " + metadata);
        final int length = metadata.length();
        if (length > 0) {
            for (int i = 0; i < length; i++) {
                final Metadata.Entry entry = metadata.get(i);
                if (entry == null) {
                    continue;
                }
                if (streamDiagnostics != null) {
                    long position = player == null ? -1 : player.getCurrentPosition();
                    String detail = "playbackMs=" + position + " ";
                    if (entry instanceof IcyInfo) {
                        IcyInfo info = (IcyInfo) entry;
                        streamDiagnostics.event("ICY", detail + new String(info.rawMetadata, Charset.forName("UTF-8")));
                    } else if (entry instanceof TextInformationFrame) {
                        TextInformationFrame frame = (TextInformationFrame) entry;
                        streamDiagnostics.event("ID3", detail + frame.id + " " + frame.description + "=" + frame.value);
                    } else if (entry instanceof Id3Frame) {
                        streamDiagnostics.event("ID3", detail + ((Id3Frame) entry).id + " " + entry);
                    } else {
                        streamDiagnostics.event("METADATA", detail + entry.getClass().getSimpleName());
                    }
                }
                if (entry instanceof IcyInfo) {
                    final IcyInfo icyInfo = ((IcyInfo) entry);
                    Log.d(TAG, "IcyInfo: " + icyInfo);
                    if (icyInfo.title != null) {
                        Map<String, String> rawMetadata = new HashMap<>() {{
                            put("StreamTitle", icyInfo.title);
                        }};
                        StreamLiveInfo streamLiveInfo = new StreamLiveInfo(rawMetadata);
                        onDataSourceStreamLiveInfo(streamLiveInfo);
                    }
                } else if (entry instanceof IcyHeaders) {
                    final IcyHeaders icyHeaders = ((IcyHeaders) entry);
                    Log.d(TAG, "IcyHeaders: " + icyHeaders);
                    onDataSourceShoutcastInfo(new ShoutcastInfo(icyHeaders));
                } else if (entry instanceof Id3Frame) {
                    final Id3Frame id3Frame = ((Id3Frame) entry);
                    Log.d(TAG, "id3 metadata: " + id3Frame);
                }
            }
        }
    }

    @Override
    public void onDataSourceConnectionLostIrrecoverably() {
        Log.i(TAG, "Connection lost irrecoverably.");
    }

    void resumeWhenNetworkConnected() {
        playerThreadHandler.post(() -> {
            SharedPreferences sharedPref = PreferenceManager.getDefaultSharedPreferences(context);
            int resumeWithin = sharedPref.getInt("settings_resume_within", 60);
            if (resumeWithin > 0) {
                Log.d(TAG, "Trying to resume playback within " + resumeWithin + "s.");

                // We want user to be able to paused during connection loss.
                // TODO: Find a way to notify user that even if current state is Playing
                //       we are actually trying to reconnect.
                //stateListener.onStateChanged(PlayState.Paused);

                cancelStopTask();

                fullStopTask = () -> {
                    stop();
                    stateListener.onPlayerError(R.string.giving_up_resume);

                    ExoPlayerWrapper.this.fullStopTask = null;
                };
                playerThreadHandler.postDelayed(fullStopTask, resumeWithin * 1000L);

                stateListener.onPlayerWarning(R.string.warning_no_network_trying_resume);
            } else {
                stop();

                stateListener.onPlayerError(R.string.error_stream_reconnect_timeout);
            }
        });
    }

    @Override
    public void onDataSourceShoutcastInfo(@Nullable ShoutcastInfo shoutcastInfo) {
        stateListener.onDataSourceShoutcastInfo(shoutcastInfo, false);
    }

    @Override
    public void onDataSourceStreamLiveInfo(StreamLiveInfo streamLiveInfo) {
        latestLiveInfo = streamLiveInfo;
        if (filler == null || !filler.isPresenting()) stateListener.onDataSourceStreamLiveInfo(streamLiveInfo);
    }

    @Override
    public void onDataSourceBytesRead(byte[] buffer, int offset, int length) {
        totalTransferredBytes += length;
        currentPlaybackTransferredBytes += length;

        if (recordableListener != null) {
            recordableListener.onBytesAvailable(buffer, offset, length);
        }
    }

    @Override
    public boolean canRecord() {
        return player != null;
    }

    @Override
    public void startRecording(@NonNull RecordableListener recordableListener) {
        this.recordableListener = recordableListener;
    }

    @Override
    public void stopRecording() {
        if (recordableListener != null) {
            recordableListener.onRecordingEnded();
            recordableListener = null;
        }
    }

    @Override
    public boolean isRecording() {
        return recordableListener != null;
    }

    @Override
    public Map<String, String> getRecordNameFormattingArgs() {
        return null;
    }

    @Override
    public String getExtension() {
        return isHls ? "ts" : "mp3";
    }

    private void cancelStopTask() {
        if (fullStopTask != null) {
            playerThreadHandler.removeCallbacks(fullStopTask);
            fullStopTask = null;
        }
    }

    @Override
    public void onRepeatModeChanged(int repeatMode) {
        // Do nothing
    }

    @Override
    public void onPlayerErrorChanged(PlaybackException error) {
        Log.d(TAG, "Player error: ", error);
        if (error != null) {
            resetAdMute("player error");
            if (filler != null) filler.invalidateCapture();
        }
        // Stop playing since it is either irrecoverable error in the player or our data source failed to reconnect.
        if (fullStopTask != null) {
            stop();
            stateListener.onPlayerError(R.string.error_play_stream);
        }
    }

    @Override
    public void onPlaybackParametersChanged(@NonNull PlaybackParameters playbackParameters) {
        // Do nothing
    }

    final class CustomLoadErrorHandlingPolicy extends DefaultLoadErrorHandlingPolicy {
        final int MIN_RETRY_DELAY_MS = 10;
        final SharedPreferences sharedPrefs = PreferenceManager.getDefaultSharedPreferences(context);

        // We need to read the retry delay here on each error again because the user might change
        // this value between retries and experiment with different vales to get the best result for
        // the specific situation. We also need to make sure that a sensible minimum value is chosen.
        int getSanitizedRetryDelaySettingsMs() {
            return Math.max(sharedPrefs.getInt("settings_retry_delay", 100), MIN_RETRY_DELAY_MS);
        }

        @Override
        public long getRetryDelayMsFor(LoadErrorInfo loadErrorInfo) {

            int retryDelay = getSanitizedRetryDelaySettingsMs();
            IOException exception = loadErrorInfo.exception;

            if (exception instanceof HttpDataSource.InvalidContentTypeException) {
                stateListener.onPlayerError(R.string.error_play_stream);
                return C.TIME_UNSET; // Immediately surface error if we cannot play content type
            }

            if (!Utils.hasAnyConnection(context)) {
                int resumeWithinS = sharedPrefs.getInt("settings_resume_within", 60);
                if (resumeWithinS > 0) {
                    resumeWhenNetworkConnected();
                    retryDelay = 1000 * resumeWithinS + retryDelay;
                }
            }

            if (BuildConfig.DEBUG) {
                Log.d(TAG, "Providing retry delay of " + retryDelay + "ms " +
                        "error count: " + loadErrorInfo.errorCount + ", " +
                        "exception " + exception.getClass() + ", " +
                        "message: " + exception.getMessage());
            }
            return retryDelay;
        }

        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            return sharedPrefs.getInt("settings_retry_timeout", 10) * 1000 / getSanitizedRetryDelaySettingsMs() + 1;
        }
    }

    private class AnalyticEventListener implements AnalyticsListener {
        @Override
        public void onPlayerStateChanged(EventTime eventTime, boolean playWhenReady, int playbackState) {
            isPlayingFlag = playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING;

            switch (playbackState) {
                case Player.STATE_READY:
                    cancelStopTask();
                    stateListener.onStateChanged(PlayState.Playing);
                    break;
                case Player.STATE_BUFFERING:
                    stateListener.onStateChanged(PlayState.PrePlaying);
                    break;
            }

        }

        @Override
        public void onTimelineChanged(@NonNull EventTime eventTime, int reason) {

        }

        @Override
        public void onPlaybackParametersChanged(@NonNull EventTime eventTime, @NonNull PlaybackParameters playbackParameters) {

        }

        @Override
        public void onRepeatModeChanged(@NonNull EventTime eventTime, int repeatMode) {

        }

        @Override
        public void onShuffleModeChanged(@NonNull EventTime eventTime, boolean shuffleModeEnabled) {

        }

        @Override
        public void onBandwidthEstimate(@NonNull EventTime eventTime, int totalLoadTimeMs, long totalBytesLoaded, long bitrateEstimate) {

        }

        @Override
        public void onSurfaceSizeChanged(@NonNull EventTime eventTime, int width, int height) {

        }

        @Override
        public void onMetadata(@NonNull EventTime eventTime, @NonNull Metadata metadata) {

        }

        @Override
        public void onAudioAttributesChanged(@NonNull EventTime eventTime, @NonNull AudioAttributes audioAttributes) {

        }

        @Override
        public void onVolumeChanged(@NonNull EventTime eventTime, float volume) {

        }

        @Override
        public void onDroppedVideoFrames(@NonNull EventTime eventTime, int droppedFrames, long elapsedMs) {

        }

        @Override
        public void onDrmKeysLoaded(@NonNull EventTime eventTime) {

        }

        @Override
        public void onDrmSessionManagerError(@NonNull EventTime eventTime, @NonNull Exception error) {

        }

        @Override
        public void onDrmKeysRestored(@NonNull EventTime eventTime) {

        }

        @Override
        public void onDrmKeysRemoved(@NonNull EventTime eventTime) {

        }

        @Override
        public void onDrmSessionReleased(@NonNull EventTime eventTime) {

        }
    }
}
