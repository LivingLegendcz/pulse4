package app.pulse4.ui

/**
 * Barevná pásma běžecké dynamiky podle příručky Garmin („Color Gauges and Running Dynamics Data“). Vertikální
 * oscilace (cm, snímač na hrudi) a vertikální poměr (%) mají každý vlastní hranice; dříve se oscilace barvila
 * hranicemi poměru, takže vycházela o pásmo hůř.
 */
object RunningDynamicsBands {
    /** Pořadí pásma od nejnižších hodnot: 0 fialová, 1 modrá, 2 zelená, 3 oranžová, 4 červená. */
    val VERTICAL_OSCILLATION_CM: List<Double> = listOf(6.4, 8.2, 9.8, 11.5)
    val VERTICAL_RATIO_PCT: List<Double> = listOf(6.1, 7.5, 8.7, 10.1)

    /** Pásmo hodnoty [value]; `null` pro kanál bez těchto pásem. Horní hranice 11,5 cm a 10,1 % patří ještě do oranžové. */
    fun band(channel: Channel, value: Double): Int? = when (channel) {
        Channel.VERTICAL_OSCILLATION -> index(VERTICAL_OSCILLATION_CM, value)
        Channel.VERTICAL_RATIO -> index(VERTICAL_RATIO_PCT, value)
        else -> null
    }

    private fun index(bounds: List<Double>, value: Double): Int {
        val below = bounds.indexOfFirst { value < it }
        return when {
            below >= 0 -> below
            value <= bounds.last() -> bounds.size - 1
            else -> bounds.size
        }
    }
}
