package app.pulse4.analytics

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Orientační skóre „Připravenost“: dnešní hodnoty proti vlastnímu běžnému stavu člověka, nikoli proti populační normě.
 *
 * Každý vstup se převede na odchylku od průměru jeho předchozích nejvýše [BASELINE_DAYS] dní (bez dneška) v jednotkách
 * směrodatné odchylky téhož období; noční HRV na logaritmické škále (lnRMSSD), protože tam je rozptyl úměrný úrovni
 * (Plews et al. 2012, Int J Sports Physiol Perform 7:251; Buchheit 2014, Front Physiol 5:73). Odchylka se ořízne na
 * ±[Z_CAP] SD a přičte s pevnou vahou k neutrálnímu základu [NEUTRAL_SCORE]. Stejná relativní změna tak dá stejný
 * výsledek člověku s HRV 25 ms i 100 ms a jeden vstup nemůže skóre posunout o víc než dvojnásobek své váhy.
 *
 * Bez základny (aspoň [MIN_BASELINE] dní u HRV nebo klidového tepu) a bez dnešní hodnoty se žádné číslo nevrací:
 * „není s čím srovnat“ je jiný stav než „dobrý den“.
 *
 * HRV a klidový tep mají stejnou váhu (4 body za 1 SD), takže každý z nich sám posune den pod běžný stav až při
 * odchylce kolem 2 SD; skóre spánku a denní maximum Body Battery mají váhu poloviční.
 *
 * Podíl dní hodnocených jako [Verdict.BELOW] nebo hůř na stacionárních datech (nic se neděje, jen běžný šum; simulace
 * 60 000 dní): jen HRV 4 %, HRV + klidový tep 9 %, všechny čtyři nezávislé vstupy 11 % (se 14denní základnou 12 %).
 * Když se vstupy hýbou společně (sdílený faktor 0,3–0,5, tedy skutečně horší noc), 17–19 %. [Verdict.FAR_BELOW]
 * vyžaduje shodu více vstupů: 0,2 % u nezávislých, 1,5–3 % u společně se hýbajících. Je to odhad pro orientaci, ne
 * lékařské ani tréninkové doporučení.
 */
object Readiness {
    const val BASELINE_DAYS = 60
    const val MIN_BASELINE = 14
    const val Z_CAP = 2.0
    const val NEUTRAL_SCORE = 77

    private const val ABOVE_FROM = 85
    private const val USUAL_FROM = 70
    private const val BELOW_FROM = 60
    private const val MIN_SCORE = 1
    private const val MAX_SCORE = 99
    private const val CLEAR_DEVIATION_SD = 1.0

    /**
     * Vstupy skóre. [pointsPerSd] je váha jedné směrodatné odchylky, [sdFloor] nejmenší uvažovaný rozptyl (v jednotkách
     * škály, na které se počítá), aby velmi stálá základna neudělala z běžné změny o jednotku extrém.
     */
    enum class Signal(val pointsPerSd: Double, val higherIsBetter: Boolean, val logScale: Boolean, val sdFloor: Double, val core: Boolean) {
        /** Noční HRV (RMSSD, ms). */
        HRV(pointsPerSd = 4.0, higherIsBetter = true, logScale = true, sdFloor = 0.05, core = true),
        /** Klidový tep (bpm); vyšší než obvykle je nepříznivý. */
        RESTING_HR(pointsPerSd = 4.0, higherIsBetter = false, logScale = false, sdFloor = 1.5, core = true),
        /** Skóre spánku výrobce (0–100). */
        SLEEP_SCORE(pointsPerSd = 2.0, higherIsBetter = true, logScale = false, sdFloor = 4.0, core = false),
        /** Denní maximum Body Battery (obvykle ranní nabití po spánku). */
        BODY_BATTERY_PEAK(pointsPerSd = 2.0, higherIsBetter = true, logScale = false, sdFloor = 5.0, core = false),
    }

    /** Dnešní hodnota a denní hodnoty předchozích dní okna (bez dneška, na pořadí nezáleží). */
    data class Daily(val today: Double?, val history: List<Double>)

    data class Inputs(val signals: Map<Signal, Daily>) {
        companion object {
            val NONE = Inputs(emptyMap())
        }
    }

    /** Slovní stupeň vůči vlastnímu běžnému stavu; platí pro celé skóre i pro jednotlivý vstup. */
    enum class Verdict { ABOVE, USUAL, BELOW, FAR_BELOW }

    /**
     * Příspěvek jednoho vstupu. [deviationSd] je oříznutá odchylka ve směru „lépe“ (u klidového tepu je kladná, když je
     * tep nižší než obvykle), [points] její váha ve skóre a [verdict] stupeň odvozený z téže odchylky, takže vstup,
     * který skóre snížil, nikdy nevyjde jako dobrý.
     */
    data class Term(
        val signal: Signal,
        val today: Double,
        /** Obvyklá hodnota pro text (medián, stejně jako jinde na Dnes). Skóre se počítá z průměru, viz [deviationSd]. */
        val usual: Double,
        val baselineDays: Int,
        val deviationSd: Double,
        val points: Double,
        val verdict: Verdict,
    )

    data class Result(
        /** 1–99, nebo `null`, když chybí základna nebo dnešní hodnota HRV i klidového tepu. */
        val score: Int?,
        val verdict: Verdict?,
        val terms: List<Term>,
        /** Kolik dní základny už je (lepší z HRV a klidového tepu); pro text „sbírá se základna n/14“. */
        val coreBaselineDays: Int,
        /** Je dnes k dispozici HRV nebo klidový tep? */
        val coreToday: Boolean,
    ) {
        val collectingBaseline: Boolean get() = score == null && coreToday && coreBaselineDays < MIN_BASELINE

        /** Skóre je pod běžným stavem; karta „Váš den“ pak nesmí tvrdit, že je všechno jako obvykle. */
        val lowered: Boolean get() = verdict == Verdict.BELOW || verdict == Verdict.FAR_BELOW
    }

    fun evaluate(inputs: Inputs): Result {
        val terms = Signal.entries.mapNotNull { s -> inputs.signals[s]?.let { term(s, it) } }
        val core = Signal.entries.filter { it.core }.mapNotNull { s -> inputs.signals[s]?.let { s to it } }
        val withToday = core.filter { (s, d) -> d.today?.let { valid(s, it) } == true }
        val coreBaselineDays = withToday.ifEmpty { core }.maxOfOrNull { (s, d) -> usable(s, d.history).size } ?: 0
        if (terms.none { it.signal.core }) return Result(null, null, emptyList(), coreBaselineDays, withToday.isNotEmpty())
        val score = (NEUTRAL_SCORE + terms.sumOf { it.points }).roundToInt().coerceIn(MIN_SCORE, MAX_SCORE)
        val verdict = when {
            score >= ABOVE_FROM -> Verdict.ABOVE
            score >= USUAL_FROM -> Verdict.USUAL
            score >= BELOW_FROM -> Verdict.BELOW
            else -> Verdict.FAR_BELOW
        }
        return Result(score, verdict, terms, coreBaselineDays, coreToday = true)
    }

    private fun valid(signal: Signal, v: Double) = v.isFinite() && (!signal.logScale || v > 0.0)

    private fun usable(signal: Signal, history: List<Double>) = history.filter { valid(signal, it) }

    private fun term(signal: Signal, daily: Daily): Term? {
        val today = daily.today?.takeIf { valid(signal, it) }
        val history = usable(signal, daily.history)
        return if (today == null || history.size < MIN_BASELINE) null else term(signal, today, history)
    }

    private fun term(signal: Signal, today: Double, history: List<Double>): Term {
        val scaled = if (signal.logScale) history.map { ln(it) } else history
        val mean = scaled.average()
        val median = Baseline.percentile(scaled.sorted(), 0.5)
        val sd = sqrt(scaled.sumOf { (it - mean) * (it - mean) } / (scaled.size - 1))
        val z = ((if (signal.logScale) ln(today) else today) - mean) / maxOf(sd, signal.sdFloor)
        val towardBetter = (if (signal.higherIsBetter) z else -z).coerceIn(-Z_CAP, Z_CAP)
        val verdict = when {
            towardBetter >= CLEAR_DEVIATION_SD -> Verdict.ABOVE
            towardBetter > -CLEAR_DEVIATION_SD -> Verdict.USUAL
            towardBetter > -Z_CAP -> Verdict.BELOW
            else -> Verdict.FAR_BELOW
        }
        return Term(
            signal = signal,
            today = today,
            usual = if (signal.logScale) exp(median) else median,
            baselineDays = history.size,
            deviationSd = towardBetter,
            points = signal.pointsPerSd * towardBetter,
            verdict = verdict,
        )
    }
}
