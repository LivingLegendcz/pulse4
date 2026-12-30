package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackgroundWorkTest {

    @Test
    fun `settings offer battery saving and the quiet watch only`() {
        assertEquals(listOf(BackgroundMode.SAVING, BackgroundMode.QUIET), BackgroundMode.entries.toList())
        assertEquals(listOf(BackgroundMode.SAVING, BackgroundMode.QUIET), listOf(false, true).map(BackgroundMode::of))
    }

    @Test
    fun `the end of the standing connection is explained to those who used it`() {
        fun notice(live: Boolean = false, handled: Boolean = false, legacy: String? = "false", contacts: Boolean = true) =
            BackgroundChangePolicy.noticeNeeded(live, handled, legacy, contacts)
        assertTrue(notice(live = true, handled = true), "live delivery was on")
        assertTrue(notice(live = true, contacts = false), "it waited for the first contact")
        // The older always-on service: on by default, explained only once and only to those who shared with someone.
        assertTrue(notice(legacy = null))
        assertTrue(notice(legacy = "true"))
        assertFalse(notice(legacy = "true", handled = true))
        assertFalse(notice(legacy = null, contacts = false))
        assertFalse(notice(legacy = "false"))
        assertFalse(notice(legacy = ""))
    }

    @Test
    fun `a missing mailbox matters only when data is exchanged by itself`() {
        assertTrue(BackgroundChangePolicy.mailboxMissing(hasContacts = true, manualNetwork = false, hasOwnMailbox = false))
        assertFalse(BackgroundChangePolicy.mailboxMissing(hasContacts = true, manualNetwork = false, hasOwnMailbox = true))
        assertFalse(BackgroundChangePolicy.mailboxMissing(hasContacts = true, manualNetwork = true, hasOwnMailbox = false))
        assertFalse(BackgroundChangePolicy.mailboxMissing(hasContacts = false, manualNetwork = false, hasOwnMailbox = false))
    }

    @Test
    fun `first tick after start waits for startup and for the previous tick`() {
        val now = 1_000_000L
        assertEquals(now + ExchangeCadence.START_DELAY_MS, ExchangeCadence.firstTickAt(now, lastTickElapsedMs = null))
        // A tick long ago does not delay the start.
        assertEquals(now + ExchangeCadence.START_DELAY_MS, ExchangeCadence.firstTickAt(now, lastTickElapsedMs = now - 600_000L))
        // Rotation right after a tick: no second tick within the minimum gap.
        assertEquals(now - 1_000L + ExchangeCadence.MIN_GAP_MS, ExchangeCadence.firstTickAt(now, lastTickElapsedMs = now - 1_000L))
    }

    @Test
    fun `a signal pulls the next tick forward but never into a tight loop`() {
        val now = 1_000_000L
        val scheduled = now + ExchangeCadence.UI_VISIBLE_TICK_MS
        assertEquals(now, ExchangeCadence.tickAtAfterSignal(now, lastTickElapsedMs = null, scheduledAt = scheduled))
        assertEquals(now, ExchangeCadence.tickAtAfterSignal(now, lastTickElapsedMs = now - 60_000L, scheduledAt = scheduled))
        assertEquals(
            now - 500L + ExchangeCadence.SIGNAL_GAP_MS,
            ExchangeCadence.tickAtAfterSignal(now, lastTickElapsedMs = now - 500L, scheduledAt = scheduled),
        )
        // A tick that is already due sooner stays where it is.
        assertEquals(now - 10L, ExchangeCadence.tickAtAfterSignal(now, lastTickElapsedMs = now - 500L, scheduledAt = now - 10L))
    }

    @Test
    fun `next tick after a sleep is due at once because the schedule uses a clock that counts sleep`() {
        val tickEnd = 1_000_000L
        val next = ExchangeCadence.nextTickAt(tickEnd)
        assertEquals(tickEnd + ExchangeCadence.UI_VISIBLE_TICK_MS, next)
        // The phone slept for three hours: on wake-up the elapsed clock is far past the scheduled time.
        val afterSleep = tickEnd + 3L * 3_600_000L
        assertTrue(afterSleep >= next)
    }

    @Test
    fun `heartbeat is fresh only for a recent tick`() {
        val now = 1_700_000_000_000L
        assertFalse(ExchangeCadence.heartbeatFresh(0L, now))
        assertTrue(ExchangeCadence.heartbeatFresh(now - 60_000L, now))
        assertFalse(ExchangeCadence.heartbeatFresh(now - ExchangeCadence.HEARTBEAT_FRESH_MS - 1L, now))
        // A timestamp from the future (clock moved back) is not trusted.
        assertFalse(ExchangeCadence.heartbeatFresh(now + 60_000L, now))
    }

    @Test
    fun `opening the app catches up after startup and not on every app switch`() {
        val start = 500_000L
        // Cold start: wait until the first screen is up.
        assertEquals(ForegroundCatchUp.AFTER_PROCESS_START_MS, ForegroundCatchUp.delayMs(start, start, lastRequestElapsedMs = null))
        assertEquals(4_000L, ForegroundCatchUp.delayMs(start + 6_000L, start, lastRequestElapsedMs = null))
        // A long-lived process returning to the foreground: at once.
        val later = start + 3_600_000L
        assertEquals(0L, ForegroundCatchUp.delayMs(later, start, lastRequestElapsedMs = null))
        // Switching apps back and forth within a few minutes does not queue another job.
        assertEquals(null, ForegroundCatchUp.delayMs(later + 60_000L, start, lastRequestElapsedMs = later))
        assertEquals(0L, ForegroundCatchUp.delayMs(later + ForegroundCatchUp.DEBOUNCE_MS, start, lastRequestElapsedMs = later))
    }

    @Test
    fun `unused app restriction status is mapped from the androidx constants`() {
        assertEquals(UnusedAppRestrictions.UNAVAILABLE, UnusedAppPolicy.fromStatus(0))
        assertEquals(UnusedAppRestrictions.UNAVAILABLE, UnusedAppPolicy.fromStatus(1))
        assertEquals(UnusedAppRestrictions.DISABLED, UnusedAppPolicy.fromStatus(2))
        assertEquals(UnusedAppRestrictions.ENABLED, UnusedAppPolicy.fromStatus(3))
        assertEquals(UnusedAppRestrictions.ENABLED, UnusedAppPolicy.fromStatus(4))
        assertEquals(UnusedAppRestrictions.ENABLED, UnusedAppPolicy.fromStatus(5))
        assertEquals(UnusedAppRestrictions.UNAVAILABLE, UnusedAppPolicy.fromStatus(99))
    }

    @Test
    fun `hibernation prompt is shown once and only where unattended work matters`() {
        val enabled = UnusedAppRestrictions.ENABLED
        assertTrue(UnusedAppPolicy.shouldPrompt(enabled, backgroundWorkMatters = true, alreadyAsked = false))
        assertFalse(UnusedAppPolicy.shouldPrompt(enabled, backgroundWorkMatters = true, alreadyAsked = true))
        assertFalse(UnusedAppPolicy.shouldPrompt(enabled, backgroundWorkMatters = false, alreadyAsked = false))
        assertFalse(UnusedAppPolicy.shouldPrompt(UnusedAppRestrictions.DISABLED, backgroundWorkMatters = true, alreadyAsked = false))
        assertFalse(UnusedAppPolicy.shouldPrompt(UnusedAppRestrictions.UNAVAILABLE, backgroundWorkMatters = true, alreadyAsked = false))
    }
}
