package app.pulse4.physio

import app.pulse4.domain.Quality
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hodnocení poklesu tepu jen proti vlastní historii. Pokles závisí hlavně na tom, z jakého tepu se klesá, proto se
 * srovnává s poklesy stejného původu a podobného tepu na konci zátěže.
 *
 * Jeden výsledek kolísá hodně i beze změny kondice: při opakování stejného testu během roku vyšla mez shody kolem
 * ±17 tepů za minutu (Mellis, Ingle a Carroll 2014). Obvyklé rozmezí proto nikdy není užší než ±[MIN_SPREAD] a změnu
 * kondice ukazuje až [trend] z několika měření.
 */
object HrRecoveryTrend {
    enum class Status { COLLECTING, SLOWER, USUAL, FASTER }

    /** [similar] je počet starších srovnatelných měření; [usual] chybí, dokud jich není [MIN_SIMILAR]. */
    data class Evaluation(val status: Status, val similar: Int, val usual: IntRange? = null)

    enum class Direction { RISING, STEADY, FALLING }
    data class Trend(val direction: Direction, val recent: Int, val before: Int)

    const val MIN_SIMILAR = 4
    const val MIN_RECENT = 3
    const val RECENT_DAYS = 42
    const val HISTORY_DAYS = 365
    const val SIMILAR_BPM = 12
    const val LOW_DROP = 12
    private const val LOW_START_OF_MAX = 0.85
    private const val MIN_SPREAD = 6.0
    private const val CHANGE = 5
    private const val MAD_TO_SD = 1.4826
    private const val DAY_MS = 86_400_000L

    private fun comparable(all: List<HrRecovery>, source: RecoverySource, startBpm: Double, fromMs: Long, toMs: Long) =
        all.filter { it.source == source && it.quality != Quality.SUSPECT && it.atMs in fromMs until toMs && abs(it.startBpm - startBpm) <= SIMILAR_BPM }

    fun evaluate(r: HrRecovery, all: List<HrRecovery>): Evaluation {
        val similar = comparable(all, r.source, r.startBpm.toDouble(), r.atMs - HISTORY_DAYS * DAY_MS, r.atMs).map { it.drop }
        if (similar.size < MIN_SIMILAR) return Evaluation(Status.COLLECTING, similar.size)
        val mid = similar.median()
        val spread = maxOf(MIN_SPREAD, MAD_TO_SD * similar.map { abs(it - mid) }.median())
        val usual = (mid - spread).roundToInt().coerceAtLeast(0)..(mid + spread).roundToInt()
        val status = when {
            r.drop < usual.first -> Status.SLOWER
            r.drop > usual.last -> Status.FASTER
            else -> Status.USUAL
        }
        return Evaluation(status, similar.size, usual)
    }

    /** Jak tep klesá obvykle: střed starších srovnatelných měření posunutý na tep, ze kterého klesal v [r]. */
    fun usualCurve(r: HrRecovery, all: List<HrRecovery>): List<Int?> {
        val similar = comparable(all, r.source, r.startBpm.toDouble(), r.atMs - HISTORY_DAYS * DAY_MS, r.atMs).filter { it.curve.size == r.curve.size }
        return r.curve.indices.map { i -> similar.mapNotNull { s -> s.curve[i]?.let { s.startBpm - it } }.takeIf { it.size >= MIN_SIMILAR }?.let { r.startBpm - it.median().roundToInt() } }
    }

    /** Posledních [RECENT_DAYS] dní proti době před nimi, jen po podobně náročné zátěži; `null`, dokud není z čeho. */
    @Suppress("ReturnCount") // jedna podmínka na řádek se čte líp než vnořené větve
    fun trend(all: List<HrRecovery>, source: RecoverySource, nowMs: Long): Trend? {
        val edge = nowMs - RECENT_DAYS * DAY_MS
        val latest = all.filter { it.source == source && it.atMs in edge..nowMs }
        if (latest.size < MIN_RECENT) return null
        val level = latest.map { it.startBpm }.median()
        val recent = comparable(all, source, level, edge, nowMs + 1).map { it.drop }
        val before = comparable(all, source, level, nowMs - HISTORY_DAYS * DAY_MS, edge).map { it.drop }
        if (recent.size < MIN_RECENT || before.size < MIN_SIMILAR) return null
        val now = recent.median().roundToInt()
        val then = before.median().roundToInt()
        return Trend(if (now - then >= CHANGE) Direction.RISING else if (then - now >= CHANGE) Direction.FALLING else Direction.STEADY, now, then)
    }

    /**
     * Poslední tři poklesy po opravdu náročné zátěži (aspoň 85 % maximálního tepu) byly nejvýš [LOW_DROP] za minutu.
     * Tuto mez používají studie zátěžových testů (Cole 1999); jednou to nic neznamená, opakovaně stojí za dotaz lékaři.
     */
    fun repeatedlyLow(all: List<HrRecovery>, hrMax: Int?): Boolean {
        if (hrMax == null) return false
        val hard = all.filter { it.source == RecoverySource.TEST && it.quality == Quality.OK && it.startBpm >= hrMax * LOW_START_OF_MAX }
            .sortedByDescending { it.atMs }.take(MIN_RECENT)
        return hard.size == MIN_RECENT && hard.all { it.drop <= LOW_DROP }
    }
}
