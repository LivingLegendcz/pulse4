package app.pulse4.ui

import app.pulse4.domain.MetricType
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.tr
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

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
        MetricType.PULSE_WAVE_VELOCITY, MetricType.RESPIRATION, MetricType.VISCERAL_FAT, MetricType.DISTANCE,
        MetricType.TEMPERATURE,
    )

    fun decimals(type: MetricType): Int = when (type) {
        MetricType.BONE_MASS -> 2
        in ONE_DECIMAL -> 1
        else -> 0
    }

    /**
     * Desetinná místa rozsahu „Min · Max“ pod hodnotou [shown]: stejně jako u hodnoty samé („10,18 km“ má dvě, „9“ žádné).
     * Spánek je v grafu v hodinách, proto u rozsahu [spread] pod tři hodiny ukazuje setiny.
     */
    fun rangeDecimals(shown: String, spread: Double): Int = when {
        " h" in shown -> if (spread < SLEEP_FINE_SPREAD_H) 2 else 0
        else -> DECIMAL_PART.find(shown)?.groupValues?.get(1)?.length ?: 0
    }

    /**
     * Popisek rozsahu pod poslední hodnotou. U metrik měřených během celého dne je graf z denních souhrnů, ne z jednotlivých
     * měření, takže poslední hodnota může ležet mimo něj (SpO2 98 % vedle „Max 96“); popisek to proto říká.
     */
    fun rangeLabel(type: MetricType, lo: String, hi: String): String =
        if (type in WatchWindows.TYPES) "${rangeTitle(type)} $lo–$hi" else "Min $lo · Max $hi"

    fun rangeTitle(type: MetricType): String = when {
        type !in WatchWindows.TYPES -> tr("Rozpětí Min – Max", "Range Min – Max")
        Aggregation.of(type) == Agg.MAX -> tr("Denní maxima", "Daily highs")
        else -> tr("Denní průměry", "Daily averages")
    }

    /** [unit] = jednotka metriky v UI; u hmotností se použije jednotka formátovače (kg / lb). */
    fun vsMedian(type: MetricType, diff: Double, unit: String, fmt: Fmt): String {
        if (type == MetricType.SLEEP_DURATION) return tr(
            "${signed(diff / SECONDS_PER_MINUTE, 0, fmt, truncate = true)} min vs medián",
            "${signed(diff / SECONDS_PER_MINUTE, 0, fmt, truncate = true)} min vs median",
        )
        val shown = if (type in WEIGHT_TYPES) fmt.convertWeight(diff) else diff * fmt.lengthScale(type)
        val shownUnit = if (type in WEIGHT_TYPES) fmt.weightUnit() else unit
        val suffix = if (shownUnit.isNotBlank()) " $shownUnit" else ""
        return tr("${signed(shown, decimals(type), fmt)}$suffix vs medián", "${signed(shown, decimals(type), fmt)}$suffix vs median")
    }

    /**
     * Režim detailu složení těla: [asShare] = obrazovka ukazuje podíl váhy v procentech (jinak hmotnost),
     * [refWeightKg] = váha, kterou přepočítává hodnotu nad rozdílem; bez ní platí vlastní jednotka metriky.
     */
    class BodyMode(val asShare: Boolean, val refWeightKg: Double?)

    /**
     * Velikost rozdílu bez znaménka pro běžnou větu („1 h 5 min“, „0,4 kg“, „12 ms“). `null`, když se po zaokrouhlení
     * nic neliší. Směr a slovo „obvykle“ doplní text obrazovky.
     */
    fun magnitude(type: MetricType, diff: Double, unit: String, fmt: Fmt): String? =
        if (type == MetricType.SLEEP_DURATION) sleepMagnitude(abs(diff), fmt) else valueMagnitude(type, abs(diff), unit, fmt)

    private fun sleepMagnitude(seconds: Double, fmt: Fmt): String? {
        val minutes = (seconds / SECONDS_PER_MINUTE).roundToLong()
        return when {
            minutes == 0L -> null
            minutes < MINUTES_PER_HOUR -> "$minutes min"
            else -> fmt.sleep(minutes * SECONDS_PER_MINUTE.toDouble())
        }
    }

    private fun valueMagnitude(type: MetricType, size: Double, unit: String, fmt: Fmt): String? {
        val shown = if (type in WEIGHT_TYPES) fmt.convertWeight(size) else size * fmt.lengthScale(type)
        val shownUnit = if (type in WEIGHT_TYPES) fmt.weightUnit() else unit
        // „/ 100“ je rozsah stupnice, ne jednotka: „o 5 víc“, ne „o 5 / 100 víc“.
        val suffix = if (shownUnit.isNotBlank() && !shownUnit.startsWith("/")) " $shownUnit" else ""
        val text = fmt.number(shown, decimals(type))
        return if (text.none { it in '1'..'9' }) null else text + suffix
    }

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
                tr(
                    "${signed(fmt.convertWeight(ref * (diff / PERCENT)), 1, fmt)} ${fmt.weightUnit()} vs medián",
                    "${signed(fmt.convertWeight(ref * (diff / PERCENT)), 1, fmt)} ${fmt.weightUnit()} vs median",
                )
            type in MASS_SHARE_TYPES && mode.asShare -> tr("${signed(diff / ref * PERCENT, 1, fmt)} % vs medián", "${signed(diff / ref * PERCENT, 1, fmt)} % vs median")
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

    private val DECIMAL_PART = Regex("""\d[.,](\d+)""")
    private const val SLEEP_FINE_SPREAD_H = 3.0
    private const val NO_DIRECTION = "±"
    private const val SECONDS_PER_MINUTE = 60
    private const val PERCENT = 100.0
    private const val MINUTES_PER_HOUR = 60
}
