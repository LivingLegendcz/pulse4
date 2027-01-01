package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InAppUpdatePolicyTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    private fun snoozed(available: Int = 21, declined: Int? = 21, declinedAt: Long? = now - hour) =
        InAppUpdatePolicy.isSnoozed(available, declined, declinedAt, now)

    @Test
    fun `a version put off comes back the next day`() {
        assertTrue(snoozed())
        assertTrue(snoozed(declinedAt = now - 23 * hour))
        assertFalse(snoozed(declinedAt = now - 24 * hour))
    }

    @Test
    fun `a version nobody put off and a newer one are shown right away`() {
        assertFalse(snoozed(declined = null, declinedAt = null))
        assertFalse(snoozed(available = 22))
    }

    @Test
    fun `a missing or future time does not hide the bar`() {
        assertFalse(snoozed(declinedAt = null))
        assertFalse(snoozed(declinedAt = now + hour))
    }

    @Test
    fun `the version code reads as the version name`() {
        assertEquals("0.2.27", InAppUpdatePolicy.versionName(2027))
        assertEquals("1.10.3", InAppUpdatePolicy.versionName(1_010_003))
    }
}
