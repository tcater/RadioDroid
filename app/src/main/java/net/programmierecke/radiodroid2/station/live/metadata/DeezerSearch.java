package net.programmierecke.radiodroid2.station.live.metadata;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

final class DeezerSearch {
    private final OkHttpClient client;
    private volatile Call request;
    private long cooldown;

    DeezerSearch(OkHttpClient client) { this.client = client; }

    void cancel() {
        Call call = request;
        if (call != null) call.cancel();
    }

    List<String> find(String artist, String track) throws IOException {
        if (System.nanoTime() < cooldown) return Collections.emptyList();
        HttpUrl url = new HttpUrl.Builder().scheme("https").host("api.deezer.com")
                .addPathSegment("search").addQueryParameter("limit", "12")
                .addQueryParameter("q", artist.trim() + " " + MusicBrainz.cleanTitle(track)).build();
        request = client.newCall(new Request.Builder().url(url).build());
        try {
            if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
            try (Response response = request.execute()) {
                if (response.code() == 429 || response.code() == 503) {
                    cooldown = System.nanoTime() + 60000000000L;
                }
                if (!response.isSuccessful() || response.body() == null) throw new IOException();
                return candidates(response.body().string(), artist, track);
            }
        } finally {
            request = null;
        }
    }

    private static String text(JsonObject obj, String key) {
        JsonElement value = obj.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    static List<String> candidates(String json, String artist, String track) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        if (!root.has("data") || !root.get("data").isJsonArray()) return Collections.emptyList();
        Set<String> albums = new LinkedHashSet<>(), compilations = new LinkedHashSet<>();
        for (JsonElement element : root.getAsJsonArray("data")) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            if (!row.has("artist") || !row.get("artist").isJsonObject()
                    || !row.has("album") || !row.get("album").isJsonObject()) continue;
            String credit = text(row.getAsJsonObject("artist"), "name");
            String title = text(row, "title_short");
            if (title.isEmpty()) title = text(row, "title");
            if (!MusicBrainz.matches(artist, track, credit, title)) continue;
            JsonObject album = row.getAsJsonObject("album");
            String name = text(album, "title").toLowerCase(Locale.ROOT);
            boolean compilation = name.matches(".*(greatest hits|best of|compilation|various artists|karaoke|tribute to|essential hits).*");
            for (String field : new String[]{"cover_big", "cover_medium", "cover"}) {
                HttpUrl url = HttpUrl.parse(text(album, field));
                if (url == null || !url.isHttps() || !url.host().endsWith(".dzcdn.net")
                        || !url.username().isEmpty() || !url.password().isEmpty()
                        || !url.encodedPath().startsWith("/images/cover/")) continue;
                (compilation ? compilations : albums).add(url.toString());
                break;
            }
        }
        albums.addAll(compilations);
        List<String> urls = new ArrayList<>(albums);
        return urls.subList(0, Math.min(2, urls.size()));
    }
}
