package app.pulse4.ui

/**
 * Pure rules for background work (Play foreground-service policy, review I-04 / G-08 / G-09 / G-V03).
 *
 * Imports and periodic sharing run in WorkManager and are best effort. The only long-running service is the opt-in
 * "live delivery" mode; these rules decide when it may run, how the in-process exchange loop is paced, and when the
 * user is told about Android's unused-app hibernation.
 */

/** Why the opt-in live delivery service is, or is not, running. Drives the service and the Settings text. */
enum class LiveDeliveryState {
    /** The user has not turned live delivery on (the default). */
    OFF,

    /** Turned on, but the network mode is manual: nothing is exchanged automatically. */
    PAUSED_MANUAL_NETWORK,

    /** Turned on, but there is no contact yet, so there is nobody to exchange with. */
    WAITING_FOR_CONTACT,

    /** Turned on and useful: the foreground service may run. */
    RUNNING,
}

object LiveDeliveryPolicy {
    /**
     * The service runs only as an explicit opt-in and only while there is something to exchange: it is never a
     * general scheduler. Cloud imports are not part of it at all.
     */
    fun state(enabled: Boolean, manualNetwork: Boolean, hasContacts: Boolean): LiveDeliveryState = when {
        !enabled -> LiveDeliveryState.OFF
        manualNetwork -> LiveDeliveryState.PAUSED_MANUAL_NETWORK
        !hasContacts -> LiveDeliveryState.WAITING_FOR_CONTACT
        else -> LiveDeliveryState.RUNNING
    }

    fun shouldRun(enabled: Boolean, manualNetwork: Boolean, hasContacts: Boolean): Boolean =
        state(enabled, manualNetwork, hasContacts) == LiveDeliveryState.RUNNING

    /**
     * Upgrade from the always-on background service (setting `backgroundServiceEnabled`, default on, started at
     * boot for everyone). Nobody is carried over into live delivery: the old switch was not an informed opt-in to a
     * visible foreground service. People who actually exchanged data with contacts are told once what changed and
     * can turn live delivery on from that notice. [legacyValue] is the raw stored value, `null` = never touched.
     */
    fun legacyNoticeNeeded(legacyValue: String?, hasContacts: Boolean): Boolean {
        // Same reading as the old setting: missing = default on, otherwise only "true" meant on.
        val wasOn = legacyValue == null || legacyValue.toBoolean()
        return wasOn && hasContacts
    }
}

/** What keeps running while the app is closed; one choice in Settings. Periodic work runs in every mode. */
enum class BackgroundMode {
    /** Periodic work only. */
    SAVING,

    /** Continuous reading of the watch without a notification, while the watch is connected. */
    QUIET,

    /** The live delivery service. A quiet watch keeps being read next to it. */
    LIVE;

    companion object {
        fun of(liveEnabled: Boolean, quietWatch: Boolean): BackgroundMode = when {
            liveEnabled -> LIVE
            quietWatch -> QUIET
            else -> SAVING
        }
    }
}

object LiveDeliveryRevivalPolicy {
    // Android files these under "user requested" too, but nobody asked for the service to end: a memory or battery
    // clean-up, and closing the app in recents, which live delivery is meant to survive.
    private val NOT_A_STOP = listOf("KILL BACKGROUND", "REMOVE TASK")

    /**
     * Did the user stop the app in the system (the active apps list, force stop) since the service last started at
     * [hostedSinceMs]? A stop without a known description counts: when unsure, the service stays off.
     */
    fun stoppedByUser(exits: List<ProcessExit>, hostedSinceMs: Long): Boolean = exits.any { e ->
        e.atMs >= hostedSinceMs && e.reason == ProcessExit.USER_REQUESTED &&
            NOT_A_STOP.none { e.description.orEmpty().contains(it, ignoreCase = true) }
    }
}

/**
 * Pacing of the in-process exchange loop (plan new projections, pump the Reticulum transport). The loop only runs
 * while something keeps the process in the foreground: the visible UI, or the live delivery service.
 *
 * All times are on the elapsed-realtime clock, which keeps counting while the phone sleeps. A coroutine timer does
 * not, so after a sleep the loop compares against this clock and catches up at once instead of waiting a full
 * interval (G-09).
 */
object ExchangeCadence {
    /** While the user looks at the app: frequent enough for a parent's approval to arrive while both wait. */
    const val UI_VISIBLE_TICK_MS: Long = 2L * 60_000L

    /** Live delivery with the app closed. Incoming data is pushed over the open link; this only paces retries. */
    const val LIVE_TICK_MS: Long = 10L * 60_000L

    /**
     * Live delivery while the phone sleeps (Doze): one inexact allow-while-idle alarm per period wakes the loop.
     * Android may stretch it; this is the one cadence the app keeps in Doze, because the user asked for it.
     */
    const val LIVE_DOZE_ALARM_MS: Long = 15L * 60_000L

    /** A new host (app opened, service started) waits this long so the first tick does not compete with startup. */
    const val START_DELAY_MS: Long = 5_000L

    /** Never tick more often than this, whatever asks for it (rotation, repeated signals). */
    const val MIN_GAP_MS: Long = 30_000L

    /** An explicit request (new data to send) is served quickly, but never in a tight loop. */
    const val SIGNAL_GAP_MS: Long = 2_000L

    /** The loop counts as alive for the periodic workers while its last tick is younger than this. */
    const val HEARTBEAT_FRESH_MS: Long = 20L * 60_000L

    fun idleDelayMs(uiVisible: Boolean): Long = if (uiVisible) UI_VISIBLE_TICK_MS else LIVE_TICK_MS

    /** First tick after the loop starts or a host joins: soon, but not right on top of the previous tick. */
    fun firstTickAt(nowElapsedMs: Long, lastTickElapsedMs: Long?): Long {
        val afterStart = nowElapsedMs + START_DELAY_MS
        return if (lastTickElapsedMs == null) afterStart else maxOf(afterStart, lastTickElapsedMs + MIN_GAP_MS)
    }

    fun nextTickAt(tickEndElapsedMs: Long, uiVisible: Boolean): Long = tickEndElapsedMs + idleDelayMs(uiVisible)

    /** An explicit signal pulls the next tick forward; it never pushes an earlier tick back. */
    fun tickAtAfterSignal(nowElapsedMs: Long, lastTickElapsedMs: Long?, scheduledAt: Long): Long {
        val earliest = if (lastTickElapsedMs == null) nowElapsedMs else maxOf(nowElapsedMs, lastTickElapsedMs + SIGNAL_GAP_MS)
        return minOf(scheduledAt, earliest)
    }

    fun heartbeatFresh(lastTickWallMs: Long, nowWallMs: Long): Boolean =
        lastTickWallMs > 0L && nowWallMs - lastTickWallMs in 0L..HEARTBEAT_FRESH_MS
}

/**
 * Opening the app catches up on imports that Android postponed while the phone slept (G-09). The request goes to
 * WorkManager as a one-off; this only decides when to ask.
 */
object ForegroundCatchUp {
    /** Not while the UI is still starting: the first screen must not compete with a sync for network and locks. */
    const val AFTER_PROCESS_START_MS: Long = 10_000L

    /** Switching between apps must not queue a job each time. The importers apply their own intervals on top. */
    const val DEBOUNCE_MS: Long = 5L * 60_000L

    /**
     * Delay before the catch-up is requested, or `null` when the previous request is too recent. All times are on
     * the elapsed-realtime clock.
     */
    fun delayMs(nowElapsedMs: Long, processStartElapsedMs: Long, lastRequestElapsedMs: Long?): Long? {
        if (lastRequestElapsedMs != null && nowElapsedMs - lastRequestElapsedMs in 0L until DEBOUNCE_MS) return null
        return (processStartElapsedMs + AFTER_PROCESS_START_MS - nowElapsedMs).coerceAtLeast(0L)
    }
}

/** Result of `PackageManagerCompat.getUnusedAppRestrictionsStatus`, reduced to what the app needs. */
enum class UnusedAppRestrictions {
    /** Android may hibernate the app after months without use: jobs stop and permissions are reset. */
    ENABLED,

    /** The user has exempted the app ("Pause app activity if unused" is off). */
    DISABLED,

    /** Old Android without the feature, or the status could not be read. Nothing to ask. */
    UNAVAILABLE,
}

object UnusedAppPolicy {
    // androidx.core.content.UnusedAppRestrictionsConstants: ERROR 0, FEATURE_NOT_AVAILABLE 1, DISABLED 2,
    // API_30_BACKPORT 3, API_30 4, API_31 5.
    private const val STATUS_DISABLED = 2
    private val STATUS_ENABLED = 3..5

    fun fromStatus(status: Int): UnusedAppRestrictions = when (status) {
        in STATUS_ENABLED -> UnusedAppRestrictions.ENABLED
        STATUS_DISABLED -> UnusedAppRestrictions.DISABLED
        else -> UnusedAppRestrictions.UNAVAILABLE
    }

    /**
     * Hibernation only hurts a phone that is meant to work unattended: one with a connected data source, a paired
     * watch or contacts to share with. Such a phone is asked once at start-up; Settings shows the state always.
     */
    fun shouldPrompt(restrictions: UnusedAppRestrictions, backgroundWorkMatters: Boolean, alreadyAsked: Boolean): Boolean =
        restrictions == UnusedAppRestrictions.ENABLED && backgroundWorkMatters && !alreadyAsked
}
