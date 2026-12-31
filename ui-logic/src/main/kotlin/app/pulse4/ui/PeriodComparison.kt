package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.domain.WatchWindows
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/** Období souhrnu Aktivit, které má předchůdce; „Celkem“ srovnání nemá. */
enum class ComparedPeriod { WEEK, MONTH, YEAR }

/** Součty aktivit za období. */
data class ActivityTotals(
    val count: Int = 0,
    val distanceM: Double = 0.0,
    val timeS: Double = 0.0,
    val ascentM: Double = 0.0,
    val kcal: Double = 0.0,
) {
    operator fun plus(o: ActivityTotals) =
        ActivityTotals(count + o.count, distanceM + o.distanceM, timeS + o.timeS, ascentM + o.ascentM, kcal + o.kcal)
}

/** Aktivita vstupující do srovnání. */
data class ComparedActivity(val day: LocalDate, val sport: Sport, val totals: ActivityTotals)

/** Jeden sport v obou obdobích; [lastBefore] je jeho poslední den před začátkem současného období. */
data class SportComparison(val sport: Sport, val current: ActivityTotals, val previous: ActivityTotals, val lastBefore: LocalDate?) {
    /** Srovnává se vzdálenost; čas tam, kde ji sport nemá nebo kde by „ostatní“ sčítaly různé druhy pohybu. */
    val byDistance: Boolean get() = sport != Sport.OTHER && listOf(current, previous).all { it.count == 0 || it.distanceM > 0.0 }
}

/** Tento týden, měsíc nebo rok proti předchozímu do stejného dne: úterý proti minulému úterý, ne proti celému týdnu. */
object ActivityComparisons {
    /**
     * Každý sport zvlášť, kilometry běhu a chůze se nesčítají. První jsou sporty, kterým patřilo nejvíc času teď, pak
     * ty jen z minula. [items] jsou aktivity po filtrech obrazovky, [firstDay] nejstarší známá aktivita bez filtrů.
     * Prázdné, když historie nesahá před začátek předchozího období (součet by byl neúplný a rozdíl falešný).
     */
    fun of(items: List<ComparedActivity>, period: ComparedPeriod, today: LocalDate, firstDay: LocalDate?): List<SportComparison> {
        val start = when (period) {
            ComparedPeriod.WEEK -> today.minusDays(today.dayOfWeek.value - 1L)
            ComparedPeriod.MONTH -> today.withDayOfMonth(1)
            ComparedPeriod.YEAR -> today.withDayOfYear(1)
        }
        val previous = shift(period, start)..shift(period, today)
        if (firstDay == null || firstDay > previous.start) return emptyList()
        return items.groupBy { it.sport }.map { (sport, own) ->
            fun total(days: ClosedRange<LocalDate>) = own.filter { it.day in days }.fold(ActivityTotals()) { sum, a -> sum + a.totals }
            SportComparison(sport, total(start..today), total(previous), own.map { it.day }.filter { it < start }.maxOrNull())
        }.filter { it.current.count + it.previous.count > 0 }
            .sortedWith(compareBy({ it.current.count == 0 }, { -it.current.timeS }, { -it.previous.timeS }))
    }

    /** Kratší předchozí měsíc a 29. únor se zkrátí na poslední existující den. */
    private fun shift(period: ComparedPeriod, day: LocalDate): LocalDate = when (period) {
        ComparedPeriod.WEEK -> day.minusWeeks(1)
        ComparedPeriod.MONTH -> day.minusMonths(1)
        ComparedPeriod.YEAR -> day.minusYears(1)
    }

    /** Rozdíl do 5 % předchozího součtu se slovem neoznačuje jako víc ani méně. */
    fun similar(current: Double, previous: Double): Boolean = abs(current - previous) <= SIMILAR_SHARE * previous

    private const val SIMILAR_SHARE = 0.05
}

/**
 * Průměr posledních N dní proti předchozím N dnům. [withinUsualSwing] = rozdíl je menší než běžné denní kolísání
 * (směrodatná odchylka denních hodnot předchozího období [dailySwing]). [negligible] = tak malý, že nemá cenu ho vyčíslovat
 * („o 1 min méně“ u spánku, který kolísá o půl hodiny).
 */
data class MetricPeriodComparison(val average: Double, val previousAverage: Double, val dailySwing: Double) {
    val diff: Double get() = average - previousAverage
    val withinUsualSwing: Boolean get() = abs(diff) < dailySwing
    val negligible: Boolean get() = abs(diff) < NEGLIGIBLE_SHARE * dailySwing

    private companion object {
        const val NEGLIGIBLE_SHARE = 0.1
    }
}

object MetricComparisons {
    /** Hodnota dneška během dne teprve roste, do průměru proto nepatří. */
    val GROWING_TODAY = setOf(MetricType.STEPS, MetricType.STRESS) + WatchWindows.RUNNING_TOTALS

    private const val MIN_MEASUREMENTS = 3
    private const val MIN_COVERAGE = 2.0 / 3.0
    private const val PERCENT = 100.0

    /**
     * [measuredDaily] = metrika má mít hodnotu každý den; obě období pak potřebují aspoň dvě třetiny dní. Vážení je
     * řidší, stačí mu [MIN_MEASUREMENTS] dny s měřením. Jinak `null`.
     */
    fun of(type: MetricType, rows: List<MetricObservation>, today: LocalDate, days: Int, measuredDaily: Boolean): MetricPeriodComparison? {
        if (MetricStatuses.direction(type) == MetricDirection.CATEGORICAL) return null
        return compare(daily(type, rows), today, days, measuredDaily, skipToday = type in GROWING_TODAY)
    }

    /** Hmotnost tuku (kg) jen ze dnů, kdy se změřila váha i podíl tuku. */
    fun fatMass(weightRows: List<MetricObservation>, fatRows: List<MetricObservation>, today: LocalDate, days: Int): MetricPeriodComparison? {
        val fat = daily(MetricType.BODY_FAT, fatRows)
        val mass = daily(MetricType.WEIGHT, weightRows).mapNotNull { (day, kg) -> fat[day]?.let { day to kg * it / PERCENT } }.toMap()
        return compare(mass, today, days, measuredDaily = false, skipToday = false)
    }

    private fun daily(type: MetricType, rows: List<MetricObservation>): Map<LocalDate, Double> =
        rows.filter { it.type == type && !it.deleted }.groupBy { it.localDate }
            .mapNotNull { (iso, samples) -> DayWindow.parse(iso)?.let { day -> Aggregation.value(type, samples)?.let { day to it } } }
            .toMap()

    private fun compare(byDay: Map<LocalDate, Double>, today: LocalDate, days: Int, measuredDaily: Boolean, skipToday: Boolean): MetricPeriodComparison? {
        fun values(back: IntRange) = back.mapNotNull { byDay[today.minusDays(it.toLong())] }
        val current = values((if (skipToday) 1 else 0) until days)
        val previous = values(days until 2 * days)
        val needed = if (measuredDaily) maxOf(MIN_MEASUREMENTS, ceil(days * MIN_COVERAGE).toInt()) else MIN_MEASUREMENTS
        if (minOf(current.size, previous.size) < needed) return null
        val mean = previous.average()
        val sd = sqrt(previous.sumOf { (it - mean) * (it - mean) } / (previous.size - 1))
        return MetricPeriodComparison(current.average(), mean, sd)
    }
}
