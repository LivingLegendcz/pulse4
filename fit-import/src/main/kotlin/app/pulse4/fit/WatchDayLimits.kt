package app.pulse4.fit

import app.pulse4.domain.MetricType

/**
 * Nejvyšší věrohodné součty za den (minuty intenzity za týden). Nad nimi jde o vadný čítač. U součtů vyhrává vyšší
 * hodnota, takže jediný nesmysl by den pokazil natrvalo.
 */
object WatchDayLimits {
    const val STEPS = 200_000L
    const val CALORIES = 30_000L
    const val FLOORS = 3_000L
    const val ASCENT_M = 9_000.0
    const val DISTANCE_M = 500_000.0
    const val WEEK_MINUTES = 10_080L

    fun of(type: MetricType): Double? = when (type) {
        MetricType.STEPS -> STEPS.toDouble()
        MetricType.CALORIES, MetricType.ACTIVE_CALORIES -> CALORIES.toDouble()
        MetricType.FLOORS -> FLOORS.toDouble()
        MetricType.ASCENT -> ASCENT_M
        MetricType.DISTANCE -> DISTANCE_M
        MetricType.INTENSITY_MINUTES -> WEEK_MINUTES.toDouble()
        else -> null
    }
}
