package net.programmierecke.radiodroid2.players.exoplayer;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** Private disk cache of completed, confirmed music clips. All I/O runs on the filler worker. */
final class FillerCache {
    static final long MAX_BYTES = 160 * 1024 * 1024L;
    private final File directory;
    private final long maxBytes;

    FillerCache(File directory) { this(directory, MAX_BYTES); }
    FillerCache(File directory, long maxBytes) {
        this.directory = directory;
        this.maxBytes = maxBytes;
    }

    static final class Song {
        final File audio, info;
        final String station, artist, title;
        final long recorded, used, durationMs;
        Song(File audio, File info, Properties props) {
            this.audio = audio;
            this.info = info;
            station = props.getProperty("station", "");
            artist = props.getProperty("artist", "");
            title = props.getProperty("title", "");
            recorded = Long.parseLong(props.getProperty("recorded", "0"));
            durationMs = Long.parseLong(props.getProperty("duration", "0"));
            used = Long.parseLong(props.getProperty("used", "0"));
        }

        String key() { return (station + "\n" + artist + "\n" + title).toLowerCase(Locale.ROOT); }
    }

    private Properties load(File info) throws IOException {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(info)) { p.load(in); }
        return p;
    }

    private boolean writeInfo(File file, Properties p) throws IOException {
        File temp = new File(directory, file.getName() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) { p.store(out, null); }
            return temp.renameTo(file);
        } finally { temp.delete(); }
    }

    void remove(Song song) { song.audio.delete(); song.info.delete(); }

    List<Song> prune(long now) {
        directory.mkdirs();
        List<Song> songs = new ArrayList<>();
        File[] files = directory.listFiles();
        if (files == null) return songs;
        Set<String> referenced = new HashSet<>();
        for (File info : files) {
            if (!info.getName().endsWith(".properties")) continue;
            try {
                Properties p = load(info);
                String ext = p.getProperty("extension", "");
                if (!"aac".equals(ext) && !"mp3".equals(ext)) throw new IOException("Invalid format");
                String base = info.getName().substring(0, info.getName().length() - ".properties".length());
                File audio = new File(directory, base + "." + ext);
                Song song = new Song(audio, info, p);
                if (!audio.isFile() || audio.length() <= 0 || song.station.isEmpty()
                        || song.artist.isEmpty() || song.title.isEmpty() || song.durationMs < 20000
                        || song.recorded <= 0 || song.recorded > now) {
                    remove(song);
                    continue;
                }
                songs.add(song);
                referenced.add(audio.getName());
            } catch (IOException | RuntimeException invalid) { info.delete(); }
        }
        for (File f : files) {
            if ((f.getName().endsWith(".aac") || f.getName().endsWith(".mp3")) && !referenced.contains(f.getName())
                    || f.getName().endsWith(".tmp")) f.delete();
        }
        Collections.sort(songs, (left, right) -> left.recorded < right.recorded ? -1 : left.recorded == right.recorded ? 0 : 1);
        long total = 0;
        for (Song song : songs) total += song.audio.length();
        while (!songs.isEmpty() && total > maxBytes) {
            Song song = songs.remove(0);
            total -= song.audio.length();
            remove(song);
        }
        return songs;
    }

    boolean store(String station, String artist, String title, long recorded, FillerFrames.Clip clip, long now) {
        if (recorded <= 0 || recorded > now || clip == null) return false;
        List<Song> songs = prune(now);
        String key = (station + "\n" + artist + "\n" + title).toLowerCase(Locale.ROOT);
        for (Song song : songs) if (song.key().equals(key)) return false;
        String id = UUID.randomUUID().toString();
        File temp = new File(directory, id + ".tmp");
        File audio = new File(directory, id + "." + clip.extension);
        File info = new File(directory, id + ".properties");
        try {
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(temp))) {
                for (FillerFrames.Frame frame : clip.frames) out.write(frame.data);
            }
            if (!temp.renameTo(audio)) return false;
            Properties p = new Properties();
            p.setProperty("station", station);
            p.setProperty("artist", artist);
            p.setProperty("title", title);
            p.setProperty("recorded", Long.toString(recorded));
            p.setProperty("duration", Long.toString(clip.durationMs));
            p.setProperty("used", "0");
            p.setProperty("extension", clip.extension);
            if (!writeInfo(info, p)) return false;
            prune(now);
            return audio.isFile();
        } catch (IOException | RuntimeException failed) { return false; }
        finally {
            temp.delete();
            if (!info.isFile()) audio.delete();
        }
    }

    static final class Selection {
        final Song song;
        final int total, available, unused;
        final long bytes;
        Selection(Song song, int total, int available, int unused, long bytes) {
            this.song = song;
            this.total = total;
            this.available = available;
            this.unused = unused;
            this.bytes = bytes;
        }
    }

    /** Oldest unused entry first; if none remain, least recently used.
     *  Entries are retained until the byte limit is reached, independent of age. */
    Selection selectWithStats(String station, long now) {
        List<Song> songs = prune(now);
        Song oldestUnused = null, leastRecentlyUsed = null;
        int available = 0, unused = 0;
        long bytes = 0;
        for (Song song : songs) {
            bytes += song.audio.length();
            if (!station.equals(song.station)) continue;
            available++;
            if (song.used == 0) {
                unused++;
                if (oldestUnused == null) oldestUnused = song;
            } else if (leastRecentlyUsed == null || song.used < leastRecentlyUsed.used) {
                leastRecentlyUsed = song;
            }
        }
        return new Selection(oldestUnused != null ? oldestUnused : leastRecentlyUsed,
                songs.size(), available, unused, bytes);
    }

    Song select(String station, long now) {
        return selectWithStats(station, now).song;
    }

    /** Selection alone is not consumption: a prepared song may never be heard. */
    boolean markUsed(Song song, long now) {
        try {
            Properties p = load(song.info);
            if (now <= 0) return false;
            p.setProperty("used", Long.toString(now));
            return writeInfo(song.info, p);
        } catch (IOException | RuntimeException failed) { return false; }
    }

    Song take(String station, long now) {
        Song selected = select(station, now);
        return selected != null && markUsed(selected, now) ? selected : null;
    }
}
