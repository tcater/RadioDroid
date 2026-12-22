package net.programmierecke.radiodroid2.station.live.metadata;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Locale;

/** Parsed Triton STWCue; preview events are intentionally not applied to playback. */
public final class TritonCue {
    public final long timestampMs;
    public final String type;
    public final String name;
    public final String artist;
    public final String title;
    public final String adType;
    public final String adId;
    public final String cueId;
    public final String duration;
    public final String start;

    private TritonCue(JsonObject event) {
        type = text(event, "type");
        name = text(event, "name");
        long parsed;
        try {
            parsed = Long.parseLong(text(event, "timestamp"));
        } catch (NumberFormatException e) {
            parsed = -1;
        }
        timestampMs = parsed;
        JsonElement parameters = event.get("parameters");
        JsonObject fields = parameters != null && parameters.isJsonObject()
                ? parameters.getAsJsonObject() : new JsonObject();
        artist = text(fields, "track_artist_name");
        title = text(fields, "cue_title");
        adType = text(fields, "ad_type");
        adId = text(fields, "ad_id");
        cueId = text(fields, "cue_id");
        duration = text(fields, "cue_time_duration");
        start = text(fields, "cue_time_start");
    }

    public static TritonCue parse(String json) {
        JsonElement root = JsonParser.parseString(json);
        return root.isJsonObject() ? new TritonCue(root.getAsJsonObject()) : null;
    }

    private static String text(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString().trim() : "";
    }

    public boolean isTimedCue() {
        return timestampMs >= 0 && "onCuePoint".equals(type);
    }

    public boolean hasTrack() {
        return isTimedCue() && "track".equalsIgnoreCase(name) && !artist.isEmpty() && !title.isEmpty();
    }

    /** Only the dynamically inserted format observed in the GOLD diagnostics.
     * Its durations are integer milliseconds, unlike named linear ads. */
    public long insertedAdDurationMs() {
        if (!isTimedCue() || !"ad".equalsIgnoreCase(name)
                || !"break".equalsIgnoreCase(adType) || !"Commercial Break".equalsIgnoreCase(title)
                || !artist.isEmpty() || adId.isEmpty()) return 0;
        try {
            long ms = Long.parseLong(duration);
            return ms >= 1000 && ms <= 120000 ? ms : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    public boolean endsInsertedAd() {
        return isTimedCue() && ("track".equalsIgnoreCase(name)
                || ("ad".equalsIgnoreCase(name) && insertedAdDurationMs() == 0));
    }

    public String describe() {
        return String.format(Locale.US, "cueMs=%d name=%s adType=%s artist=%s title=%s cueId=%s duration=%s start=%s",
                timestampMs, name, adType, artist, title, cueId, duration, start);
    }
}
