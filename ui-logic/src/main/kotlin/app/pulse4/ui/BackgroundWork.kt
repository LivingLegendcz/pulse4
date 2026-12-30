package app.pulse4.ui

/**
 * Pure rules for background work (Play foreground-service policy, review I-04 / G-08 / G-09 / G-V03).
 *
 * Imports and periodic sharing run in WorkManager and are best effort. The app keeps no standing connection to
 * contacts in the background; these rules pace the exchange while the app is open, say when a missing mailbox matters,
 * and when the user is told about Android's unused-app hibernation.
 */

/** What keeps running while the app is closed; one choice in Settings. Periodic work runs in both modes. */
enum class BackgroundMode {
    /** Periodic work only. */
    SAVING,

    /** Continuous reading of the watch without a notification, while the watch is connected. */
    QUIET;

    companion object {
        fun of(quietWatch: Boolean): BackgroundMode = if (quietWatch) QUIET else SAVING
    }
}

object BackgroundChangePolicy {
    /**
     * Is the user told once that the standing connection to contacts is gone? Yes for whoever turned on live delivery
     * ([liveDelivery]), and for whoever comes straight from the older always-on service and exchanged data with
     * contacts. [legacyValue] is the raw stored switch of that service, `null` = never touched (it was on by default);
     * [legacyHandled] = an earlier version has already explained that change.
     */
    fun noticeNeeded(liveDelivery: Boolean, legacyHandled: Boolean, legacyValue: String?, hasContacts: Boolean): Boolean =
        liveDelivery || (!legacyHandled && hasContacts && (legacyValue == null || legacyValue.toBoolean()))

    /**
     * Without an own mailbox messages arrive only while both phones are connected at the same moment, which short
     * background checks rarely meet. In manual mode nothing is exchanged by itself, so there is nothing to warn about.
     */
    fun mailboxMissing(hasContacts: Boolean, manualNetwork: Boolean, hasOwnMailbox: Boolean): Boolean =
        hasContacts && !manualNetwork && !hasOwnMailbox
}

/**
 * Pacing of the in-process exchange loop (plan new projections, pump the Reticulum transport). The loop only runs
 * while the UI is visible.
 *
 * All times are on the elapsed-realtime clock, which keeps counting while the phone sleeps. A coroutine timer does
 * not, so after a sleep the loop compares against this clock and catches up at once instead of waiting a full
 * interval (G-09).
 */
object ExchangeCadence {
    /** While the user looks at the app: frequent enough for a parent's approval to arrive while both wait. */
    const val UI_VISIBLE_TICK_MS: Long = 2L * 60_000L

    /** An opened app waits this long so the first tick does not compete with startup. */
    const val START_DELAY_MS: Long = 5_000L

    /** Never tick more often than this, whatever asks for it (rotation, repeated signals). */
    const val MIN_GAP_MS: Long = 30_000L

    /** An explicit request (new data to send) is served quickly, but never in a tight loop. */
    const val SIGNAL_GAP_MS: Long = 2_000L

    /** The loop counts as alive for the periodic workers while its last tick is younger than this. */
    const val HEARTBEAT_FRESH_MS: Long = 20L * 60_000L

    /** First tick after the loop starts: soon, but not right on top of the previous tick. */
    fun firstTickAt(nowElapsedMs: Long, lastTickElapsedMs: Long?): Long {
        val afterStart = nowElapsedMs + START_DELAY_MS
        return if (lastTickElapsedMs == null) afterStart else maxOf(afterStart, lastTickElapsedMs + MIN_GAP_MS)
    }

    fun nextTickAt(tickEndElapsedMs: Long): Long = tickEndElapsedMs + UI_VISIBLE_TICK_MS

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
