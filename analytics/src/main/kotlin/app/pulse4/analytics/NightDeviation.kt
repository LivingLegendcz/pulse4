package app.pulse4.analytics

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Rozhodnutí pro kartu „Váš den“: liší se dnešní ranní hodnoty (spánek a co se za noc naměřilo) od vlastního normálu
 * natolik, že stojí za větu?
 *
 * Každý vstup se srovná s mediánem svých předchozích nejvýše [WINDOW_DAYS] dní (dnešek do základu nevstupuje)
 * v jednotkách robustní SD, stejně jako [PersonalBand]. Den je pod normálem, když jsou aspoň [CLEAR_COUNT] vstupy
 * zároveň horší o [CLEAR_SD] a víc, nebo jeden o [EXTREME_SD]. Samotný menší výkyv se jen vyjmenuje.
 *
 * Proč ne „cokoli mimo ± 2 SD“: s pěti vstupy by karta hlásila odchylku v 24–35 % dní, kdy se nic neděje. Tohle
 * pravidlo dá 6–12 % (simulace 20 000 dní, 21–60 dní historie, vstupy nezávislé i společně se hýbající).
 */
object NightDeviation {
    const val WINDOW_DAYS = 60
    const val MIN_HISTORY = 21
    /** Méně srovnatelných vstupů nestačí na výrok o celém dni. */
    const val MIN_INPUTS = 2
    const val CLEAR_SD = 1.5
    const val CLEAR_COUNT = 2
    const val NOTABLE_SD = 2.0
    const val EXTREME_SD = 3.0

    private const val MAD_TO_SD = 1.4826
    private const val IQR_TO_SD = 1.349
    private const val Q1 = 0.25
    private const val Q2 = 0.5
    private const val Q3 = 0.75

    /**
     * Jeden vstup. [minSpread] je nejmenší uvažovaný rozptyl (u [logScale] relativní), aby z velmi vyrovnané řady
     * nebyl extrém při změně o jednotku.
     */
    data class Input<K>(
        val key: K,
        val today: Double?,
        val history: List<Double>,
        val higherIsBetter: Boolean,
        val minSpread: Double,
        val logScale: Boolean = false,
    )

    /** [towardBetter] je odchylka v SD ve směru „lépe“; [low]..[high] je obvyklé rozmezí (medián ± [NOTABLE_SD] SD). */
    data class Compared<K>(
        val key: K,
        val today: Double,
        val usual: Double,
        val low: Double,
        val high: Double,
        val days: Int,
        val towardBetter: Double,
    ) {
        /** Uvnitř obvyklého rozmezí, ale od [CLEAR_SD] výš u jeho hranice: u horní, když [aboveUsual], jinak u spodní. */
        val nearEdge: Boolean get() = abs(towardBetter) >= CLEAR_SD && abs(towardBetter) < NOTABLE_SD
        val aboveUsual: Boolean get() = today > usual
    }

    sealed interface Result<out K> {
        /** Žádná data k ničemu: karta se neukazuje. */
        data object NoData : Result<Nothing>
        data class Learning(val days: Int) : Result<Nothing>
        /** Historie stačí, ale dnešní hodnoty (aspoň [MIN_INPUTS]) nejsou. */
        data object WaitingForNight : Result<Nothing>
        /** [differing] seřazené od nejvýraznější odchylky; u [below] jen zhoršení. */
        data class Day<K>(val below: Boolean, val differing: List<Compared<K>>, val compared: List<Compared<K>>) : Result<K> {
            /** Hodnota v rozmezí, ale u horší hranice. Nejvýš jedna: dvě už dělají den [below] a jsou v [differing]. */
            val nearWorse: Compared<K>? get() = compared.firstOrNull { !below && it.nearEdge && it.towardBetter < 0 }
        }
    }

    fun <K> evaluate(inputs: List<Input<K>>): Result<K> {
        val histories = inputs.map { usable(it, it.history).size }.sortedDescending()
        val compared = inputs.mapNotNull(::compare)
        return when {
            compared.size >= MIN_INPUTS -> day(compared)
            histories.all { it == 0 } && inputs.none { it.today != null } -> Result.NoData
            // Kolik dní má i druhý nejdelší vstup: výrok potřebuje aspoň dva.
            histories.getOrElse(MIN_INPUTS - 1) { 0 } < MIN_HISTORY -> Result.Learning(histories.getOrElse(MIN_INPUTS - 1) { 0 })
            else -> Result.WaitingForNight
        }
    }

    private fun <K> day(compared: List<Compared<K>>): Result.Day<K> {
        val worse = compared.filter { it.towardBetter <= -CLEAR_SD }.sortedBy { it.towardBetter }
        val below = worse.size >= CLEAR_COUNT || worse.any { it.towardBetter <= -EXTREME_SD }
        val differing = if (below) worse else compared.filter { abs(it.towardBetter) >= NOTABLE_SD }.sortedByDescending { abs(it.towardBetter) }
        return Result.Day(below, differing, compared)
    }

    private fun <K> usable(input: Input<K>, values: List<Double>) = values.filter { it.isFinite() && (!input.logScale || it > 0.0) }

    /** `null`, když chybí dnešní hodnota nebo aspoň [MIN_HISTORY] předchozích dní. */
    fun <K> compare(input: Input<K>): Compared<K>? {
        val today = input.today?.let { usable(input, listOf(it)).firstOrNull() }
        val history = usable(input, input.history)
        if (today == null || history.size < MIN_HISTORY) return null
        val x = (if (input.logScale) history.map { ln(it) } else history).sorted()
        val median = Baseline.percentile(x, Q2)
        val spread = maxOf(robustSd(x, median), input.minSpread)
        val z = ((if (input.logScale) ln(today) else today) - median) / spread
        val low = median - NOTABLE_SD * spread
        val high = median + NOTABLE_SD * spread
        fun back(v: Double) = if (input.logScale) exp(v) else v
        return Compared(input.key, today, back(median), back(low), back(high), history.size, if (input.higherIsBetter) z else -z)
    }

    private fun robustSd(sorted: List<Double>, median: Double): Double {
        val mad = Baseline.percentile(sorted.map { abs(it - median) }.sorted(), Q2) * MAD_TO_SD
        val iqr = (Baseline.percentile(sorted, Q3) - Baseline.percentile(sorted, Q1)) / IQR_TO_SD
        val mean = sorted.average()
        return maxOf(mad, iqr).takeIf { it > 0.0 } ?: sqrt(sorted.sumOf { (it - mean) * (it - mean) } / (sorted.size - 1))
    }
}
