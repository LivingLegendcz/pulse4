package app.pulse4.android.di

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GarminUsbSyncTimeTest {
    @Test
    fun allFilesFailedDoesNotCountAsSync() {
        assertFalse(GarminUsbMtpService.countsAsSync(read = 0, failed = 3))
    }

    @Test
    fun importedOrNothingNewCountsAsSync() {
        assertTrue(GarminUsbMtpService.countsAsSync(read = 2, failed = 1))
        assertTrue(GarminUsbMtpService.countsAsSync(read = 0, failed = 0))
    }
}
