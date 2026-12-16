package app.pulse4.analytics

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Osobní pásmo pro STAV hodnoty („v obvyklém pásmu / nad / pod“): medián ± [WIDTH_SD] robustní SD z denních hodnot
 * pevného okna [WINDOW_DAYS] dní před hodnoceným dnem (hodnocený den do pásma nevstupuje), aspoň [MIN_VALUES] hodnot.
 *
 * Kreslené pásmo v grafech zůstává P25–P75 ([Baseline.usualRange]); to z definice opouští polovina hodnot, ze kterých
 * vzniklo, a jako práh stavu proto hlásilo odchylku zhruba každý druhý běžný den. Robustní SD je větší z 1,4826·MAD
 * a IQR/1,349, takže jednotlivé výkyvy pásmo nerozšíří a vyrovnaná řada ho nezúží na nulu.
 *
 * Podíl běžných dní mimo pásmo na stacionárních datech (simulace 40 000 dní, na každou stranu): 2,7 % při 60 hodnotách,
 * 3,3 % při 30, 4,9 % při 14 a 6 % při 10; P25–P75 dává 26–29 % na každou stranu.
 */
object PersonalBand {
    const val WINDOW_DAYS = 60
    const val MIN_VALUES = 10
    const val WIDTH_SD = 2.0

    private const val MAD_TO_SD = 1.4826
    private const val IQR_TO_SD = 1.349
    private const val Q1 = 0.25
    private const val Q2 = 0.5
    private const val Q3 = 0.75
    private const val MIN_RELATIVE_SD = 0.01

    enum class Position { BELOW, WITHIN, ABOVE }

    data class Band(val low: Double, val median: Double, val high: Double, val count: Int) {
        fun position(value: Double): Position = when {
            value < low -> Position.BELOW
            value > high -> Position.ABOVE
            else -> Position.WITHIN
        }
    }

    /**
     * [logScale] pro veličiny, jejichž rozptyl roste s úrovní (HRV): pásmo se počítá na logaritmech a vrací v původních
     * jednotkách. Bez dostatku platných hodnot `null` („sbírá se pásmo“).
     */
    fun of(history: List<Double>, logScale: Boolean = false): Band? {
        val valid = history.filter { it.isFinite() && (!logScale || it > 0.0) }
        if (valid.size < MIN_VALUES) return null
        val x = (if (logScale) valid.map { ln(it) } else valid).sorted()
        val median = Baseline.percentile(x, Q2)
        val mad = Baseline.percentile(x.map { abs(it - median) }.sorted(), Q2) * MAD_TO_SD
        val iqr = (Baseline.percentile(x, Q3) - Baseline.percentile(x, Q1)) / IQR_TO_SD
        val mean = x.average()
        val sd = sqrt(x.sumOf { (it - mean) * (it - mean) } / (x.size - 1))
        // Víc než polovina shodných hodnot dá MAD i IQR nulové: pak klasická SD; úplně stálá řada má pásmo ± 2 % mediánu.
        val floor = if (logScale) MIN_RELATIVE_SD else abs(median) * MIN_RELATIVE_SD
        val spread = maxOf(maxOf(mad, iqr).takeIf { it > 0.0 } ?: sd, floor)
        val low = median - WIDTH_SD * spread
        val high = median + WIDTH_SD * spread
        return if (logScale) Band(exp(low), exp(median), exp(high), valid.size) else Band(low, median, high, valid.size)
    }
}
