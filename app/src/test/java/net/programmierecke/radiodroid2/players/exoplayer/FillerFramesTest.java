package net.programmierecke.radiodroid2.players.exoplayer;

import org.junit.Test;
import static org.junit.Assert.*;

public class FillerFramesTest {
    private FillerFrames stream(long first, long last, long missingStart, long missingEnd) {
        FillerFrames frames = new FillerFrames();
        for (long ms = first; ms <= last; ms += 25) {
            if (ms >= missingStart && ms < missingEnd) continue;
            frames.append(ms * 1000L, "mp3", new byte[]{1, 2, 3});
        }
        return frames;
    }

    @Test public void keepsOnlyConfirmedMusicAndTrimsBothBoundaries() {
        FillerFrames frames = stream(0, 170000, -1, -1);
        FillerFrames.Clip clip = frames.confirmedSong(10000, 130000, 120000);
        assertNotNull(clip);
        assertEquals(11000000L, clip.frames.get(0).us);
        assertEquals(128975000L, clip.frames.get(clip.frames.size() - 1).us);
        assertEquals("mp3", clip.extension);
    }

    @Test public void rejectsPartialFirstTrackUnexpectedDurationMissingSamplesAndReset() {
        FillerFrames frames = stream(0, 170000, -1, -1);
        assertNull(frames.confirmedSong(0, 110000, 110000));
        assertNull(frames.confirmedSong(10000, 160000, 120000));
        assertNull(frames.confirmedSong(10000, 130000, 10000));
        assertNull(stream(20000, 170000, -1, -1).confirmedSong(10000, 130000, 120000));
        assertNull(stream(0, 120000, -1, -1).confirmedSong(10000, 130000, 120000));
        assertNull(stream(0, 170000, 50000, 51000).confirmedSong(10000, 130000, 120000));
        frames.invalidate();
        assertNull(frames.confirmedSong(10000, 130000, 120000));
        frames.append(130000000L, "mp3", new byte[]{1});
        assertNull(frames.confirmedSong(10000, 130000, 120000));
    }

    @Test public void timelineReversalInvalidatesCapture() {
        FillerFrames frames = stream(0, 170000, -1, -1);
        frames.append(50000000L, "mp3", new byte[]{1});
        assertNull(frames.confirmedSong(10000, 130000, 120000));
    }

    @Test public void wrapsAacAccessUnitInValidAdtsHeader() {
        byte[] data = new byte[100];
        data[0] = 42;
        byte[] frame = FillerFrames.adts(data, new byte[]{0x12, 0x10});
        assertNotNull(frame);
        assertEquals(107, frame.length);
        assertEquals(0xff, frame[0] & 255);
        assertEquals(0xf1, frame[1] & 255);
        assertEquals(1, (frame[2] & 0xc0) >> 6); // AAC-LC
        assertEquals(4, (frame[2] & 0x3c) >> 2); // 44.1 kHz
        assertEquals(2, ((frame[2] & 1) << 2) | ((frame[3] & 0xc0) >> 6));
        assertEquals(frame.length, ((frame[3] & 3) << 11) | ((frame[4] & 255) << 3) | ((frame[5] & 0xe0) >> 5));
        assertEquals(42, frame[7]);
        assertNull(FillerFrames.adts(data, new byte[]{0, 0}));
        assertNull(FillerFrames.adts(new byte[8192], new byte[]{0x12, 0x10}));
    }
}
