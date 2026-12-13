package net.programmierecke.radiodroid2.station.live.metadata;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

final class MusicBrainz {
    private final OkHttpClient client;
    private volatile long nextRequest;
    private volatile okhttp3.Call inFlight;

    void cancel() {
        okhttp3.Call call = inFlight;
        if (call != null) call.cancel();
    }

    long waitMillis() {
        return Math.max(0, nextRequest - System.nanoTime() / 1000000L);
    }

    static String plainTitle(String title) {
        return title.replaceAll("['’‘ʼ]", "").replaceAll("[!?.,:;]+", " ").trim().replaceAll(" +", " ");
    }

    static List<String> window(List<String> urls, int attempt) {
        int count = Math.min(5, urls.size());
        List<String> selected = new ArrayList<>(count);
        for (int i = 0; i < count; i++) selected.add(urls.get((attempt * count + i) % urls.size()));
        return selected;
    }

    MusicBrainz(OkHttpClient client) {
        this.client = client;
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static HttpUrl searchUrl(String artist, String track) {
        return new HttpUrl.Builder().scheme("https").host("musicbrainz.org")
                .addPathSegments("ws/2/recording/")
                .addQueryParameter("query", "recording:" + quote(track) + " AND artist:" + quote(artist))
                .addQueryParameter("fmt", "json").addQueryParameter("limit", "15").build();
    }

    // Only called by the shared, single-threaded artwork worker.
    List<String> find(String artist, String track) throws IOException, InterruptedException {
        String cleaned = cleanTitle(track);
        List<String> results = search(artist, track, searchUrl(artist, cleaned));
        if (!results.isEmpty()) return results;
        // Search a shorter phrase for collaborations or omitted subtitles. Still validate both fields.
        String lead = leadArtist(artist);
        String shortTrack = plainTitle(shortTitle(cleaned));
        if (shortTrack.isEmpty() || (lead.equals(artist) && cleaned.equals(shortTrack))) return results;
        return search(artist, track, searchUrl(lead, shortTrack));
    }

    private List<String> search(String artist, String track, HttpUrl query) throws IOException, InterruptedException {
        long delay = waitMillis();
        if (delay > 1100) throw new IOException("MusicBrainz cooldown");
        if (delay > 0) Thread.sleep(delay);
        Request request = new Request.Builder().url(query).build();
        nextRequest = System.nanoTime() / 1000000L + 1100;
        inFlight = client.newCall(request);
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try (Response response = inFlight.execute()) {
                if (response.code() == 429 || response.code() == 503) {
                    long seconds = 60;
                    try {
                        seconds = Math.max(seconds, Long.parseLong(response.header("Retry-After", "60")));
                    } catch (NumberFormatException ignored) {
                        // Use a minute if the server supplied a date instead of a delay.
                    }
                    nextRequest = System.nanoTime() / 1000000L + Math.min(seconds, 86400) * 1000L;
                }
                if (!response.isSuccessful() || response.body() == null) {
                    android.util.Log.d("RadioDroidArt", "MusicBrainz HTTP " + response.code());
                    throw new IOException("MusicBrainz unavailable");
                }
                return candidates(response.body().string(), artist, track);
            }
        } finally {
            inFlight = null;
        }
    }

    private static String value(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).toLowerCase(Locale.ROOT)
                .replace("&", "and").replaceAll("[^\\p{L}\\p{N}]", "");
    }

    // Keep meaningful subtitles such as "(For My Love)" and remove radio version labels only.
    static String cleanTitle(String title) {
        String previous;
        do {
            previous = title;
            title = title.trim().replaceFirst("(?i)\\s*(?:\\[[^\\]]+\\]|\\((?:live|radio edit|short edit|single version|album version|remastered)(?:[ ,:-][^)]*)?\\)|[-–—] (?:live|radio edit|short edit|remastered)(?: .*)?)$", "").trim();
        } while (!title.equals(previous));
        return title.isEmpty() ? previous : title;
    }

    private static String artistKey(String artist) {
        List<String> names = new ArrayList<>();
        for (String part : artist.split("(?i)\\s+(?:&|and|with|feat\\.?|featuring|ft\\.?)\\s+")) {
            names.add(normalize(part.trim().replaceFirst("(?i)^the\\s+", "")));
        }
        Collections.sort(names);
        return names.toString();
    }

    static boolean matches(String artist, String title, String credit, String recording) {
        if (!artistKey(artist).equals(artistKey(credit))) return false;
        String a = normalize(cleanTitle(title)), b = normalize(cleanTitle(recording));
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        // Some stations or catalogues omit the parenthetical portion of a song title.
        String shortA = normalize(shortTitle(cleanTitle(title)));
        String shortB = normalize(shortTitle(cleanTitle(recording)));
        return (shortA.length() >= 4 && shortA.equals(b)) || (shortB.length() >= 4 && shortB.equals(a));
    }

    private static String shortTitle(String title) {
        return title.replaceFirst("\\s+\\([^()]+\\)$", "").trim();
    }

    private static String leadArtist(String artist) {
        return artist.split("(?i)\\s+(?:&|and|with|feat\\.?|featuring|ft\\.?)\\s+", 2)[0]
                .replaceFirst("(?i)^the\\s+", "");
    }

    static List<String> candidates(String json, String artist, String track) {
        List<String> preferred = new ArrayList<>();
        Set<String> groups = new LinkedHashSet<>();
        Set<String> otherGroups = new LinkedHashSet<>();
        Set<String> albums = new LinkedHashSet<>();
        Set<String> others = new LinkedHashSet<>();
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        if (!root.has("recordings")) return Collections.emptyList();
        String who = normalize(artist), title = normalize(track);
        if (who.isEmpty() || title.isEmpty()) return Collections.emptyList();
        for (JsonElement recording : root.getAsJsonArray("recordings")) {
            JsonObject item = recording.getAsJsonObject();
            if (!item.has("artist-credit") || !item.has("releases")) continue;
            StringBuilder credit = new StringBuilder();
            for (JsonElement part : item.getAsJsonArray("artist-credit")) {
                JsonObject c = part.getAsJsonObject();
                String name = value(c, "name");
                if (name.isEmpty() && c.has("artist")) name = value(c.getAsJsonObject("artist"), "name");
                if (credit.length() > 0) credit.append(" & ");
                credit.append(name);
            }
            if (!matches(artist, track, credit.toString(), value(item, "title"))) continue;
            for (JsonElement release : item.getAsJsonArray("releases")) {
                JsonObject r = release.getAsJsonObject();
                String id = value(r, "id");
                if (!id.matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) continue;
                JsonObject group = r.getAsJsonObject("release-group");
                boolean album = group != null && "Album".equals(value(group, "primary-type"))
                        && (!group.has("secondary-types") || group.getAsJsonArray("secondary-types").size() == 0);
                String url = "https://coverartarchive.org/release/" + id + "/front-500";
                String groupId = group == null ? "" : value(group, "id");
                if (groupId.matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) {
                    String front = "https://coverartarchive.org/release-group/" + groupId + "/front-500";
                    if (album) {
                        if (groups.add(front)) preferred.add(url);
                    } else {
                        otherGroups.add(front);
                    }
                }
                (album ? albums : others).add(url);
            }
        }
        // Interleave album groups with representative editions so one failed endpoint
        // cannot consume every slot in the first attempt.
        Set<String> ordered = new LinkedHashSet<>();
        java.util.Iterator<String> editions = preferred.iterator();
        for (String group : groups) {
            ordered.add(group);
            ordered.add(editions.next());
        }
        ordered.addAll(albums);
        ordered.addAll(otherGroups);
        ordered.addAll(others);
        List<String> urls = new ArrayList<>(ordered);
        return urls.subList(0, Math.min(20, urls.size()));
    }
}
