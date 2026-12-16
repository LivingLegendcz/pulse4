package app.pulse4.physio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Adaptivní detekce artefaktů v řadě RR intervalů (vynechané nebo falešně detekované údery,
 * extrasystoly, pohyb) podle Lipponen & Tarvainen 2019 (J Med Eng Technol 43:173–181).
 *
 * Proč ne pevný práh: dřívější pravidlo „víc než 20 % od mediánu ±5 sousedů“ označovalo vrcholy
 * a dna dechové vlny (RSA) u lidí s vysokou HRV a pomalým dechem jako artefakty. Na skutečném
 * záznamu (GUDB, osoba 18 vsedě, RMSSD 87,5 ms, pravidelný sinusový rytmus) vyřadilo 22 ze 126
 * úderů a RMSSD podhodnotilo o 8 %. Tady se prahy řídí variabilitou samotného záznamu:
 *
 * 1. Fyziologický rozsah [minRrMs, maxRrMs] (výchozí 300–2000 ms, tj. 30–200 bpm). Interval mimo
 *    rozsah je artefakt a dělí řadu na úseky stejně jako výpadek signálu (`breakBefore`).
 * 2. Řada rozdílů `dRR[i] = RR[i] − RR[i−1]` (jen uvnitř úseku) a řada odchylek od mediánu
 *    11 okolních intervalů `mRR[i]` (záporná odchylka se počítá dvojnásobně, kratší intervaly
 *    jsou podezřelejší). Práh pro každou řadu je [thresholdFactor] × robustní rozptyl řady
 *    v okně 91 úderů (v jednotkách kvartilové odchylky); pro normálně rozdělené rozdíly to
 *    odpovídá asi 3,5 SD.
 * 3. Úder se vyřadí jen tehdy, když má tvar artefaktu:
 *    - extrasystola: velký rozdíl a hned opačný velký rozdíl (krátký–dlouhý nebo dlouhý–krátký),
 *      vyřadí se oba intervaly;
 *    - dlouhý nebo krátký interval, po kterém se řada do dvou úderů vrátí (vynechaný úder;
 *      u falešně detekovaného úderu se vyřadí obě části rozděleného intervalu);
 *    - hrubá odchylka od místního mediánu (víc než trojnásobek prahu).
 *    Plynulá dechová vlna ani pozvolný trend takový tvar nemají, takže zůstávají celé.
 *
 * Odchylky od publikovaného postupu, ověřené na 50 záznamech GUDB (8181 úderů; původní filtr
 * vyřadil 0,94 %, tento 0,09 %, z toho nic u pravidelných rytmů s vysokou HRV):
 * - rozptyl se bere ze znaménkové řady (ne z absolutních hodnot), jinak práh vychází jen kolem
 *   2,2 SD a vyřazuje běžné údery;
 * - místo kvartilů (25. a 75. percentil) se bere polovina rozpětí 10.–90. percentilu přepočtená
 *   na kvartilovou odchylku normálního rozdělení. U dechové vlny s jedním prudkým krokem na
 *   nádech (pilovitý průběh při 4–6 úderech na dech) leží všechny prudké kroky nad 75. percentilem,
 *   kvartily je nevidí, práh spadne na úroveň šumu a pravidelné kroky by se vyřazovaly jako
 *   extrasystoly (v simulaci 4,2 % úderů, takto 0,25 % a jen při krocích kolem 30 % RR);
 * - prahy mají spodní mez [minThresholdMs] (u téměř konstantního tepu by jinak rozhodoval šum
 *   rozlišení senzoru) a horní mez [maxThresholdFraction] místního mediánu (když je artefaktů
 *   víc než čtvrtina, kvartily by práh nafoukly a nevyřadilo by se nic);
 * - práh odchylky od mediánu není nikdy menší než práh rozdílů (u řady s několika málo
 *   opakujícími se hodnotami by kvartily odchylek vyšly nulové).
 *
 * Interval se jen označí; RMSSD pak používá výhradně dvojice sousedních platných intervalů,
 * takže se přes vyřazený úder nepočítá žádný rozdíl (žádná interpolace).
 */
class RrArtifactFilter(
    private val minRrMs: Double = 300.0,
    private val maxRrMs: Double = 2000.0,
    private val thresholdFactor: Double = 5.2,
    private val minThresholdMs: Double = 20.0,
    private val maxThresholdFraction: Double = 0.30,
) {
    init {
        require(minRrMs > 0 && maxRrMs > minRrMs) { "Neplatný rozsah RR" }
        require(thresholdFactor > 0 && minThresholdMs > 0) { "Prahy musí být kladné" }
        require(maxThresholdFraction > 0 && maxThresholdFraction < 1) { "Horní mez prahu musí být podíl mediánu" }
    }

    /**
     * `true` = interval je platný (normal-to-normal), `false` = artefakt.
     * [breakBefore] jsou indexy, před kterými v záznamu chybí údery (výpadek signálu); přes takovou
     * mezeru se rozdíl nepočítá a sousedé z druhé strany mezery se neberou jako důkaz návratu.
     */
    fun classify(rrMs: List<Double>, breakBefore: Set<Int> = emptySet()): BooleanArray {
        val n = rrMs.size
        val inRange = BooleanArray(n) { rrMs[it].isFinite() && rrMs[it] in minRrMs..maxRrMs }
        val hasPrev = BooleanArray(n) { it > 0 && inRange[it] && inRange[it - 1] && it !in breakBefore }
        val scaled = scale(rrMs, inRange, hasPrev)
        val ok = inRange.copyOf()
        for (i in 0 until n) {
            if (!inRange[i]) continue
            when (scaled.verdict(i)) {
                Verdict.NORMAL -> Unit
                Verdict.SINGLE -> ok[i] = false
                Verdict.WITH_PREVIOUS -> { ok[i] = false; ok[i - 1] = false }
                Verdict.WITH_NEXT -> { ok[i] = false; ok[i + 1] = false }
            }
        }
        return ok
    }

    private enum class Verdict { NORMAL, SINGLE, WITH_PREVIOUS, WITH_NEXT }

    /** Řady vydělené svými časově proměnnými prahy (hodnota nad 1 = nad prahem). */
    private class Scaled(
        /** Číslo souvislého úseku, −1 pro interval mimo rozsah. */
        val segment: IntArray,
        /** dRR / práh rozdílů; 0 u prvního úderu úseku. */
        val ds: DoubleArray,
        /** mRR / práh odchylek od mediánu. */
        val ms: DoubleArray,
        /** (RR − medián) / práh rozdílů: náhrada rozdílu u prvního úderu úseku. */
        val startDeviation: DoubleArray,
        /** RR[i] + RR[i+1] odpovídá mediánu: falešně detekovaný úder rozdělil jeden interval na dva. */
        val splitsOneInterval: BooleanArray,
    ) {
        private fun hasPrev(i: Int): Boolean = i > 0 && segment[i - 1] == segment[i]

        /** Škálovaný rozdíl úderu [k], pokud leží ve stejném úseku jako [i]; jinak 0 (žádný důkaz). */
        private fun dsInSegment(k: Int, i: Int): Double = if (k in ds.indices && segment[k] == segment[i]) ds[k] else 0.0

        /** Po kroku nad prahem se řada vrací: následuje krok nad prahem opačným směrem. */
        private fun returnsAfter(step: Double, next: Double): Boolean = if (step > 0) next < -1 else next > 1

        fun verdict(i: Int): Verdict {
            val grossDeviation = abs(ms[i]) > GROSS_DEVIATION
            return when {
                !hasPrev(i) -> if (grossDeviation || segmentStartOutlier(i)) Verdict.SINGLE else Verdict.NORMAL
                ectopic(i) -> Verdict.WITH_PREVIOUS
                else -> longOrShort(i, grossDeviation)
            }
        }

        /**
         * První úder úseku nemá skutečný předchozí rozdíl. Místo něj se bere odchylka od místního
         * mediánu a jako důkaz stačí jen bezprostřední návrat dalšího úderu (pozvolný pokles nebo
         * růst na začátku záznamu artefakt není).
         */
        private fun segmentStartOutlier(i: Int): Boolean {
            val virtual = startDeviation[i]
            return abs(virtual) > 1 && returnsAfter(virtual, dsInSegment(i + 1, i))
        }

        /** Extrasystola: rozdíl nad prahem a sousední rozdíly opačným směrem (vzor NPN nebo PNP). */
        private fun ectopic(i: Int): Boolean {
            val x = ds[i]
            if (abs(x) <= 1) return false
            val before = dsInSegment(i - 1, i)
            val after = dsInSegment(i + 1, i)
            val boundary = -ECTOPIC_SLOPE * x
            return if (x > 0) max(before, after) < boundary - ECTOPIC_OFFSET else min(before, after) > boundary + ECTOPIC_OFFSET
        }

        /** Dlouhý nebo krátký interval, po kterém se řada do dvou úderů vrátí, nebo hrubá odchylka. */
        private fun longOrShort(i: Int, grossDeviation: Boolean): Verdict {
            val x = ds[i]
            val next1 = dsInSegment(i + 1, i)
            val next2 = dsInSegment(i + 2, i)
            val isLong = x > 1 && min(next1, next2) < -1
            val isShort = x < -1 && max(next1, next2) > 1
            return when {
                isShort && splitsOneInterval[i] -> Verdict.WITH_NEXT
                isLong || isShort || grossDeviation -> Verdict.SINGLE
                else -> Verdict.NORMAL
            }
        }
    }

    private fun scale(rr: List<Double>, inRange: BooleanArray, hasPrev: BooleanArray): Scaled {
        val n = rr.size
        val median = DoubleArray(n) { i -> if (inRange[i]) windowMedian(rr, inRange, i) else Double.NaN }
        val d = DoubleArray(n) { i -> if (hasPrev[i]) rr[i] - rr[i - 1] else 0.0 }
        val m = DoubleArray(n) { i -> if (inRange[i]) medianDeviation(rr[i], median[i]) else 0.0 }
        // Mimo rozsah zůstává práh 1 (jen aby se nedělilo nulou; takový interval se dál nehodnotí).
        val th1 = DoubleArray(n) { i -> if (inRange[i]) threshold(d, hasPrev, i, maxThresholdFraction * median[i]) else 1.0 }
        val th2 = DoubleArray(n) { i ->
            if (inRange[i]) max(threshold(m, inRange, i, maxThresholdFraction * median[i]), th1[i]) else 1.0
        }
        return Scaled(
            segment = segments(inRange, hasPrev),
            ds = DoubleArray(n) { i -> d[i] / th1[i] },
            ms = DoubleArray(n) { i -> m[i] / th2[i] },
            startDeviation = DoubleArray(n) { i -> if (inRange[i]) (rr[i] - median[i]) / th1[i] else 0.0 },
            splitsOneInterval = BooleanArray(n) { i ->
                i + 1 < n && hasPrev[i + 1] && abs(rr[i] + rr[i + 1] - median[i]) < th2[i]
            },
        )
    }

    /** Číslo souvislého úseku pro každý interval; nový úsek začíná za mezerou nebo za intervalem mimo rozsah. */
    private fun segments(inRange: BooleanArray, hasPrev: BooleanArray): IntArray {
        var current = -1
        return IntArray(inRange.size) { i ->
            if (inRange[i] && !hasPrev[i]) current++
            if (inRange[i]) current else -1
        }
    }

    /** Odchylka od místního mediánu; záporná (kratší interval) se počítá dvojnásobně. */
    private fun medianDeviation(rr: Double, median: Double): Double {
        val deviation = rr - median
        return if (deviation < 0) deviation * SHORT_DEVIATION_WEIGHT else deviation
    }

    /** Práh = [thresholdFactor] × robustní rozptyl platných hodnot v okně kolem [i], v mezích [minThresholdMs]..[cap]. */
    private fun threshold(values: DoubleArray, valid: BooleanArray, i: Int, cap: Double): Double {
        val from = max(0, i - THRESHOLD_HALF_WINDOW)
        val to = min(values.lastIndex, i + THRESHOLD_HALF_WINDOW)
        val window = (from..to).filter { valid[it] }.map { values[it] }.sorted()
        if (window.size < MIN_THRESHOLD_SAMPLES) return cap
        val halfSpread = (percentile(window, UPPER_QUANTILE) - percentile(window, LOWER_QUANTILE)) / 2.0
        return (thresholdFactor * halfSpread * SPREAD_TO_QUARTILE_DEVIATION).coerceIn(min(minThresholdMs, cap), cap)
    }

    private fun windowMedian(rr: List<Double>, inRange: BooleanArray, i: Int): Double {
        val from = max(0, i - MEDIAN_HALF_WINDOW)
        val to = min(rr.lastIndex, i + MEDIAN_HALF_WINDOW)
        return percentile((from..to).filter { inRange[it] }.map { rr[it] }.sorted(), MEDIAN)
    }

    /** Percentil s lineární interpolací (typ 7, stejně jako numpy). */
    private fun percentile(sorted: List<Double>, p: Double): Double {
        val pos = p * (sorted.size - 1)
        val lo = pos.toInt()
        val hi = min(lo + 1, sorted.lastIndex)
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)
    }

    private companion object {
        /** Medián přes ±5 úderů (11 úderů jako v původní práci). */
        const val MEDIAN_HALF_WINDOW = 5

        /** Prahy z okna ±45 úderů (91 úderů). */
        const val THRESHOLD_HALF_WINDOW = 45
        const val MIN_THRESHOLD_SAMPLES = 4
        const val LOWER_QUANTILE = 0.10
        const val MEDIAN = 0.5
        const val UPPER_QUANTILE = 0.90

        /** Kvartilová odchylka normálního rozdělení (0,6745 SD) dělená polovinou rozpětí 10.–90. percentilu (1,2816 SD). */
        const val SPREAD_TO_QUARTILE_DEVIATION = 0.526307
        const val SHORT_DEVIATION_WEIGHT = 2.0
        const val GROSS_DEVIATION = 3.0

        /** Hranice vzoru extrasystoly v rovině (dRR[i], sousední dRR): konstanty c1, c2 z původní práce. */
        const val ECTOPIC_SLOPE = 0.13
        const val ECTOPIC_OFFSET = 0.17
    }
}
