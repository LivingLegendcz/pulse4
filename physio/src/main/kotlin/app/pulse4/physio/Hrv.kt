package app.pulse4.physio

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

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
    /** Podíl vyřazených a chybějících intervalů 0..1: (vyřazené + chybějící) / (doručené + chybějící). */
    val artifactRatio: Double,
    /** Údery, které v záznamu chybí (výpadek kontaktu nebo přenosu); do [totalBeats] se nepočítají. */
    val missingBeats: Int = 0,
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
     * [missingBeats] je odhad úderů, které se kvůli výpadkům do [rrMs] vůbec nedostaly; započítají se
     * do [HrvMetrics.artifactRatio], aby záznam s dírami nevypadal jako bezchybný.
     */
    fun compute(
        rrMs: List<Double>,
        filter: RrArtifactFilter = RrArtifactFilter(),
        breakBefore: Set<Int> = emptySet(),
        missingBeats: Int = 0,
    ): HrvMetrics? {
        require(missingBeats >= 0) { "Počet chybějících úderů nesmí být záporný" }
        val ok = filter.classify(rrMs, breakBefore)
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
            artifactRatio = 1.0 - accepted.size.toDouble() / (rrMs.size + missingBeats),
            missingBeats = missingBeats,
        )
    }
}
