package net.programmierecke.radiodroid2;

import net.programmierecke.radiodroid2.station.DataRadioStation;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class RadioDroidPlaylist {
    static final String PREFIX = "#RADIOBROWSERUUID:";
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    interface Lookup {
        List<DataRadioStation> get(List<String> ids);
    }

    static List<DataRadioStation> read(Reader input, Lookup lookup) throws IOException {
        Map<String, DataRadioStation> entries = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(input)) {
            String line;
            DataRadioStation current = null;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("\uFEFF")) line = line.substring(1);
                line = line.trim();
                if (line.startsWith(PREFIX)) {
                    current = null;
                    String id = line.substring(PREFIX.length()).trim().toLowerCase(Locale.ROOT);
                    if (!UUID.matcher(id).matches() || entries.containsKey(id)) continue;
                    current = new DataRadioStation();
                    current.StationUuid = id;
                    current.Name = current.StreamUrl = "";
                    current.HomePageUrl = current.IconUrl = current.TagsAll = current.Language = "";
                    current.Country = current.CountryCode = current.State = current.Codec = "";
                    entries.put(id, current);
                } else if (current != null && line.startsWith("#EXTINF:") && line.contains(",")) {
                    current.Name = line.substring(line.indexOf(',') + 1).trim();
                } else if (current != null && !line.isEmpty() && !line.startsWith("#")) {
                    if (line.startsWith("https://") || line.startsWith("http://")) current.StreamUrl = line;
                    current = null;
                }
            }
        }

        // The directory can omit retired stations or return them in a different order.
        List<String> ids = new ArrayList<>(entries.keySet());
        Map<String, DataRadioStation> resolved = new HashMap<>();
        for (int i = 0; i < ids.size(); i += 50) {
            List<DataRadioStation> batch = lookup.get(ids.subList(i, Math.min(i + 50, ids.size())));
            if (batch == null) break;
            for (DataRadioStation station : batch) {
                if (station != null && station.StationUuid != null)
                    resolved.put(station.StationUuid.toLowerCase(Locale.ROOT), station);
            }
        }
        List<DataRadioStation> ordered = new ArrayList<>();
        for (DataRadioStation saved : entries.values()) {
            DataRadioStation station = resolved.get(saved.StationUuid);
            if (station != null) {
                ordered.add(station);
            } else if (!saved.StreamUrl.isEmpty()) {
                if (saved.Name.isEmpty()) saved.Name = saved.StreamUrl;
                ordered.add(saved);
            }
        }
        return ordered;
    }
}
