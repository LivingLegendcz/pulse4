package app.pulse4.ui

import app.pulse4.sync.CircleGoalMetric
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

    /** Nejvyšší hodnota, o kterou smí přepočet jednotek zkreslit celé číslo (100 mil není přesně v metrech). */
    private const val ROUNDING = 0.005

    /**
     * Splněná část bez jednotky („42,3“) nebo čas („5 h 20 min“). Zaokrouhluje se dolů, aby nikdy nevypadalo splněné,
     * co splněné není.
     */
    fun done(metric: CircleGoalMetric, value: Double, fmt: Fmt): String = when (metric) {
        CircleGoalMetric.DISTANCE -> distance(fmt.convertDistanceKm(value) + ROUNDING, fmt)
        CircleGoalMetric.TIME -> time(value.toLong())
        CircleGoalMetric.COUNT -> fmt.grouped(value.toLong())
    }

    /** Hodnota i s jednotkou; u počtu jen číslo, slovo k němu patří do textů aplikace. */
    fun withUnit(metric: CircleGoalMetric, value: Double, fmt: Fmt): String =
        done(metric, value, fmt).let { if (metric == CircleGoalMetric.DISTANCE) "$it ${fmt.distanceUnit()}" else it }

    /** Předvyplněná cílová hodnota v editoru: kilometry nebo míle, hodiny, počet. */
    fun editable(metric: CircleGoalMetric, target: Long, fmt: Fmt): String = when (metric) {
        CircleGoalMetric.DISTANCE -> fmt.number(fmt.convertDistanceKm(target.toDouble()), 1)
        CircleGoalMetric.TIME -> fmt.number(target / HOUR_S, 1)
        CircleGoalMetric.COUNT -> target.toString()
    }.replace(Regex("[.,]0$"), "")

    /** Cílová hodnota z textu zadaného uživatelem; `null`, když to není číslo nebo je mimo povolený rozsah. */
    fun target(metric: CircleGoalMetric, text: String, imperial: Boolean): Long? {
        val number = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val value = when (metric) {
            CircleGoalMetric.DISTANCE -> if (imperial) number * METRES_IN_MILE else number * METRES_IN_KM
            CircleGoalMetric.TIME -> number * HOUR_S
            CircleGoalMetric.COUNT -> if (number % 1.0 == 0.0) number else Double.NaN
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
