package app.pulse4.ui

import app.pulse4.domain.DailySources
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.tr

/**
 * Popisek „kdy“ u poslední hodnoty metriky (H1-V09).
 *
 * Denní souhrny (kroky, stres, Body Battery jako denní maximum, klidový tep) nemají okamžik měření: zdroj je ukládá
 * se začátkem dne (u kroků a stresu Garmin dokonce s půlnocí UTC), takže „Měřeno 20. 3. 01:00“ by tvrdilo čas, který
 * neexistuje, a celý den by se neměnil, i když součet roste. U nich se ukáže jen den. Ostatní měření ukazují čas
 * v pásmu, kde proběhla.
 */
object MeasuredAt {
    /** Metriky ukládané jako jedna hodnota za den. */
    val DAILY_TOTALS: Set<MetricType> = setOf(
        MetricType.STEPS,
        MetricType.STRESS,
        MetricType.BODY_BATTERY,
        MetricType.RESTING_HEART_RATE,
    ) + WatchWindows.RUNNING_TOTALS

    fun isDailyTotal(type: MetricType?): Boolean = type != null && type in DAILY_TOTALS

    /**
     * „Za den 20. 3.“ pro denní souhrn, jinak „Měřeno 20. 3. 07:07“ v pásmu měření [zoneId].
     * Denní souhrn bez uloženého dne použije datum z času v pásmu položky.
     */
    fun label(type: MetricType?, measuredAtUtcMs: Long, localDate: String?, zoneId: String?, fmt: Fmt): String =
        if (isDailyTotal(type)) {
            tr("Za den ${localDate?.let(fmt::date) ?: fmt.dateOf(measuredAtUtcMs, zoneId)}", "For ${localDate?.let(fmt::date) ?: fmt.dateOf(measuredAtUtcMs, zoneId)}")
        } else {
            tr("Měřeno ${fmt.time(measuredAtUtcMs, zoneId)}", "Measured ${fmt.time(measuredAtUtcMs, zoneId)}")
        }

    /** Popisek jednoho řádku. Okno z hodinek není denní souhrn, i když je téhož typu: má čas měření. */
    fun label(row: MetricObservation, fmt: Fmt): String =
        label(row.type.takeUnless { WatchWindows.isWindow(row) }, row.startUtcMs, row.localDate, row.zoneId, fmt)

    /**
     * Popisek denní hodnoty složené z řádků jednoho dne [day] (karta Dnes). Body Battery je nejvyšší hodnota dne.
     * Průměr stresu z oken hodinek, která nezačínají s dnem, řekne, odkdy platí.
     */
    fun dayLabel(type: MetricType, day: List<MetricObservation>, fmt: Fmt): String? {
        val first = DailySources.withoutRepeatedWatch(day).minByOrNull { it.startUtcMs } ?: return null
        return when {
            type == MetricType.BODY_BATTERY -> tr(
                "Nejvyšší za den ${first.localDate?.let(fmt::date) ?: fmt.dateOf(first.startUtcMs, first.zoneId)}",
                "Highest of the day ${first.localDate?.let(fmt::date) ?: fmt.dateOf(first.startUtcMs, first.zoneId)}",
            )
            type == MetricType.STRESS && WatchWindows.isWindow(first) && WatchWindows.startHour(first) > 0 ->
                tr("Průměr dnes od ${fmt.hourMinute(first.startUtcMs, first.zoneId)}", "Average today since ${fmt.hourMinute(first.startUtcMs, first.zoneId)}")
            else -> label(type, first.startUtcMs, first.localDate, first.zoneId, fmt)
        }
    }
}
