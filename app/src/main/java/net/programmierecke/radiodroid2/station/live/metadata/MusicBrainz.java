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
    private long nextRequest;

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
                .addQueryParameter("fmt", "json").addQueryParameter("limit", "8").build();
    }

    // Only called by the shared, single-threaded artwork worker.
    List<String> find(String artist, String track) throws IOException, InterruptedException {
        long delay = nextRequest - System.nanoTime() / 1000000L;
        if (delay > 1100) return Collections.emptyList();
        if (delay > 0) Thread.sleep(delay);
        Request request = new Request.Builder().url(searchUrl(artist, track)).build();
        nextRequest = System.nanoTime() / 1000000L + 1100;
        try (Response response = client.newCall(request).execute()) {
            if (response.code() == 429 || response.code() == 503) {
                nextRequest = System.nanoTime() / 1000000L + 60000;
            }
            if (!response.isSuccessful() || response.body() == null) return Collections.emptyList();
            return candidates(response.body().string(), artist, track);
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

    static List<String> candidates(String json, String artist, String track) {
        Set<String> albums = new LinkedHashSet<>();
        Set<String> others = new LinkedHashSet<>();
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        if (!root.has("recordings")) return Collections.emptyList();
        String who = normalize(artist), title = normalize(track);
        if (who.isEmpty() || title.isEmpty()) return Collections.emptyList();
        for (JsonElement recording : root.getAsJsonArray("recordings")) {
            JsonObject item = recording.getAsJsonObject();
            if (!title.equals(normalize(value(item, "title"))) ||
                    !item.has("artist-credit") || !item.has("releases")) continue;
            StringBuilder credit = new StringBuilder();
            for (JsonElement part : item.getAsJsonArray("artist-credit")) {
                JsonObject c = part.getAsJsonObject();
                String name = value(c, "name");
                if (name.isEmpty() && c.has("artist")) name = value(c.getAsJsonObject("artist"), "name");
                credit.append(name).append(value(c, "joinphrase"));
            }
            if (!who.equals(normalize(credit.toString()))) continue;
            for (JsonElement release : item.getAsJsonArray("releases")) {
                JsonObject r = release.getAsJsonObject();
                String id = value(r, "id");
                if (!id.matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) continue;
                JsonObject group = r.getAsJsonObject("release-group");
                boolean album = group != null && "Album".equals(value(group, "primary-type"))
                        && (!group.has("secondary-types") || group.getAsJsonArray("secondary-types").size() == 0);
                (album ? albums : others).add("https://coverartarchive.org/release/" + id + "/front-500");
            }
        }
        albums.addAll(others);
        List<String> urls = new ArrayList<>(albums);
        return urls.subList(0, Math.min(3, urls.size()));
    }
}
