package app.pulse4.physio

import kotlin.math.roundToInt

/** Odkud je maximální tep, ze kterého se počítají náhradní tepové zóny. */
enum class HrMaxSource {
    /** Uživatel ho zadal v Nastavení (změřený nebo z hodinek). */
    USER,

    /** Odhad podle věku (Tanaka 2001); jen když uživatel nic nezadal a datum narození je známé. */
    AGE_ESTIMATE,
}

data class HrMaxReference(val bpm: Int, val source: HrMaxSource)

/**
 * Osobní maximální tep pro náhradní zóny (F-06, H1-15). Maximum samotné aktivity referencí není: jedna rychlá
 * minuta by z celé lehké hodiny udělala závod. Bez zadané hodnoty a bez věku se zóny nepočítají vůbec.
 */
object HrMax {
    /** Rozsah, který dává smysl zadat; mimo něj jde o překlep (například 1860 místo 186). */
    const val MIN_BPM = 100
    const val MAX_BPM = 230
    private const val MIN_AGE = 10
    private const val MAX_AGE = 100
    private const val TANAKA_INTERCEPT = 208.0
    private const val TANAKA_SLOPE = 0.7

    sealed interface Input {
        /** Pole je prázdné: zadaná hodnota se smaže a platí odhad podle věku (pokud je). */
        data object Cleared : Input
        data class Valid(val bpm: Int) : Input
        data object NotANumber : Input
        data object OutOfRange : Input
    }

    fun parse(text: String): Input {
        val trimmed = text.trim()
        val bpm = trimmed.toIntOrNull()
        return when {
            trimmed.isEmpty() -> Input.Cleared
            bpm == null -> Input.NotANumber
            bpm in MIN_BPM..MAX_BPM -> Input.Valid(bpm)
            else -> Input.OutOfRange
        }
    }

    /** Tanaka, Monahan & Seals (2001): 208 − 0,7 × věk. Jen odhad s rozptylem kolem ±10 tepů/min. */
    fun ageEstimate(ageYears: Int): Int? =
        ageYears.takeIf { it in MIN_AGE..MAX_AGE }?.let { (TANAKA_INTERCEPT - TANAKA_SLOPE * it).roundToInt() }

    /** Zadaná hodnota má přednost; jinak odhad podle věku; jinak `null` (zóny se nepočítají). */
    fun reference(userBpm: Int?, ageYears: Int?): HrMaxReference? =
        userBpm?.takeIf { it in MIN_BPM..MAX_BPM }?.let { HrMaxReference(it, HrMaxSource.USER) }
            ?: ageYears?.let(::ageEstimate)?.let { HrMaxReference(it, HrMaxSource.AGE_ESTIMATE) }
}

/**
 * Pět tepových zón jako procento maximálního tepu: Z1 50–60 %, Z2 60–70 %, Z3 70–80 %, Z4 80–90 %, Z5 nad 90 %.
 * Stejné hranice používá karta zón aktivity i barvy trasy na mapě, aby obě ukazovaly totéž.
 */
object HrZones {
    const val COUNT = 5
    private val LOWER_PERCENT = listOf(50, 60, 70, 80, 90)
    private const val PERCENT = 100.0

    /** Mezera mezi vzorky, přes kterou se čas nepočítá (pauza, výpadek pásu). */
    const val DEFAULT_MAX_GAP_MS = 15_000L

    /** Spodní hranice Z1–Z5 v tepech za minutu. */
    fun lowerBoundsBpm(hrMax: Int): List<Int> = LOWER_PERCENT.map { (hrMax * it / PERCENT).roundToInt() }

    /** Index zóny 0–4, `null` pod spodní hranicí Z1 (taková doba se do žádné zóny nepočítá). */
    fun zoneIndex(heartRate: Double, lowerBounds: List<Int>): Int? =
        lowerBounds.indexOfLast { heartRate >= it }.takeIf { it >= 0 }

    /**
     * Čas v zónách (sekundy Z1–Z5) z řady vzorků `(čas ms, tep)`: každý vzorek platí do následujícího, mezera delší
     * než [maxGapMs] se nepočítá. Prázdný seznam, když v žádné zóně nic není.
     */
    fun timeInZones(samples: List<Pair<Long, Double>>, lowerBounds: List<Int>, maxGapMs: Long = DEFAULT_MAX_GAP_MS): List<Double> {
        val sorted = samples.filter { it.second.isFinite() && it.second > 0.0 }.sortedBy { it.first }
        val seconds = DoubleArray(COUNT)
        for (i in 0 until sorted.size - 1) {
            val dtMs = sorted[i + 1].first - sorted[i].first
            if (dtMs <= 0 || dtMs > maxGapMs) continue
            zoneIndex(sorted[i].second, lowerBounds)?.let { seconds[it] += dtMs / MS_PER_S }
        }
        return seconds.toList().takeIf { z -> z.any { it > 0.0 } }.orEmpty()
    }

    private const val MS_PER_S = 1000.0
}
