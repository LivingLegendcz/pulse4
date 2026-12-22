package app.pulse4.ui

import app.pulse4.domain.MetricType
import kotlin.math.abs
import kotlin.math.floor

/**
 * Rozdíl proti osobnímu mediánu („+0,4 kg vs medián“) se stejnou přesností a jednotkou jako hodnota metriky.
 * Dřív měly metriky bez vlastní větve nula desetinných míst a kilogramy bez převodu („+0 idx“, „+0 kg“ u svalů
 * v librách), H1-10.
 */
object MetricDelta {
    private val WEIGHT_TYPES = setOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS)
    private val MASS_SHARE_TYPES = setOf(MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS)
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
        if (type == MetricType.SLEEP_DURATION) return "${signed(diff / SECONDS_PER_MINUTE, 0, fmt, truncate = true)} min vs medián"
        val shown = if (type in WEIGHT_TYPES) fmt.convertWeight(diff) else diff
        val shownUnit = if (type in WEIGHT_TYPES) fmt.weightUnit() else unit
        val suffix = if (shownUnit.isNotBlank()) " $shownUnit" else ""
        return "${signed(shown, decimals(type), fmt)}$suffix vs medián"
    }

    /**
     * Režim detailu složení těla: [asShare] = obrazovka ukazuje podíl váhy v procentech (jinak hmotnost),
     * [refWeightKg] = váha, kterou přepočítává hodnotu nad rozdílem; bez ní platí vlastní jednotka metriky.
     */
    class BodyMode(val asShare: Boolean, val refWeightKg: Double?)

    /**
     * Rozdíl v jednotce, ve které detail složení těla právě ukazuje hodnotu i medián: tuk přepnutý na hmotnost je
     * v kg / lb, svaly, kosti a beztuková hmota přepnuté na podíl jsou v procentech váhy. Dřív zůstal rozdíl svalů
     * v kilogramech i pod hodnotou v procentech („45,2 %“ a pod tím „+0,4 kg vs medián“).
     */
    fun vsMedian(type: MetricType, diff: Double, unit: String, fmt: Fmt, mode: BodyMode): String {
        val ref = mode.refWeightKg?.takeIf { it > 0.0 }
        return when {
            ref == null -> vsMedian(type, diff, unit, fmt)
            type == MetricType.BODY_FAT && !mode.asShare ->
                "${signed(fmt.convertWeight(ref * (diff / PERCENT)), 1, fmt)} ${fmt.weightUnit()} vs medián"
            type in MASS_SHARE_TYPES && mode.asShare -> "${signed(diff / ref * PERCENT, 1, fmt)} % vs medián"
            else -> vsMedian(type, diff, unit, fmt)
        }
    }

    /** Text z [vsMedian] nebo [signed] říká, že rozdíl po zaokrouhlení zmizel; takový rozdíl nemá ani barvu směru. */
    fun vanished(text: String): Boolean = text.startsWith(NO_DIRECTION)

    /**
     * Rozdíl se znaménkem: „+0,4“, „-0,4“. Rozdíl, který se po zaokrouhlení ztratí, je „±0,0“; dřív vyšlo podle
     * strany, ze které se k nule blížil, „+0,0“ nebo „-0,0“, což vypadá jako změna tam, kde žádná není.
     * [truncate] bere jen celou část (minuty spánku se neuvádějí zaokrouhlené nahoru).
     */
    fun signed(value: Double, decimals: Int, fmt: Fmt, truncate: Boolean = false): String {
        val magnitude = abs(value).let { if (truncate) floor(it) else it }
        val text = fmt.number(magnitude, decimals)
        return when {
            text.none { it in '1'..'9' } -> "$NO_DIRECTION$text"
            value < 0 -> "-$text"
            else -> "+$text"
        }
    }

    private const val NO_DIRECTION = "±"
    private const val SECONDS_PER_MINUTE = 60
    private const val PERCENT = 100.0
}
