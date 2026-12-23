package net.programmierecke.radiodroid2.players.exoplayer;

import android.net.Uri;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory;
import com.google.android.exoplayer2.extractor.ExtractorOutput;
import com.google.android.exoplayer2.extractor.PositionHolder;
import com.google.android.exoplayer2.extractor.SeekMap;
import com.google.android.exoplayer2.extractor.TrackOutput;
import com.google.android.exoplayer2.source.BundledExtractorsAdapter;
import com.google.android.exoplayer2.source.ProgressiveMediaExtractor;
import com.google.android.exoplayer2.upstream.DataReader;
import com.google.android.exoplayer2.util.ParsableByteArray;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Observes complete audio samples without modifying the normal extractor or live playback. */
final class FillerExtractor implements ProgressiveMediaExtractor {
    private final BundledExtractorsAdapter delegate = new BundledExtractorsAdapter(new DefaultExtractorsFactory());
    private final FillerFrames frames;
    private boolean initialized;

    FillerExtractor(FillerFrames frames) { this.frames = frames; }

    @Override public void init(DataReader reader, Uri uri, Map<String, List<String>> headers,
            long position, long length, ExtractorOutput output) throws IOException {
        if (initialized || position != 0) frames.invalidate();
        initialized = true;
        delegate.init(reader, uri, headers, position, length, new ExtractorOutput() {
            @Override public TrackOutput track(int id, int type) {
                TrackOutput target = output.track(id, type);
                return type == C.TRACK_TYPE_AUDIO ? new AudioTrack(target) : target;
            }
            @Override public void endTracks() { output.endTracks(); }
            @Override public void seekMap(SeekMap map) { output.seekMap(map); }
        });
    }

    @Override public void release() { delegate.release(); frames.invalidate(); }
    @Override public void disableSeekingOnMp3Streams() { delegate.disableSeekingOnMp3Streams(); }
    @Override public long getCurrentInputPosition() { return delegate.getCurrentInputPosition(); }
    @Override public void seek(long position, long timeUs) {
        if (position != 0 || timeUs != 0) frames.invalidate();
        delegate.seek(position, timeUs);
    }
    @Override public int read(PositionHolder pos) throws IOException { return delegate.read(pos); }

    private final class AudioTrack implements TrackOutput {
        private final TrackOutput target;
        private final ByteArrayOutputStream sample = new ByteArrayOutputStream(8192);
        private String extension;
        private byte[] aacConfig;
        private boolean disabled;
        AudioTrack(TrackOutput target) { this.target = target; }

        @Override public void format(Format format) {
            target.format(format);
            String next = "audio/mpeg".equals(format.sampleMimeType) ? "mp3"
                    : "audio/mp4a-latm".equals(format.sampleMimeType) ? "aac" : null;
            if (next == null || (extension != null && !extension.equals(next))) {
                disable();
                return;
            }
            extension = next;
            aacConfig = format.initializationData.isEmpty() ? null : format.initializationData.get(0);
            if ("aac".equals(extension) && FillerFrames.adts(new byte[]{0}, aacConfig) == null) disable();
        }

        private void disable() {
            disabled = true;
            sample.reset();
            frames.invalidate();
        }

        private void copy(byte[] data, int offset, int length, int part) {
            if (disabled || extension == null || length <= 0) return;
            if (part != SAMPLE_DATA_PART_MAIN || sample.size() + length > 65536) { disable(); return; }
            sample.write(data, offset, length);
        }

        @Override public int sampleData(DataReader input, int length, boolean allowEnd, int part) throws IOException {
            if (disabled || extension == null) return target.sampleData(input, length, allowEnd, part);
            return target.sampleData((data, offset, count) -> {
                int read = input.read(data, offset, count);
                if (read > 0) copy(data, offset, read, part);
                return read;
            }, length, allowEnd, part);
        }

        @Override public void sampleData(ParsableByteArray data, int length, int part) {
            copy(data.getData(), data.getPosition(), length, part);
            target.sampleData(data, length, part);
        }

        @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData crypto) {
            target.sampleMetadata(timeUs, flags, size, offset, crypto);
            if (disabled || extension == null) return;
            if (crypto != null || offset != 0 || size != sample.size()) { disable(); return; }
            byte[] data = sample.toByteArray();
            sample.reset();
            if ("aac".equals(extension)) data = FillerFrames.adts(data, aacConfig);
            if (data == null) { disable(); return; }
            frames.append(timeUs, extension, data);
        }
    }
}
