package net.programmierecke.radiodroid2.station.live.metadata;

import org.junit.Test;

import static org.junit.Assert.*;

public class TritonCueTest {
    @Test public void reassemblesPrettyPrintedEventsFromGoldLog() {
        SseEventAssembler a = new SseEventAssembler();
        assertNull(a.accept(": heartbeat"));
        assertNull(a.accept("data: {"));
        assertNull(a.accept("data: \"type\":\"onCuePoint\","));
        assertNull(a.accept("data: \"name\":\"track\","));
        assertNull(a.accept("data: \"timestamp\":65944,"));
        assertNull(a.accept("data: \"parameters\":{"));
        assertNull(a.accept("data: \"cue_title\":\"Let Me Entertain You\","));
        assertNull(a.accept("data: \"track_artist_name\":\"Robbie Williams\""));
        assertNull(a.accept("data: }}"));
        TritonCue cue = TritonCue.parse(a.accept(""));
        assertTrue(cue.isTimedCue());
        assertTrue(cue.hasTrack());
        assertEquals(65944L, cue.timestampMs);
        assertEquals("Robbie Williams", cue.artist);
        assertEquals("Let Me Entertain You", cue.title);
        assertNull(a.accept(""));
    }

    @Test public void endBreakAndPreviewDoNotTriggerArtwork() {
        TritonCue end = TritonCue.parse("{\"type\":\"onCuePoint\",\"name\":\"ad\",\"timestamp\":63483,"
                + "\"parameters\":{\"ad_type\":\"endbreak\",\"cue_title\":\"GOLD 101.7\"}}");
        assertTrue(end.isTimedCue());
        assertFalse(end.hasTrack());
        assertEquals("endbreak", end.adType);
        TritonCue preview = TritonCue.parse("{\"type\":\"onCuePointPreview\",\"name\":\"track\",\"timestamp\":1000,"
                + "\"parameters\":{\"cue_title\":\"Song\",\"track_artist_name\":\"Artist\"}}");
        assertFalse(preview.isTimedCue());
        assertFalse(preview.hasTrack());
    }

    @Test public void incompleteOrOversizedFramesAreNotDispatched() {
        SseEventAssembler a = new SseEventAssembler();
        char[] huge = new char[65536];
        java.util.Arrays.fill(huge, 'x');
        assertNull(a.accept("data: " + new String(huge)));
        assertNull(a.accept("data: discarded"));
        assertNull(a.accept(""));
        assertNull(a.accept("event: cue"));
        assertNull(a.accept("data:{\"type\":\"onMetaData\"}"));
        assertEquals("{\"type\":\"onMetaData\"}", a.accept(""));
    }

    @Test public void missingTimestampAndIncompleteTrackAreNotAppliedAsMusic() {
        assertFalse(TritonCue.parse("{\"type\":\"onCuePoint\",\"name\":\"track\"}").isTimedCue());
        assertFalse(TritonCue.parse("{\"type\":\"onCuePoint\",\"name\":\"track\",\"timestamp\":0,\"parameters\":{\"cue_title\":\"Song\"}}").hasTrack());
    }
}
