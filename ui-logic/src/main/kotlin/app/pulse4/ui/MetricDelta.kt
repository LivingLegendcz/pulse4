package app.pulse4.ui

import app.pulse4.domain.MetricType

/**
 * Rozdíl proti osobnímu mediánu („+0,4 kg vs medián“) se stejnou přesností a jednotkou jako hodnota metriky.
 * Dřív měly metriky bez vlastní větve nula desetinných míst a kilogramy bez převodu („+0 idx“, „+0 kg“ u svalů
 * v librách), H1-10.
 */
object MetricDelta {
    private val WEIGHT_TYPES = setOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS)
    private val ONE_DECIMAL = setOf(
        MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BODY_FAT, MetricType.BODY_WATER,
        MetricType.PULSE_WAVE_VELOCITY, MetricType.RESPIRATION, MetricType.VISCERAL_FAT,
    )

    fun decimals(type: MetricType): Int = when (type) {
        MetricType.BONE_MASS -> 2
        in ONE_DECIMAL -> 1
        else -> 0
    }

    /** [unit] = jednotka metriky v UI; u hmotností se použije jednotka formátovače (kg / lb). */
    fun vsMedian(type: MetricType, diff: Double, unit: String, fmt: Fmt): String {
        if (type == MetricType.SLEEP_DURATION) return "${sign(diff)}${(diff / SECONDS_PER_MINUTE).toLong()} min vs medián"
        val shown = if (type in WEIGHT_TYPES) fmt.convertWeight(diff) else diff
        val shownUnit = if (type in WEIGHT_TYPES) fmt.weightUnit() else unit
        val suffix = if (shownUnit.isNotBlank()) " $shownUnit" else ""
        return "${sign(shown)}${fmt.number(shown, decimals(type))}$suffix vs medián"
    }

    private fun sign(v: Double) = if (v >= 0) "+" else ""

    private const val SECONDS_PER_MINUTE = 60
}
