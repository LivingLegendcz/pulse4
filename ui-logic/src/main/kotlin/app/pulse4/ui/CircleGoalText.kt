package app.pulse4.ui

import app.pulse4.sync.CircleGoalMetric
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

/** Hodnoty společného cíle v jednotkách uživatele: zobrazení a zadání cílové hodnoty. */
object CircleGoalText {
    private const val HOUR_S = 3600.0
    private const val MINUTE_S = 60
    private const val TENTHS = 10
    private const val WHOLE_FROM = 1000.0
    private const val METRES_IN_KM = 1000.0
    private const val METRES_IN_MILE = 1609.344
    private const val FEET_IN_METRE = 3.28084
    private const val HUNDRED = 100L

    /** Nejvyšší hodnota, o kterou smí přepočet jednotek zkreslit celé číslo (100 mil není přesně v metrech). */
    private const val ROUNDING = 0.005

    /**
     * Splněná část bez jednotky („42,3“) nebo čas („5 h 20 min“). Zaokrouhluje se dolů, aby nikdy nevypadalo splněné,
     * co splněné není.
     */
    fun done(metric: CircleGoalMetric, value: Double, fmt: Fmt): String = when (metric) {
        CircleGoalMetric.DISTANCE -> distance(fmt.convertDistanceKm(value) + ROUNDING, fmt)
        CircleGoalMetric.TIME -> time(value.toLong())
        CircleGoalMetric.COUNT, CircleGoalMetric.STEPS -> fmt.grouped(value.toLong())
        CircleGoalMetric.ASCENT -> fmt.grouped((fmt.convertElevation(value) + ROUNDING).toLong())
    }

    /** Hodnota i s jednotkou; u počtu a kroků jen číslo, slovo k němu patří do textů aplikace. */
    fun withUnit(metric: CircleGoalMetric, value: Double, fmt: Fmt): String = done(metric, value, fmt) + when (metric) {
        CircleGoalMetric.DISTANCE -> " ${fmt.distanceUnit()}"
        CircleGoalMetric.ASCENT -> " ${fmt.elevationUnit()}"
        else -> ""
    }

    /** Rozumný začátek pro nový cíl za týden; uživatel ho přepíše. */
    fun suggested(metric: CircleGoalMetric): String = when (metric) {
        CircleGoalMetric.DISTANCE -> "100"
        CircleGoalMetric.TIME, CircleGoalMetric.COUNT -> "10"
        CircleGoalMetric.ASCENT -> "1000"
        CircleGoalMetric.STEPS -> "100000"
    }

    /** Kolik kroků denně vychází na jednoho člena, zaokrouhleno nahoru na stovky, aby cíl opravdu vyšel. */
    fun stepsPerDay(target: Long, days: Int, members: Int): Long =
        (target.toDouble() / days / members.coerceAtLeast(1) / HUNDRED).let(::ceil).toLong() * HUNDRED

    /** Předvyplněná cílová hodnota v editoru: kilometry nebo míle, hodiny, počet. */
    fun editable(metric: CircleGoalMetric, target: Long, fmt: Fmt): String = when (metric) {
        CircleGoalMetric.DISTANCE -> fmt.number(fmt.convertDistanceKm(target.toDouble()), 1)
        CircleGoalMetric.TIME -> fmt.number(target / HOUR_S, 1)
        CircleGoalMetric.COUNT, CircleGoalMetric.STEPS -> target.toString()
        CircleGoalMetric.ASCENT -> fmt.number(fmt.convertElevation(target.toDouble()))
    }.replace(Regex("[.,]0$"), "")

    /** Mez povoleného rozsahu v jednotkách pole, velká čísla po tisících. */
    fun limit(metric: CircleGoalMetric, value: Long, fmt: Fmt): String =
        if (metric == CircleGoalMetric.DISTANCE || metric == CircleGoalMetric.TIME) editable(metric, value, fmt) else done(metric, value.toDouble(), fmt)

    /** Cílová hodnota z textu zadaného uživatelem; `null`, když to není číslo nebo je mimo povolený rozsah. */
    fun target(metric: CircleGoalMetric, text: String, imperial: Boolean): Long? {
        val number = text.filterNot { it.isWhitespace() || it == '\u00A0' || it == '\u202F' }.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val value = when (metric) {
            CircleGoalMetric.DISTANCE -> if (imperial) number * METRES_IN_MILE else number * METRES_IN_KM
            CircleGoalMetric.TIME -> number * HOUR_S
            CircleGoalMetric.ASCENT -> if (imperial) number / FEET_IN_METRE else number
            CircleGoalMetric.COUNT, CircleGoalMetric.STEPS -> if (number % 1.0 == 0.0) number else Double.NaN
        }
        return if (value.isNaN()) null else round(value).toLong().takeIf { it in metric.range }
    }

    private fun distance(value: Double, fmt: Fmt): String =
        if (value >= WHOLE_FROM) fmt.grouped(value.toLong()) else fmt.number(floor(value * TENTHS) / TENTHS, 1).replace(Regex("[.,]0$"), "")

    private fun time(seconds: Long): String {
        val hours = seconds / HOUR_S.toLong()
        val minutes = seconds % HOUR_S.toLong() / MINUTE_S
        return when {
            hours == 0L -> "$minutes min"
            minutes == 0L -> "$hours h"
            else -> "$hours h $minutes min"
        }
    }
}
