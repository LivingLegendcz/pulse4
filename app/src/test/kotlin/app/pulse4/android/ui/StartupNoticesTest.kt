package app.pulse4.android.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** One-time start-up notices about background work; they follow the permission prompts and never overlap. */
class StartupNoticesTest {

    @Test
    fun `nothing is shown when there is nothing to tell`() {
        assertNull(nextStartupNotice(connectionNoticePending = false, unusedAppPrompt = false))
    }

    @Test
    fun `the end of the standing connection is explained before anything else`() {
        assertEquals(StartupNotice.CONNECTION_RETIRED, nextStartupNotice(connectionNoticePending = true, unusedAppPrompt = true))
        assertEquals(StartupNotice.CONNECTION_RETIRED, nextStartupNotice(connectionNoticePending = true, unusedAppPrompt = false))
    }

    @Test
    fun `the hibernation prompt follows once that notice is answered`() {
        assertEquals(
            StartupNotice.UNUSED_APP_RESTRICTIONS,
            nextStartupNotice(connectionNoticePending = false, unusedAppPrompt = true),
        )
    }
}
