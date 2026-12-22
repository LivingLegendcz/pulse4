package app.pulse4.android.security

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import app.pulse4.domain.runCatchingCancellable
import kotlin.math.abs

/**
 * Značka startu zařízení pro evidenci obnovy ([RecoveryLedger]). Selhání Android Keystore, které přetrvá jen do
 * restartu telefonu (zaseknutá služba keystore, výpadek bezpečného hardwaru), se v každém startu procesu tváří
 * stejně jako trvalé poškození. Proto se před mazáním vyžaduje, aby se selhání zopakovalo i po restartu telefonu.
 *
 * Značka je počet startů zařízení (`Settings.Global.BOOT_COUNT`, `c:<počet>`); kdyby ho systém nevydal, odhad času
 * startu (`t:<ms>`), který se mezi dvěma starty liší nejméně o dobu běhu toho prvního.
 */
internal object DeviceBoot {
    private const val COUNT_PREFIX = "c:"
    private const val TIME_PREFIX = "t:"

    /** Odhad času startu se v rámci jednoho startu mění jen o seřízení hodin; restart ho posune o víc. */
    private const val SAME_BOOT_TOLERANCE_MS = 30_000L

    enum class Relation { SAME, DIFFERENT, UNKNOWN }

    fun id(context: Context): String = id(
        bootCount = { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) },
        bootWallClockMs = { System.currentTimeMillis() - SystemClock.elapsedRealtime() },
    )

    internal fun id(bootCount: () -> Int, bootWallClockMs: () -> Long): String =
        runCatchingCancellable { bootCount() }.getOrNull()?.takeIf { it > 0 }?.let { COUNT_PREFIX + it } ?: (TIME_PREFIX + bootWallClockMs())

    /**
     * Jestli [previous] a [current] označují stejný start zařízení. Značky různého druhu nebo nečitelné porovnat
     * nejde ([Relation.UNKNOWN]); evidence pak restart nepřičte a jen si zapamatuje novou značku.
     */
    fun relation(previous: String, current: String): Relation {
        val counts = count(previous) to count(current)
        val times = time(previous) to time(current)
        val (previousCount, currentCount) = counts
        val (previousTime, currentTime) = times
        return when {
            previousCount != null && currentCount != null -> if (previousCount == currentCount) Relation.SAME else Relation.DIFFERENT
            previousTime != null && currentTime != null ->
                if (abs(previousTime - currentTime) <= SAME_BOOT_TOLERANCE_MS) Relation.SAME else Relation.DIFFERENT
            else -> Relation.UNKNOWN
        }
    }

    private fun count(mark: String): Long? = mark.takeIf { it.startsWith(COUNT_PREFIX) }?.removePrefix(COUNT_PREFIX)?.toLongOrNull()

    private fun time(mark: String): Long? = mark.takeIf { it.startsWith(TIME_PREFIX) }?.removePrefix(TIME_PREFIX)?.toLongOrNull()
}
