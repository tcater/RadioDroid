package net.programmierecke.radiodroid2.station.live.metadata;

/** Fail-open muting policy. All times are milliseconds; the clock is injected by the caller. */
public final class InsertedAdMute {
    // Observed consecutive ads have about 140 ms of spacing. Allow for the 250 ms cue ticker.
    private static final long GRACE_MS = 1000;
    private static final long WALL_GRACE_MS = 2000;
    private boolean muted;
    private long positionDeadline;
    private long wallDeadline;

    public boolean isMuted() {
        return muted;
    }

    public void onCue(TritonCue cue, long position, long now) {
        long duration = cue.insertedAdDurationMs();
        if (duration > 0) {
            // Ignore late/stale advertisements, rather than mute current programming.
            long elapsed = position - cue.timestampMs;
            if (elapsed < 0 || elapsed >= duration) return;
            long remaining = duration - elapsed;
            positionDeadline = cue.timestampMs + duration + GRACE_MS;
            wallDeadline = now + remaining + WALL_GRACE_MS;
            muted = true;
        } else if (cue.endsInsertedAd()) {
            reset();
        }
    }

    public void expire(long position, long now) {
        if (muted && (position >= positionDeadline || now >= wallDeadline)) reset();
    }

    public void reset() {
        muted = false;
        positionDeadline = 0;
        wallDeadline = 0;
    }
}
