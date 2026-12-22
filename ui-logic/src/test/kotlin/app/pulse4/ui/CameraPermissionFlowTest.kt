package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Čtečka QR kódů po odmítnutí kamery: buď se smí zeptat znovu, nebo musí poslat do nastavení systému. Android to
 * neřekne přímo; rozhoduje se podle doporučení vysvětlení před dotazem a po něm.
 */
class CameraPermissionFlowTest {
    private val slow = 5_000L
    private val instant = 40L

    private fun refusal(before: Boolean, after: Boolean, ms: Long = slow, repeated: Boolean = false) =
        CameraPermissionFlow.afterRefusal(before, after, ms, repeated)

    @Test
    fun `the first refusal can be asked again`() {
        assertEquals(CameraDenial.DENIED, refusal(before = false, after = true))
        assertEquals(CameraDenial.DENIED, refusal(before = true, after = true), "refused again without 'do not ask again' (Android 10 and older)")
    }

    @Test
    fun `the refusal after which the system stops asking sends the user to the settings`() {
        assertEquals(CameraDenial.BLOCKED, refusal(before = true, after = false))
    }

    @Test
    fun `a dialog closed without a choice is not a permanent refusal`() {
        // Android 11+: tapping outside the dialog leaves the permission askable and recommends no rationale.
        assertEquals(CameraDenial.DENIED, refusal(before = false, after = false, ms = slow))
        assertTrue(CameraPermissionFlow.unclear(rationaleBefore = false, rationaleAfter = false))
    }

    @Test
    fun `a permission turned off for good is recognised by the instant answer or by the second unclear refusal`() {
        assertEquals(CameraDenial.BLOCKED, refusal(before = false, after = false, ms = instant))
        // A slow phone answers late: the second identical outcome settles it.
        assertEquals(CameraDenial.BLOCKED, refusal(before = false, after = false, ms = slow, repeated = true))
        assertFalse(CameraPermissionFlow.unclear(rationaleBefore = true, rationaleAfter = false))
        assertFalse(CameraPermissionFlow.unclear(rationaleBefore = false, rationaleAfter = true))
    }
}
