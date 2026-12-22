package app.pulse4.ui

/**
 * Jednotky kanálů grafu aktivity podle soustavy uživatele (H1-14). Hodnoty z [ActivityView.chart] jsou v SI
 * (m/s, m); graf je musí převést stejně jako popisek osy, jinak imperiální uživatel vidí „ft“ u metrů.
 */
object ActivityChannelUnits {
    fun unit(c: Channel, f: Fmt): String = when (c) {
        Channel.HEART_RATE -> "bpm"
        Channel.SPEED -> f.speedUnit()
        Channel.ELEVATION -> f.elevationUnit()
        Channel.CADENCE -> "spm"
        Channel.POWER -> "W"
        Channel.STRIDE_LENGTH -> f.strideUnit()
        Channel.GROUND_CONTACT_TIME -> "ms"
        Channel.GROUND_CONTACT_BALANCE -> "%"
        Channel.VERTICAL_OSCILLATION -> "cm"
        Channel.VERTICAL_RATIO -> "%"
        Channel.STAMINA -> "%"
        Channel.PERFORMANCE_CONDITION -> ""
    }

    /** Hodnota kanálu v SI převedená do jednotky z [unit]. */
    fun convert(c: Channel, v: Double, f: Fmt): Double = when (c) {
        Channel.SPEED -> f.convertSpeed(v)
        Channel.ELEVATION -> f.convertElevation(v)
        Channel.STRIDE_LENGTH -> f.convertStride(v)
        else -> v
    }

    fun convert(c: Channel, values: List<Double?>, f: Fmt): List<Double?> =
        if (c == Channel.SPEED || c == Channel.ELEVATION || c == Channel.STRIDE_LENGTH) {
            values.map { v -> v?.let { convert(c, it, f) } }
        } else {
            values
        }
}
