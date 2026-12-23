package net.programmierecke.radiodroid2.players.exoplayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Timestamped compressed audio from the live extractor, not network read time.
 * Only a confirmed, bounded song interval is eligible for permanent cache storage. */
final class FillerFrames {
    static final long GUARD_US = 1000000L;
    static final long MAX_TRACK_US = 10 * 60 * 1000000L;
    private static final long MAX_WINDOW_US = 12 * 60 * 1000000L;
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private final ArrayDeque<Frame> queue = new ArrayDeque<>();
    private int bytes;
    private boolean valid = true;
    private String extension;

    static final class Frame {
        final long us;
        final byte[] data;
        Frame(long us, byte[] data) { this.us = us; this.data = data; }
    }

    static final class Clip {
        final String extension;
        final List<Frame> frames;
        final long durationMs;
        Clip(String extension, List<Frame> frames, long durationMs) {
            this.extension = extension;
            this.frames = frames;
            this.durationMs = durationMs;
        }
    }

    synchronized void invalidate() {
        valid = false;
        queue.clear();
        bytes = 0;
    }

    synchronized void append(long us, String ext, byte[] data) {
        if (!valid || us < 0 || data.length == 0 || data.length > 65536) return;
        Frame last = queue.peekLast();
        if ((extension != null && !extension.equals(ext))
                || (last != null && us <= last.us)) {
            invalidate();
            return;
        }
        extension = ext;
        queue.addLast(new Frame(us, data));
        bytes += data.length;
        while (queue.size() > 1 && (bytes > MAX_BYTES
                || us - queue.peekFirst().us > MAX_WINDOW_US)) {
            bytes -= queue.removeFirst().data.length;
        }
    }

    synchronized Clip confirmedSong(long startMs, long followingCueMs, long declaredMs) {
        if (!valid || startMs <= 0 || declaredMs < 30000 || declaredMs > MAX_TRACK_US / 1000
                || Math.abs(followingCueMs - startMs - declaredMs) > 12000) return null;
        long start = startMs * 1000 + GUARD_US;
        long end = Math.min(followingCueMs, startMs + declaredMs) * 1000 - GUARD_US;
        if (end - start < 20000000L || queue.isEmpty()) return null;
        List<Frame> frames = new ArrayList<>();
        long previous = -1;
        for (Frame frame : queue) {
            if (frame.us < start) continue;
            if (frame.us >= end) break;
            if (previous >= 0 && frame.us - previous > 250000L) return null;
            frames.add(frame);
            previous = frame.us;
        }
        if (frames.isEmpty() || frames.get(0).us - start > 200000L || end - previous > 200000L) return null;
        return new Clip(extension, frames, (previous - frames.get(0).us) / 1000);
    }

    /** Reconstruct an ADTS frame from the AAC access unit and its extractor AudioSpecificConfig. */
    static byte[] adts(byte[] data, byte[] config) {
        if (config == null || config.length < 2 || data.length == 0 || data.length + 7 > 8191) return null;
        int type = (config[0] & 0xff) >> 3;
        int rate = ((config[0] & 7) << 1) | ((config[1] & 0x80) >> 7);
        int channels = (config[1] >> 3) & 15;
        if (type != 2 || rate >= 13 || channels < 1 || channels > 7) return null;
        int size = data.length + 7;
        byte[] frame = new byte[size];
        frame[0] = (byte) 0xff;
        frame[1] = (byte) 0xf1;
        frame[2] = (byte) (((type - 1) << 6) | (rate << 2) | (channels >> 2));
        frame[3] = (byte) (((channels & 3) << 6) | (size >> 11));
        frame[4] = (byte) (size >> 3);
        frame[5] = (byte) (((size & 7) << 5) | 0x1f);
        frame[6] = (byte) 0xfc;
        System.arraycopy(data, 0, frame, 7, data.length);
        return frame;
    }
}
