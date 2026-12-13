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
                ROOT + BASE + "3/front-500", ROOT + BASE + "4/front-500"), urls);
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

    @Test public void stationVersionLabelsDoNotChangeSongIdentity() {
        assertEquals("Somebody To Love", MusicBrainz.cleanTitle("Somebody To Love (Live) [Wembley '92]"));
        assertTrue(MusicBrainz.matches("Bruce Springsteen", "Born In The U.S.A [Short Edit]",
                "Bruce Springsteen", "Born in the U.S.A."));
        assertTrue(MusicBrainz.matches("The Pointer Sisters", "Jump (For My Love)",
                "Pointer Sisters", "Jump"));
        assertFalse(MusicBrainz.matches("The Pointer Sisters", "Jump (For My Love)", "Van Halen", "Jump"));
        assertEquals("Happy Xmas (War Is Over)", MusicBrainz.cleanTitle("Happy Xmas (War Is Over)"));
    }

    @Test public void creditOrderAndJoinPhrasesCanVary() {
        assertTrue(MusicBrainz.matches("George Michael & Queen", "Somebody To Love (Live) [Wembley '92]",
                "Queen feat. George Michael", "Somebody to Love"));
        assertTrue(MusicBrainz.matches("Queen & David Bowie", "Under Pressure",
                "David Bowie and Queen", "Under Pressure"));
        assertFalse(MusicBrainz.matches("Queen & David Bowie", "Under Pressure", "Queen", "Under Pressure"));
        String duet = response(release(1, "Single")).replace("Héroes", "Under Pressure")
                .replace("{\"name\":\"David Bowie\"}", "{\"name\":\"David Bowie\",\"joinphrase\":\" / \"},{\"name\":\"Queen\"}");
        assertEquals(1, MusicBrainz.candidates(duet, "Queen & David Bowie", "Under Pressure").size());
    }

    @Test public void earlierExactMatchesStillWork() {
        for (String track : Arrays.asList("John Lennon - Happy Xmas (War Is Over)",
                "Creedence Clearwater Revival - Looking Out My Back Door",
                "Icehouse - Electric Blue", "Survivor - Eye of the Tiger")) {
            String[] parts = track.split(" - ", 2);
            assertTrue(MusicBrainz.matches(parts[0], parts[1], parts[0], parts[1]));
        }
    }

    @Test public void punctuationVariantsAndPlainTitles() {
        assertEquals("Hey Ya", MusicBrainz.plainTitle("Hey Ya!"));
        assertTrue(MusicBrainz.matches("Outkast", "Hey Ya!", "OutKast", "Hey Ya"));
        assertTrue(MusicBrainz.matches("Kiss", "I Was Made For Lovin' You",
                "KISS", "I Was Made for Lovin’ You"));
        assertTrue(MusicBrainz.matches("Oasis", "Wonderwall", "Oasis", "Wonderwall"));
        assertFalse(MusicBrainz.matches("Oasis", "Wonderwall", "Another Band", "Wonderwall"));
    }

    @Test public void retriesRespectCooldownAndHaveAnEnd() {
        assertEquals(10000L, TrackMetadataSearcher.retryDelay(0, 0));
        assertEquals(30000L, TrackMetadataSearcher.retryDelay(1, 1000));
        assertEquals(60000L, TrackMetadataSearcher.retryDelay(2, 0));
        assertEquals(90000L, TrackMetadataSearcher.retryDelay(0, 90000));
        assertEquals(-1L, TrackMetadataSearcher.retryDelay(3, 0));
    }

    @Test public void retryChecksNewPressingsAndCanRetrySmallSets() {
        List<String> releases = Arrays.asList("a","b","c","d","e","f","g");
        assertEquals(Arrays.asList("f","g","a","b","c"), MusicBrainz.window(releases, 1));
        assertEquals(Arrays.asList("a"), MusicBrainz.window(Arrays.asList("a"), 2));
        assertTrue(MusicBrainz.window(java.util.Collections.emptyList(), 0).isEmpty());
    }

    @Test public void groupCoverPrecedesIndividualEditionsAndIsDeduplicated() {
        String group = "\"id\":\"" + BASE + "9\",\"primary-type\"";
        String album = (release(1, "Album") + "," + release(2, "Album"))
                .replace("\"primary-type\"", group);
        List<String> urls = MusicBrainz.candidates(response(album), "David Bowie", "Heroes");
        assertEquals(Arrays.asList("https://coverartarchive.org/release-group/" + BASE + "9/front-500",
                ROOT + BASE + "1/front-500", ROOT + BASE + "2/front-500"), urls);
    }

    @Test public void missingGroupStillAllowsReleaseAndBadGroupIdIsIgnored() {
        String invalid = release(1, "Album").replace("\"primary-type\"", "\"id\":\"bad\",\"primary-type\"");
        assertEquals(Arrays.asList(ROOT + BASE + "1/front-500"),
                MusicBrainz.candidates(response(invalid), "David Bowie", "Heroes"));
    }
}
