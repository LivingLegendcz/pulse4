package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackgroundWorkTest {

    @Test
    fun `live delivery is off unless the user turned it on`() {
        assertEquals(LiveDeliveryState.OFF, LiveDeliveryPolicy.state(enabled = false, manualNetwork = false, hasContacts = true))
        assertFalse(LiveDeliveryPolicy.shouldRun(enabled = false, manualNetwork = false, hasContacts = true))
    }

    @Test
    fun `live delivery does not run when there is nobody to exchange with`() {
        assertEquals(
            LiveDeliveryState.WAITING_FOR_CONTACT,
            LiveDeliveryPolicy.state(enabled = true, manualNetwork = false, hasContacts = false),
        )
        assertFalse(LiveDeliveryPolicy.shouldRun(enabled = true, manualNetwork = false, hasContacts = false))
    }

    @Test
    fun `settings show live delivery first, then the quiet watch, otherwise saving`() {
        val shown = listOf(false to false, false to true, true to false, true to true).map { (live, quiet) -> BackgroundMode.of(live, quiet) }
        assertEquals(listOf(BackgroundMode.SAVING, BackgroundMode.QUIET, BackgroundMode.LIVE, BackgroundMode.LIVE), shown)
    }

    @Test
    fun `live delivery stays off only after the user stopped the app themselves`() {
        fun stopped(reason: String, description: String?, atMs: Long = 200) =
            LiveDeliveryRevivalPolicy.stoppedByUser(listOf(ProcessExit("LOW_MEMORY", 300, null), ProcessExit(reason, atMs, description)), hostedSinceMs = 100)
        assertTrue(stopped(ProcessExit.USER_REQUESTED, "[STOP APP] fully stop app.pulse4/0 by user request"))
        assertTrue(stopped(ProcessExit.USER_REQUESTED, null), "unknown: the user's will comes first")
        assertFalse(stopped(ProcessExit.USER_REQUESTED, "[STOP APP] fully stop", atMs = 99), "before the service last started")
        assertFalse(stopped(ProcessExit.USER_REQUESTED, "[KILL BACKGROUND] kill background"))
        assertFalse(stopped(ProcessExit.USER_REQUESTED, "[REMOVE TASK] remove task"))
        assertFalse(stopped("OTHER_16", "stop app.pulse4 due to killDueToPackageUpdate"))
    }

    @Test
    fun `live delivery pauses in manual network mode`() {
        assertEquals(
            LiveDeliveryState.PAUSED_MANUAL_NETWORK,
            LiveDeliveryPolicy.state(enabled = true, manualNetwork = true, hasContacts = true),
        )
        assertFalse(LiveDeliveryPolicy.shouldRun(enabled = true, manualNetwork = true, hasContacts = true))
    }

    @Test
    fun `live delivery runs for an opted-in user with a contact`() {
        assertEquals(LiveDeliveryState.RUNNING, LiveDeliveryPolicy.state(enabled = true, manualNetwork = false, hasContacts = true))
        assertTrue(LiveDeliveryPolicy.shouldRun(enabled = true, manualNetwork = false, hasContacts = true))
    }

    @Test
    fun `upgrade from the always-on service tells only users who exchanged data with contacts`() {
        // Never touched (the old default was on) and explicitly on: the service was running for this user.
        assertTrue(LiveDeliveryPolicy.legacyNoticeNeeded(legacyValue = null, hasContacts = true))
        assertTrue(LiveDeliveryPolicy.legacyNoticeNeeded(legacyValue = "true", hasContacts = true))
        // Without a contact the service only did what WorkManager does now: nothing to explain.
        assertFalse(LiveDeliveryPolicy.legacyNoticeNeeded(legacyValue = null, hasContacts = false))
        assertFalse(LiveDeliveryPolicy.legacyNoticeNeeded(legacyValue = "true", hasContacts = false))
        // The user had already turned it off.
        assertFalse(LiveDeliveryPolicy.legacyNoticeNeeded(legacyValue = "false", hasContacts = true))
        assertFalse(LiveDeliveryPolicy.legacyNoticeNeeded(legacyValue = "", hasContacts = true))
    }

    @Test
    fun `visible app ticks more often than the closed app in live mode`() {
        assertEquals(ExchangeCadence.UI_VISIBLE_TICK_MS, ExchangeCadence.idleDelayMs(uiVisible = true))
        assertEquals(ExchangeCadence.LIVE_TICK_MS, ExchangeCadence.idleDelayMs(uiVisible = false))
        assertTrue(ExchangeCadence.UI_VISIBLE_TICK_MS < ExchangeCadence.LIVE_TICK_MS)
        // The Doze alarm must not be more frequent than Android allows for allow-while-idle alarms (about 9 minutes).
        assertTrue(ExchangeCadence.LIVE_DOZE_ALARM_MS >= 9L * 60_000L)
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
        val scheduled = now + ExchangeCadence.LIVE_TICK_MS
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
        val next = ExchangeCadence.nextTickAt(tickEnd, uiVisible = false)
        assertEquals(tickEnd + ExchangeCadence.LIVE_TICK_MS, next)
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
