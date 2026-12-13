package net.programmierecke.radiodroid2.station.live.metadata;

import org.junit.Test;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.*;

public class MusicBrainzTest {
    private static final String ROOT = "https://coverartarchive.org/release/";
    private static final String BASE = "12345678-abcd-4000-8000-00000000000";

    private String release(int i, String type) {
        return "{\"id\":\"" + BASE + i + "\",\"release-group\":{\"primary-type\":\"" + type + "\"}}";
    }

    private String response(String releases) {
        return "{\"recordings\":[{\"title\":\"Héroes\",\"artist-credit\":[{\"name\":\"David Bowie\"}],"
                + "\"releases\":[" + releases + "]}]}";
    }

    @Test public void prefersAlbumAndLimitsDistinctImages() {
        String album = release(1, "Album");
        String json = response(release(2,"Single") + "," + album + "," + album + ","
                + release(3,"Single") + "," + release(4,"Single"));
        List<String> urls = MusicBrainz.candidates(json, "DAVID BOWIE", "Heroes");
        assertEquals(Arrays.asList(ROOT + BASE + "1/front-500", ROOT + BASE + "2/front-500",
                ROOT + BASE + "3/front-500"), urls);
    }

    @Test public void rejectsUnrelatedSongsAndMissingReleases() {
        String json = response(release(1, "Album"));
        assertTrue(MusicBrainz.candidates(json, "Another artist", "Heroes").isEmpty());
        assertTrue(MusicBrainz.candidates(json, "David Bowie", "Changes").isEmpty());
        assertTrue(MusicBrainz.candidates(response(""), "David Bowie", "Heroes").isEmpty());
        assertTrue(MusicBrainz.candidates(response("{\"id\":\"bad\"}"), "David Bowie", "Heroes").isEmpty());
    }

    @Test public void escapesSpecialCharacters() {
        assertEquals("recording:\"A \\\"B\\\" + C\" AND artist:\"Earth, Wind & Fire\"",
                MusicBrainz.searchUrl("Earth, Wind & Fire", "A \"B\" + C").queryParameter("query"));
    }

    @Test public void fallbackRequiresConfiguredKey() {
        assertFalse(TrackMetadataSearcher.useLastFm(null));
        assertFalse(TrackMetadataSearcher.useLastFm("  "));
        assertTrue(TrackMetadataSearcher.useLastFm("example"));
    }
}
