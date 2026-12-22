package app.pulse4.ui

import app.pulse4.domain.MetricType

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
    )

    fun isDailyTotal(type: MetricType?): Boolean = type != null && type in DAILY_TOTALS

    /**
     * „Za den 20. 3.“ pro denní souhrn, jinak „Měřeno 20. 3. 07:07“ v pásmu měření [zoneId].
     * Denní souhrn bez uloženého dne použije datum z času v pásmu položky.
     */
    fun label(type: MetricType?, measuredAtUtcMs: Long, localDate: String?, zoneId: String?, fmt: Fmt): String =
        if (isDailyTotal(type)) {
            "Za den ${localDate?.let(fmt::date) ?: fmt.dateOf(measuredAtUtcMs, zoneId)}"
        } else {
            "Měřeno ${fmt.time(measuredAtUtcMs, zoneId)}"
        }
}
