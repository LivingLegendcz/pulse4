package app.pulse4.withings

import kotlinx.serialization.Serializable

/**
 * Co z Withings už import stáhl, v podobě krátkých značek (žádné naměřené hodnoty kromě počtu kroků).
 * Pravidelné ověření relace podle nich pozná, že na serveru přibylo něco nového, a import nemusí čekat na svůj interval.
 */
@Serializable
data class WithingsSeen(
    val marks: Set<String> = emptySet(),
    /** Účet má hodinky nebo spánkový senzor: jen tehdy se ověření ptá i na kroky, spánek a tréninky. */
    val hasWatch: Boolean = false,
)

object WithingsNews {
    /** O kolik před poslední import se ověření dívá: telefon a server nemusí mít přesně stejný čas. */
    const val CLOCK_MARGIN_MS = 5L * 60_000L

    /** Značky se drží jen za poslední dva dny, starší záznamy ověření nečte. */
    const val KEEP_MS = 2L * 86_400_000L

    /** Jak zpět se ověření ptá na data hodinek: včerejšek a dnešek. */
    const val WATCH_WINDOW_MS = 86_400_000L

    /** Skupiny změněné od [sinceSec]. Starší se vynechají i tehdy, kdyby server `lastupdate` nedodržel. */
    fun measureMarks(groups: List<MeasureGroup>, sinceSec: Long): Set<String> =
        groups.filter { it.modified >= sinceSec }.map { "m:${it.grpId}:${it.modified}:${it.deleted}" }.toSet()

    /** [fromYmd] je první den, který značky pokrývají (`YYYY-MM-DD`). Den bez kroků není novinka. */
    fun watchMarks(
        days: List<WithingsDailyActivity>,
        nights: List<WithingsSleepSummary>,
        workouts: List<WithingsWorkout>,
        fromYmd: String,
        fromSec: Long,
    ): Set<String> = buildSet {
        days.filter { it.date >= fromYmd && (it.steps ?: 0) > 0 }.forEach { add("d:${it.date}:${it.steps}") }
        nights.filter { it.endDateSec >= fromSec }.forEach { add("s:${it.id}:${it.endDateSec}") }
        workouts.filter { it.endDateSec >= fromSec }.forEach { add("w:${it.id}:${it.endDateSec}") }
    }
}
