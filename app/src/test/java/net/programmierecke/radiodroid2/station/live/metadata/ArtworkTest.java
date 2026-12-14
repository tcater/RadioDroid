package net.programmierecke.radiodroid2.station.live.metadata;

import org.junit.Test;
import java.util.Arrays;
import static org.junit.Assert.*;

public class ArtworkTest {
    @Test public void completedOnly() {
        assertTrue(ArtworkDiagnostics.summary(6, 7, 3, 4).contains("46.2%"));
        assertTrue(ArtworkDiagnostics.summary(0, 0, 1, 1).contains("n/a"));
    }

    @Test public void sanitizesLinks() {
        assertEquals("Song [link]", ArtworkDiagnostics.clean("Song\nhttps://example.org/?key=secret"));
        assertNull(ArtworkDiagnostics.provider("unrelated.example"));
    }

    @Test public void fallbackFiltersAndRanks() {
        String root = "https://cdn-images.dzcdn.net/images/cover/";
        String row = "{'title':'Wonderwall','artist':{'name':'Oasis'},'album':{'title':'Greatest Hits','cover_big':'" + root + "a.jpg'}}";
        String json = "{'data':[" + row.replace("Oasis", "Someone Else").replace("a.jpg", "c.jpg")
                + "," + row.replace("dzcdn.net","example.org") + "," + row + ","
                + row.replace("Greatest Hits","Morning Glory").replace("a.jpg","b.jpg") + "]}";
        assertEquals(Arrays.asList(root + "b.jpg", root + "a.jpg"),
                DeezerSearch.candidates(json.replace((char)39, (char)34), "Oasis", "Wonderwall"));
    }
}
