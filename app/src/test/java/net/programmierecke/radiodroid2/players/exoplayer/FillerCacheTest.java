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
    private static final long HOUR = 3600000L;

    private FillerFrames.Clip clip() {
        return new FillerFrames.Clip("mp3", Collections.singletonList(
                new FillerFrames.Frame(0, new byte[]{1, 2, 3, 4})), 120000);
    }

    @Test public void oldestUnusedFirstThenLeastRecentlyUsedAcrossInstances() throws Exception {
        File dir = temporary.newFolder();
        FillerCache cache = new FillerCache(dir);
        assertTrue(cache.store("GOLD", "Artist", "Recent", NOW - 300000, clip(), NOW));
        assertTrue(cache.store("GOLD", "Artist", "Old", NOW - 24 * HOUR, clip(), NOW));
        assertTrue(cache.store("4CA", "Artist", "Other station", NOW - 25 * HOUR, clip(), NOW));
        assertTrue(cache.store("GOLD", "Artist", "Middle", NOW - 4 * HOUR, clip(), NOW));
        assertFalse(cache.store("GOLD", "Artist", "Old", NOW - 100000, clip(), NOW));
        assertEquals("Old", cache.take("GOLD", NOW).title);
        cache = new FillerCache(dir);
        assertEquals("Middle", cache.take("GOLD", NOW + 1).title);
        assertEquals("Recent", cache.take("GOLD", NOW + 2).title);
        assertEquals("Old", cache.take("GOLD", NOW + 3).title);
        assertEquals("Middle", cache.take("GOLD", NOW + 4).title);
        assertEquals("Other station", cache.take("4CA", NOW + 5).title);
        assertNull(cache.take("Missing station", NOW + 6));
    }

    @Test public void preloadingDoesNotConsumeEntryUntilItStarts() throws Exception {
        FillerCache cache = new FillerCache(temporary.newFolder());
        assertTrue(cache.store("GOLD", "Artist", "Prepared", NOW - 2700000, clip(), NOW));
        FillerCache.Song prepared = cache.select("GOLD", NOW);
        assertNotNull(prepared);
        assertEquals(0, cache.select("GOLD", NOW + 1).used);
        assertTrue(cache.markUsed(prepared, NOW + 1));
        assertEquals(NOW + 1, cache.select("GOLD", NOW + 2).used);
        assertTrue(cache.markUsed(prepared, NOW + 2));
        assertEquals(NOW + 2, cache.select("GOLD", NOW + 3).used);
    }

    @Test public void retainsEntriesRegardlessOfAgeAndRejectsFutureRecordings() throws Exception {
        File dir = temporary.newFolder();
        FillerCache cache = new FillerCache(dir);
        assertFalse(cache.store("4CA", "Artist", "Future", NOW + 1, clip(), NOW));
        assertFalse(cache.store("4CA", "Artist", "Invalid", 0, clip(), NOW));
        assertTrue(cache.store("4CA", "Artist", "Old", NOW - 24 * HOUR, clip(), NOW));
        cache = new FillerCache(dir);
        assertEquals("Old", cache.take("4CA", NOW + 72 * HOUR).title);
        assertEquals(2, dir.listFiles().length);
    }

    @Test public void evictsOldestRecordingsOnlyWhenOverCapacity() throws Exception {
        FillerCache cache = new FillerCache(temporary.newFolder(), 8);
        assertTrue(cache.store("GOLD", "Artist", "Old", NOW - 24 * HOUR, clip(), NOW));
        assertTrue(cache.store("GOLD", "Artist", "Middle", NOW - 4 * HOUR, clip(), NOW));
        assertEquals(2, cache.prune(NOW + 1).size());
        assertTrue(cache.store("GOLD", "Artist", "New", NOW, clip(), NOW));
        assertEquals(2, cache.prune(NOW + 1).size());
        assertEquals("Middle", cache.take("GOLD", NOW + 2).title);
        assertEquals("New", cache.take("GOLD", NOW + 3).title);
    }

    @Test public void reportsSelectionStatsAndSkipsRemovedEntries() throws Exception {
        FillerCache cache = new FillerCache(temporary.newFolder());
        assertTrue(cache.store("GOLD", "Artist", "One", NOW - HOUR, clip(), NOW));
        assertTrue(cache.store("4CA", "Artist", "Two", NOW - HOUR, clip(), NOW));
        FillerCache.Selection selection = cache.selectWithStats("GOLD", NOW);
        assertEquals(2, selection.total);
        assertEquals(1, selection.available);
        assertEquals(1, selection.unused);
        assertEquals(8, selection.bytes);
        cache.markUsed(selection.song, NOW);
        assertEquals(0, cache.selectWithStats("GOLD", NOW + 1).unused);
        cache.remove(selection.song);
        assertNull(cache.select("GOLD", NOW + 2));
        assertNotNull(cache.select("4CA", NOW + 2));
    }
}
