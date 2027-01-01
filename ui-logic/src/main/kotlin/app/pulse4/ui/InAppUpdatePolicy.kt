package app.pulse4.ui

/** When the bar about a new version in Google Play is shown, and how the version is named in it. */
object InAppUpdatePolicy {
    /** The bar for a version the user put off comes back after this long. */
    const val DECLINED_SNOOZE_MS: Long = 24L * 3_600_000L

    /**
     * @param availableVersionCode the version Google Play offers now.
     * @param declinedVersionCode the version the user put off last time, `null` when there is none.
     * @param declinedAtMs when they did so.
     */
    fun isSnoozed(availableVersionCode: Int, declinedVersionCode: Int?, declinedAtMs: Long?, nowMs: Long): Boolean =
        // A time in the future (the clock was moved back) is not trusted: better one extra bar than none for long.
        declinedVersionCode == availableVersionCode && declinedAtMs != null && nowMs - declinedAtMs in 0L until DECLINED_SNOOZE_MS

    /** "0.2.27" for 2027: Google Play gives only the code, which the app builds as major * 1 000 000 + minor * 1 000 + patch. */
    fun versionName(versionCode: Int): String = "${versionCode / MAJOR}.${versionCode / MINOR % MINOR}.${versionCode % MINOR}"

    private const val MAJOR = 1_000_000
    private const val MINOR = 1_000
}
