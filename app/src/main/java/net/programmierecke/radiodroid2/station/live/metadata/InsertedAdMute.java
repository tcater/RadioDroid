package net.programmierecke.radiodroid2.station.live.metadata;

/** Fail-open muting policy. All times are milliseconds; the clock is injected by the caller. */
public final class InsertedAdMute {
    // Observed consecutive ads have about 140 ms of spacing. Allow for the 250 ms cue ticker.
    public static final long EARLY_LEAD_MS = 350;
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
            applyAd(cue, duration, position, now);
        } else if (cue.endsInsertedAd()) {
            reset();
        }
    }

    /** Only an explicitly scheduled, imminent inserted ad may start the early fade. */
    public boolean beginEarly(TritonCue cue, long position, long now) {
        long duration = cue.insertedAdDurationMs();
        long lead = cue.timestampMs - position;
        if (muted || duration <= 0 || lead <= 0 || lead > EARLY_LEAD_MS) return false;
        applyAd(cue, duration, position, now);
        return true;
    }

    private void applyAd(TritonCue cue, long duration, long position, long now) {
        long remaining = duration - (position - cue.timestampMs);
        positionDeadline = cue.timestampMs + duration + GRACE_MS;
        wallDeadline = now + remaining + WALL_GRACE_MS;
        muted = true;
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
