package net.programmierecke.radiodroid2.station.live.metadata;

import org.junit.Test;
import static org.junit.Assert.*;

public class InsertedAdMuteTest {
    private TritonCue cue(long timestamp, String name, String fields) {
        return TritonCue.parse("{\"type\":\"onCuePoint\",\"name\":\"" + name
                + "\",\"timestamp\":" + timestamp + ",\"parameters\":{" + fields + "}}");
    }

    private TritonCue inserted(long timestamp, long duration) {
        return cue(timestamp, "ad", "\"ad_type\":\"break\",\"cue_title\":\"Commercial Break\","
                + "\"ad_id\":\"test-inserted-id\",\"cue_time_duration\":\"" + duration + "\"");
    }

    @Test public void goldBreakStaysMutedAcrossAllTwelveAdsThenEnds() {
        long[] starts = {903488, 918626, 948766, 964090, 979182, 994506,
                1031751, 1046889, 1077029, 1092353, 1107445, 1122769};
        long[] durations = {15000, 30000, 15184, 14946, 15180, 37106};
        InsertedAdMute m = new InsertedAdMute();
        for (int i = 0; i < starts.length; i++) {
            long position = starts[i] + 240;
            m.onCue(inserted(starts[i], durations[i % durations.length]), position, position);
            assertTrue(m.isMuted());
            if (i + 1 < starts.length) {
                m.expire(starts[i+1] + 240, starts[i+1] + 240);
                assertTrue(m.isMuted());
            }
        }
        m.onCue(cue(1160014, "ad", "\"ad_type\":\"endbreak\",\"cue_title\":\"Station bumper\""), 1160136, 1160136);
        assertFalse(m.isMuted());
    }

    @Test public void missingEndCueAndStalledPlaybackBothFailOpen() {
        InsertedAdMute m = new InsertedAdMute();
        TritonCue ad = inserted(1000, 15000);
        m.onCue(ad, 1000, 1000);
        m.expire(17000, 16000);
        assertFalse(m.isMuted());
        m.onCue(ad, 1000, 1000);
        m.expire(1000, 18000);
        assertFalse(m.isMuted());
    }

    @Test public void linearAdsInvalidDurationsAndStaleCuesAreNotMuted() {
        InsertedAdMute m = new InsertedAdMute();
        m.onCue(cue(1000, "ad", "\"ad_type\":\"break\",\"cue_title\":\"PayPal\","
                + "\"track_artist_name\":\"LinearAd\",\"cue_time_duration\":\"10\""), 1000, 1000);
        assertFalse(m.isMuted());
        m.onCue(inserted(1000, 999999999), 1000, 1000);
        assertFalse(m.isMuted());
        m.onCue(inserted(1000, 15000), 17000, 17000);
        assertFalse(m.isMuted());
        m.onCue(cue(1000, "ad", "\"ad_type\":\"break\",\"cue_title\":\"Commercial Break\","
                + "\"cue_time_duration\":\"15000\""), 1000, 1000);
        assertFalse(m.isMuted());
    }

    @Test public void earlyFadeOnlyForImminentInsertedAdsAndDoesNotAdvanceOtherCues() {
        InsertedAdMute m = new InsertedAdMute();
        TritonCue ad = inserted(10000, 15000);
        assertFalse(m.beginEarly(ad, 9649, 9649));
        assertFalse(m.isMuted());
        m.onCue(ad, 9649, 9649); // ordinary cue application must still wait
        assertFalse(m.isMuted());
        assertTrue(m.beginEarly(ad, 9650, 9650));
        assertTrue(m.isMuted());
        assertFalse(m.beginEarly(ad, 9800, 9800));
        m.onCue(ad, 10000, 10000);
        m.expire(25999, 25999);
        assertTrue(m.isMuted());
        m.expire(26000, 26000);
        assertFalse(m.isMuted());
        assertFalse(m.beginEarly(cue(30000, "track", "\"cue_title\":\"Song\",\"track_artist_name\":\"Artist\""), 29700, 29700));
    }

    @Test public void trackCueAndSessionResetRestoreAudio() {
        InsertedAdMute m = new InsertedAdMute();
        TritonCue ad = inserted(0, 15000);
        m.onCue(ad, 0, 0);
        assertTrue(m.isMuted());
        m.onCue(cue(5000, "track", "\"cue_title\":\"Song\",\"track_artist_name\":\"Artist\""), 5000, 5000);
        assertFalse(m.isMuted());
        m.onCue(ad, 0, 0);
        m.reset();
        assertFalse(m.isMuted());
    }
}
