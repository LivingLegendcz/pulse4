package app.pulse4.ui

import app.pulse4.analytics.Baseline
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.PersonalBand
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import java.time.LocalDate
import kotlin.math.roundToLong

/** Včerejší kroky výrazně nad obvyklým dnem; na kartě jen jako souvislost, ne jako příčina. */
data class BusyYesterday(val steps: Double, val usual: Double)

data class DaySummary(val night: NightDeviation.Result<MetricType>, val busyYesterday: BusyYesterday?)

/**
 * Podklad karty „Váš den“ z uložených měření za pevné okno, nezávislé na délce grafů. Hodnotí jen to, co je ráno
 * hotové. Dnešní kroky a stres během dne teprve rostou, proto do srovnání nevstupují.
 */
object DaySummaries {
    private class Spec(val type: MetricType, val minSpread: Double, val logScale: Boolean = false)

    private val specs = listOf(
        Spec(MetricType.SLEEP_DURATION, minSpread = 20 * 60.0),
        Spec(MetricType.HRV, minSpread = 0.05, logScale = true),
        Spec(MetricType.RESTING_HEART_RATE, minSpread = 1.5),
        Spec(MetricType.BODY_BATTERY, minSpread = 5.0),
        Spec(MetricType.RESPIRATION, minSpread = 0.5),
    )

    /** Typy měření, které je potřeba načíst za dny [firstDay]..dnes. */
    val TYPES: List<MetricType> = specs.map { it.type } + MetricType.STEPS

    /** O den víc než okno: včerejší kroky mají vlastní plné okno před sebou. */
    fun firstDay(today: LocalDate): LocalDate = today.minusDays(NightDeviation.WINDOW_DAYS + 1L)

    fun of(rows: List<MetricObservation>, today: LocalDate): DaySummary {
        val byType = rows.filter { !it.deleted }.groupBy { it.type }
        val inputs = specs.map { s ->
            val daily = daily(s.type, byType[s.type].orEmpty())
            NightDeviation.Input(
                key = s.type,
                today = daily[today],
                history = before(daily, today),
                higherIsBetter = MetricStatuses.direction(s.type) == MetricDirection.HIGHER_BETTER,
                minSpread = s.minSpread,
                logScale = s.logScale,
            )
        }
        return DaySummary(NightDeviation.evaluate(inputs), busyYesterday(daily(MetricType.STEPS, byType[MetricType.STEPS].orEmpty()), today))
    }

    private fun busyYesterday(steps: Map<LocalDate, Double>, today: LocalDate): BusyYesterday? {
        val yesterday = today.minusDays(1)
        val band = before(steps, yesterday).takeIf { it.size >= NightDeviation.MIN_HISTORY }?.let { PersonalBand.of(it) }
        return steps[yesterday]?.let { value -> band?.takeIf { value > it.high }?.let { BusyYesterday(value, it.median) } }
    }

    private fun daily(type: MetricType, rows: List<MetricObservation>): Map<LocalDate, Double> =
        rows.filter { it.localDate != null }.groupBy { it.localDate!! }
            .mapNotNull { (day, samples) -> Aggregation.value(type, samples)?.let { LocalDate.parse(day) to it } }.toMap()

    private fun before(daily: Map<LocalDate, Double>, day: LocalDate): List<Double> =
        (1..NightDeviation.WINDOW_DAYS).mapNotNull { daily[day.minusDays(it.toLong())] }
}

/** Obvyklá hodnota metriky (medián) pro karty na Dnes: pevných 60 dní před dnem hodnoty, ať graf ukazuje cokoli. */
object UsualValue {
    private const val MIN_DAYS = 7
    private const val STEPS_ROUNDING = 100

    /** Kroky ve větě zaokrouhlené na stovky („21 300“), přesnější číslo by nic navíc neřeklo. */
    fun steps(value: Double, fmt: Fmt): String = fmt.grouped((value / STEPS_ROUNDING).roundToLong() * STEPS_ROUNDING)

    fun of(type: MetricType, rows: List<MetricObservation>, day: LocalDate): Double? {
        if (MetricStatuses.direction(type) == MetricDirection.CATEGORICAL) return null
        val byDate = rows.filter { it.type == type && !it.deleted }.groupBy { it.localDate }
        val history = (1..PersonalBand.WINDOW_DAYS).mapNotNull { back ->
            Aggregation.value(type, byDate[day.minusDays(back.toLong()).toString()].orEmpty())
        }
        return Baseline.usualRange(history, MIN_DAYS)?.median
    }
}
