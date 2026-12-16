package app.pulse4.ui

/**
 * When the Google Play flexible-update dialog may be put over the app (review G-V05).
 *
 * The dialog is offered only on a fresh start of the screen, never when the activity is merely re-created
 * (rotation, dark-mode switch), and a version the user did not accept is not offered again for a few days.
 */
object InAppUpdatePolicy {
    /** A version that was offered and not accepted is left alone for this long. */
    const val DECLINED_SNOOZE_MS: Long = 7L * 24L * 3_600_000L

    /**
     * @param freshStart `true` only when the activity was created without saved state.
     * @param availableVersionCode the version Google Play offers now.
     * @param declinedVersionCode the version offered last time and not accepted, `null` when there is none.
     * @param declinedAtMs when that offer was made.
     */
    fun shouldOffer(
        freshStart: Boolean,
        availableVersionCode: Int,
        declinedVersionCode: Int?,
        declinedAtMs: Long?,
        nowMs: Long,
    ): Boolean {
        if (!freshStart) return false
        val sameVersion = declinedVersionCode != null && declinedVersionCode == availableVersionCode
        // A time in the future (the clock was moved back) is not trusted: better one extra offer than none for long.
        val snoozed = sameVersion && declinedAtMs != null && nowMs - declinedAtMs in 0L until DECLINED_SNOOZE_MS
        return !snoozed
    }
}
