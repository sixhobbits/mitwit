package app.scanwatch

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSyncTest {
    private val now = 1_800_000_000L

    @Test
    fun dueWhenNeverSyncedOrOverAnHourOld() {
        assertTrue(autoSyncDue(now, lastSync = 0, lastTry = 0))
        assertTrue(autoSyncDue(now, lastSync = now - 3600, lastTry = now - 3600))
        assertFalse(autoSyncDue(now, lastSync = now - 3599, lastTry = 0))
    }

    @Test
    fun waitsTenMinutesAfterAFailedTry() {
        assertFalse(autoSyncDue(now, lastSync = 0, lastTry = now - 599))
        assertTrue(autoSyncDue(now, lastSync = 0, lastTry = now - 600))
    }

    @Test
    fun aClockSetBackDoesNotBlockSyncing() {
        assertTrue(autoSyncDue(now, lastSync = now + 86400, lastTry = now + 86400))
    }
}
