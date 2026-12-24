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
    static final long MAX_AGE = 60 * 60 * 1000L;
    static final long PREFERRED_AGE = 30 * 60 * 1000L;
    static final long MAX_BYTES = 160 * 1024 * 1024L;
    private final File directory;

    FillerCache(File directory) { this.directory = directory; }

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

    private void remove(Song song) { song.audio.delete(); song.info.delete(); }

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
                        || song.recorded > now || now - song.recorded >= MAX_AGE) {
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
        while (!songs.isEmpty() && total > MAX_BYTES) {
            Song song = songs.remove(0);
            total -= song.audio.length();
            remove(song);
        }
        return songs;
    }

    boolean store(String station, String artist, String title, long recorded, FillerFrames.Clip clip, long now) {
        List<Song> songs = prune(now);
        if (recorded > now || now - recorded >= MAX_AGE || clip == null) return false;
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

    /** Prefer unused songs 30–60 minutes old, then younger unused songs. Never repeat a clip. */
    Song select(String station, long now) {
        Song selected = null;
        for (Song song : prune(now)) {
            if (!station.equals(song.station) || song.used != 0) continue;
            if (selected == null || (now - song.recorded >= PREFERRED_AGE
                    && now - selected.recorded < PREFERRED_AGE)) selected = song;
        }
        return selected;
    }

    /** Selection alone is not consumption: a prepared song may never be heard. */
    boolean markUsed(Song song, long now) {
        try {
            Properties p = load(song.info);
            if (!"0".equals(p.getProperty("used", "0"))) return false;
            p.setProperty("used", Long.toString(now));
            return writeInfo(song.info, p);
        } catch (IOException | RuntimeException failed) { return false; }
    }

    Song take(String station, long now) {
        Song selected = select(station, now);
        return selected != null && markUsed(selected, now) ? selected : null;
    }
}
