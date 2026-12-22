package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InAppUpdatePolicyTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 3_600_000L

    private fun offer(fresh: Boolean = true, available: Int = 21, declined: Int? = null, declinedAt: Long? = null) =
        InAppUpdatePolicy.shouldOffer(fresh, available, declined, declinedAt, now)

    @Test
    fun `an update is offered on a fresh start`() {
        assertTrue(offer())
    }

    @Test
    fun `rotation or another re-creation of the screen never brings the dialog back`() {
        assertFalse(offer(fresh = false))
        assertFalse(offer(fresh = false, declined = 20, declinedAt = now - 30 * day))
    }

    @Test
    fun `a version the user did not accept is not offered again for a week`() {
        assertFalse(offer(declined = 21, declinedAt = now - 1_000L))
        assertFalse(offer(declined = 21, declinedAt = now - 6 * day))
        assertTrue(offer(declined = 21, declinedAt = now - InAppUpdatePolicy.DECLINED_SNOOZE_MS))
    }

    @Test
    fun `a newer version is offered even right after the previous one was declined`() {
        assertTrue(offer(available = 22, declined = 21, declinedAt = now - 1_000L))
    }

    @Test
    fun `a decline time from the future is not trusted`() {
        assertTrue(offer(declined = 21, declinedAt = now + day))
    }

    @Test
    fun `a stored version without a time does not block the offer`() {
        assertTrue(offer(declined = 21, declinedAt = null))
    }
}
