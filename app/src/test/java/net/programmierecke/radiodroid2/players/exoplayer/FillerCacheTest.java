package net.programmierecke.radiodroid2.players.exoplayer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.util.Collections;
import static org.junit.Assert.*;

public class FillerCacheTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final long NOW = 100000000L;
    private FillerFrames.Clip clip() {
        return new FillerFrames.Clip("mp3", Collections.singletonList(
                new FillerFrames.Frame(0, new byte[]{1, 2, 3, 4})), 120000);
    }

    @Test public void prefersOlderMusicAndPersistsUseAcrossInstancesAndStations() throws Exception {
        File dir = temporary.newFolder();
        FillerCache cache = new FillerCache(dir);
        assertTrue(cache.store("GOLD", "Artist", "Recent", NOW - 300000, clip(), NOW));
        assertTrue(cache.store("GOLD", "Artist", "Old", NOW - 2700000, clip(), NOW));
        assertTrue(cache.store("4CA", "Artist", "Other station", NOW - 2800000, clip(), NOW));
        assertFalse(cache.store("GOLD", "Artist", "Old", NOW - 100000, clip(), NOW));
        assertEquals("Old", cache.take("GOLD", NOW).title);
        cache = new FillerCache(dir);
        assertEquals("Recent", cache.take("GOLD", NOW + 1).title);
        assertNull(cache.take("GOLD", NOW + 2));
        assertEquals("Other station", cache.take("4CA", NOW + 2).title);
    }

    @Test public void preloadingDoesNotConsumeSongUntilItStarts() throws Exception {
        FillerCache cache = new FillerCache(temporary.newFolder());
        assertTrue(cache.store("GOLD", "Artist", "Prepared", NOW - 2700000, clip(), NOW));
        FillerCache.Song prepared = cache.select("GOLD", NOW);
        assertNotNull(prepared);
        assertEquals("Prepared", cache.select("GOLD", NOW + 1).title);
        assertTrue(cache.markUsed(prepared, NOW + 1));
        assertFalse(cache.markUsed(prepared, NOW + 2));
        assertNull(cache.select("GOLD", NOW + 2));
    }

    @Test public void expiresFilesAndRejectsFutureOrExpiredRecordings() throws Exception {
        File dir = temporary.newFolder();
        FillerCache cache = new FillerCache(dir);
        assertFalse(cache.store("4CA", "Artist", "Expired", NOW - FillerCache.MAX_AGE, clip(), NOW));
        assertFalse(cache.store("4CA", "Artist", "Future", NOW + 1, clip(), NOW));
        assertTrue(cache.store("4CA", "Artist", "Valid", NOW - FillerCache.MAX_AGE + 1, clip(), NOW));
        assertNull(cache.take("4CA", NOW + 1));
        assertEquals(0, dir.listFiles().length);
    }
}
