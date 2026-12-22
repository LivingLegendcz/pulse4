package app.pulse4.android.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** One-time start-up notices about background work; they follow the permission prompts and never overlap. */
class StartupNoticesTest {

    @Test
    fun `nothing is shown when there is nothing to tell`() {
        assertNull(nextStartupNotice(legacyNoticePending = false, unusedAppPrompt = false))
    }

    @Test
    fun `the change after the always-on service is explained before anything else`() {
        assertEquals(StartupNotice.LEGACY_BACKGROUND, nextStartupNotice(legacyNoticePending = true, unusedAppPrompt = true))
        assertEquals(StartupNotice.LEGACY_BACKGROUND, nextStartupNotice(legacyNoticePending = true, unusedAppPrompt = false))
    }

    @Test
    fun `the hibernation prompt follows once the legacy notice is answered`() {
        assertEquals(
            StartupNotice.UNUSED_APP_RESTRICTIONS,
            nextStartupNotice(legacyNoticePending = false, unusedAppPrompt = true),
        )
    }
}
