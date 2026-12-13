package net.programmierecke.radiodroid2;

import net.programmierecke.radiodroid2.station.DataRadioStation;
import org.junit.Test;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public class RadioDroidPlaylistTest {
    private static final String A = "11111111-2222-3333-4444-555555555555";
    private static final String B = "22222222-2222-3333-4444-555555555555";

    private String entry(String id, String name) {
        return "#RADIOBROWSERUUID:" + id + "\n#EXTINF:-1," + name + "\nhttps://example.org/" + id + "\n\n";
    }

    @Test public void originalAndAutoExportsKeepOrderAndSkipDuplicates() throws Exception {
        String file = "#EXTM3U\n" + entry(A, "First") + entry(B, "Second") + entry(A, "Duplicate");
        DataRadioStation first = new DataRadioStation(), second = new DataRadioStation();
        first.StationUuid = A;
        second.StationUuid = B;
        List<DataRadioStation> result = RadioDroidPlaylist.read(new StringReader(file), ids -> {
            assertEquals(Arrays.asList(A, B), ids);
            return Arrays.asList(second, first);
        });
        assertEquals(Arrays.asList(first, second), result);
    }

    @Test public void missingStationUsesExportedNameAndStream() throws Exception {
        String file = "\uFEFF" + entry(A, "Radio, Montréal").replace("\n", "\r\n");
        List<DataRadioStation> result = RadioDroidPlaylist.read(new StringReader(file), ids -> null);
        assertEquals(1, result.size());
        assertEquals("Radio, Montréal", result.get(0).Name);
        assertEquals("https://example.org/" + A, result.get(0).StreamUrl);
        assertEquals("", result.get(0).TagsAll);
    }

    @Test public void invalidInputMakesNoDirectoryRequest() throws Exception {
        assertTrue(RadioDroidPlaylist.read(new StringReader(entry("invalid", "bad")), ids -> {
            fail("No UUIDs to resolve");
            return Collections.emptyList();
        }).isEmpty());
    }
}
