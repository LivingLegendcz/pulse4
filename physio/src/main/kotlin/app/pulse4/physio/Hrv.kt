package app.pulse4.physio

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Filtrace artefaktů v řadě RR intervalů (vynechané nebo falešně detekované údery,
 * extrasystoly, pohyb). Postup je záměrně jednoduchý a deterministický:
 * 1. fyziologický rozsah [minRrMs, maxRrMs] (výchozí 300–2000 ms, tj. 30–200 bpm),
 * 2. odchylka od mediánu okolních intervalů (okno ±[halfWindow]) větší než [maxRelativeDeviation].
 * Interval se jen označí; RMSSD pak používá výhradně dvojice sousedních platných intervalů,
 * takže se přes vyřazený úder nepočítá žádný rozdíl (žádná interpolace).
 */
class RrArtifactFilter(
    private val minRrMs: Double = 300.0,
    private val maxRrMs: Double = 2000.0,
    private val maxRelativeDeviation: Double = 0.20,
    private val halfWindow: Int = 5,
    private val minNeighbours: Int = 3,
) {
    init {
        require(minRrMs > 0 && maxRrMs > minRrMs) { "Neplatný rozsah RR" }
        require(maxRelativeDeviation > 0) { "Práh odchylky musí být kladný" }
        require(halfWindow >= 1 && minNeighbours >= 1) { "Okno musí mít aspoň jednoho souseda" }
    }

    /** `true` = interval je platný (normal-to-normal), `false` = artefakt. */
    fun classify(rrMs: List<Double>): BooleanArray {
        val inRange = BooleanArray(rrMs.size) { rrMs[it].isFinite() && rrMs[it] in minRrMs..maxRrMs }
        return BooleanArray(rrMs.size) { i ->
            if (!inRange[i]) return@BooleanArray false
            val from = maxOf(0, i - halfWindow)
            val to = minOf(rrMs.lastIndex, i + halfWindow)
            val neighbours = (from..to).filter { it != i && inRange[it] }.map { rrMs[it] }
            if (neighbours.size < minNeighbours) return@BooleanArray true
            val ref = median(neighbours)
            abs(rrMs[i] - ref) / ref <= maxRelativeDeviation
        }
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2.0
    }
}

/** Ukazatele krátkodobé HRV z jedné řady RR intervalů. */
data class HrvMetrics(
    /** Root mean square of successive differences (ms), jen ze sousedních platných dvojic. */
    val rmssdMs: Double,
    /** Přirozený logaritmus RMSSD, běžná škála pro ranní trend. */
    val lnRmssd: Double,
    /** Směrodatná odchylka platných intervalů (ms). */
    val sdnnMs: Double,
    val meanRrMs: Double,
    val meanHrBpm: Double,
    val totalBeats: Int,
    val acceptedBeats: Int,
    /** Podíl sousedních platných dvojic s rozdílem nad 50 ms (0..1). */
    val pnn50: Double,
    /** Počet rozdílů použitých pro RMSSD. */
    val pairCount: Int,
    /** Podíl vyřazených intervalů 0..1. */
    val artifactRatio: Double,
)

object HrvCalculator {
    private const val MIN_BEATS = 3
    private const val MIN_PAIRS = 2
    private const val MS_PER_MINUTE = 60_000.0
    private const val NN50_MS = 50.0

    /**
     * Vrací `null`, pokud po filtraci nezbyly aspoň dvě sousední platné dvojice.
     * [breakBefore] označuje indexy, před kterými došlo k výpadku signálu (např. ztráta kontaktu senzoru),
     * takže se přes takovou mezeru nepočítá rozdíl `rrMs[i] - rrMs[i - 1]`.
     */
    fun compute(
        rrMs: List<Double>,
        filter: RrArtifactFilter = RrArtifactFilter(),
        breakBefore: Set<Int> = emptySet(),
    ): HrvMetrics? {
        val ok = filter.classify(rrMs)
        val accepted = rrMs.filterIndexed { i, _ -> ok[i] }
        var sumSq = 0.0
        var pairs = 0
        var over50 = 0
        for (i in 1 until rrMs.size) {
            if (ok[i] && ok[i - 1] && i !in breakBefore) {
                val d = rrMs[i] - rrMs[i - 1]
                sumSq += d * d
                pairs++
                if (abs(d) > NN50_MS) over50++
            }
        }
        if (pairs < MIN_PAIRS || accepted.size < MIN_BEATS) return null
        val rmssd = sqrt(sumSq / pairs)
        val mean = accepted.average()
        val sdnn = sqrt(accepted.sumOf { (it - mean) * (it - mean) } / (accepted.size - 1))
        return HrvMetrics(
            rmssdMs = rmssd,
            lnRmssd = if (rmssd > 0) ln(rmssd) else 0.0,
            sdnnMs = sdnn,
            meanRrMs = mean,
            meanHrBpm = MS_PER_MINUTE / mean,
            totalBeats = rrMs.size,
            acceptedBeats = accepted.size,
            pnn50 = over50.toDouble() / pairs,
            pairCount = pairs,
            artifactRatio = 1.0 - accepted.size.toDouble() / rrMs.size,
        )
    }
}
