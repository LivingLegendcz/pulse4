package app.pulse4.android.di

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** H2-V03: přihlášení k jinému účtu Garmin nesmí potichu smíchat data dvou lidí. */
class GarminAccountGuardTest {
    private class Fake : GarminAccountGuard.Data {
        var cursorResets = 0
        var removals = 0
        override fun resetCursors() { cursorResets++ }
        override fun removeCloudData() { removals++ }
    }

    private val settings = HashMap<String, String>()
    private val data = Fake()
    private fun guard() = GarminAccountGuard(settings::get, settings::set, data)

    @Test
    fun first_login_and_repeated_login_to_the_same_account_change_nothing() {
        assertFalse(guard().onLogin("jana@example.com", 1_000))
        assertFalse(guard().onLogin(" Jana@Example.com ", 2_000))
        assertEquals(0, data.cursorResets)
        assertNull(guard().deleteFloorMs)
    }

    @Test
    fun login_to_another_account_resets_cursors_and_waits_for_the_users_decision() {
        guard().onLogin("jana@example.com", 1_000)
        assertTrue(guard().onLogin("petr@example.com", 5_000))
        assertTrue(guard().pending, "the question survives an app restart")
        assertEquals(1, data.cursorResets)
        assertEquals(0, data.removals, "nothing is removed before the user decides")
        assertEquals(5_000L, guard().deleteFloorMs)
    }

    @Test
    fun keeping_the_previous_data_only_closes_the_question() {
        guard().onLogin("jana@example.com", 1_000)
        guard().onLogin("petr@example.com", 5_000)
        guard().keepPrevious()
        assertFalse(guard().pending)
        assertEquals(0, data.removals)
        assertFalse(guard().onLogin("petr@example.com", 6_000))
    }

    @Test
    fun removing_the_previous_data_also_resets_cursors_again() {
        guard().onLogin("jana@example.com", 1_000)
        guard().onLogin("petr@example.com", 5_000)
        guard().removePrevious()
        assertFalse(guard().pending)
        assertEquals(1, data.removals)
        assertEquals(2, data.cursorResets)
    }

    @Test
    fun an_install_from_before_the_fix_learns_its_account_so_a_later_reconnect_is_noticed() {
        guard().rememberCurrent("jana@example.com")
        guard().rememberCurrent("someone-else@example.com")
        assertTrue(guard().onLogin("petr@example.com", 5_000))
    }

    @Test
    fun the_stored_fingerprint_is_not_the_email() {
        guard().onLogin("jana@example.com", 1_000)
        val stored = settings.getValue(GarminAccountGuard.K_FINGERPRINT)
        assertFalse(stored.contains("jana"))
        assertEquals(16, stored.length)
        assertNotEquals(stored, GarminAccountGuard.fingerprint("petr@example.com"))
    }

    @Test
    fun a_login_without_a_known_email_does_not_trigger_a_change() {
        guard().onLogin("jana@example.com", 1_000)
        assertFalse(guard().onLogin(null, 5_000))
        assertFalse(guard().onLogin("  ", 5_000))
        assertEquals(0, data.cursorResets)
    }
}
