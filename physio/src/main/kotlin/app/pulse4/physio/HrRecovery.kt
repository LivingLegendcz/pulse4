package app.pulse4.physio

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlin.math.roundToInt

/** Jak pokles tepu vznikl. Čísla různého původu se mezi sebou nesrovnávají: liší se doba i to, co člověk po zátěži dělal. */
@Suppress("MagicNumber") // čísla jsou přímo definicí položek
enum class RecoverySource(val afterS: Int) {
    /** Měření spuštěné v aplikaci; pokles za minutu. */
    TEST(60),
    /** Zastavení uvnitř uložené aktivity; pokles za minutu. */
    STOP(60),
    /** Hodnota, kterou si dvě minuty po skončení aktivity změřily hodinky. */
    WATCH(120),
}

/** Jeden pokles tepu. [drop] platí za [RecoverySource.afterS] od konce zátěže ([atMs]). */
data class HrRecovery(
    val atMs: Long,
    val source: RecoverySource,
    val startBpm: Int,
    val drop: Int,
    /** U měření v aplikaci navíc pokles za dvě minuty. */
    val drop120: Int? = null,
    val activityId: String? = null,
    /** Tep po [HrRecoveryRecord.CURVE_STEP_S] sekundách od [HrRecoveryRecord.CURVE_FROM_S]; chybějící místo je `null`. */
    val curve: List<Int?> = emptyList(),
    val quality: Quality = Quality.OK,
)

/** Tep v čase (ms), setříděný. Jednotlivé údery kolísají, proto hodnota místa je medián okolí. */
internal class HrTimeline(private val samples: List<Pair<Long, Int>>) {
    fun between(fromMs: Long, toMs: Long): Double? {
        var i = samples.binarySearchBy(fromMs) { it.first }.let { if (it < 0) -it - 1 else it }
        while (i > 0 && samples[i - 1].first >= fromMs) i--
        val values = ArrayList<Int>()
        while (i < samples.size && samples[i].first <= toMs) values += samples[i++].second
        return values.takeIf { it.isNotEmpty() }?.median()
    }

    fun at(ms: Long): Double? = between(ms - AROUND_MS, ms + AROUND_MS)

    /** Tep na konci zátěže: posledních pár sekund před zastavením, tep po něm ještě okamžik drží. */
    fun atStop(ms: Long): Double? = between(ms - BEFORE_STOP_MS, ms + AFTER_STOP_MS)

    fun drop(stopMs: Long, afterS: Int): Int? {
        val start = atStop(stopMs) ?: return null
        return at(stopMs + afterS * MS_PER_S)?.let { start.roundToInt() - it.roundToInt() }
    }

    /** Nejdelší mezera mezi vzorky v rozsahu, včetně jeho krajů. */
    fun longestGapMs(fromMs: Long, toMs: Long): Long {
        val inside = samples.asSequence().map { it.first }.filter { it in fromMs..toMs }
        return (sequenceOf(fromMs) + inside + sequenceOf(toMs)).zipWithNext { a, b -> b - a }.max()
    }

    companion object {
        const val AROUND_MS = 5_000L
        private const val BEFORE_STOP_MS = 8_000L
        private const val AFTER_STOP_MS = 2_000L
        const val MS_PER_S = 1000L
        val PLAUSIBLE_BPM = 30..240
    }
}

internal fun List<Number>.median(): Double {
    val sorted = map { it.toDouble() }.sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
}

/** Uložení měření do [MetricObservation] (hodnota je pokles za minutu, zbytek nese `origin`) a zpět. */
object HrRecoveryRecord {
    const val CURVE_FROM_S = -20
    const val CURVE_TO_S = 120
    const val CURVE_STEP_S = 5
    private const val PREFIX = "hr-recovery;"

    fun observation(r: HrRecovery, deviceName: String?, zoneId: String, localDate: String) = MetricObservation(
        id = ImportKey.of(Provider.BLE_HEART_RATE, MorningHrvRecord.ACCOUNT, null, listOf("hr-recovery", r.atMs.toString())),
        provider = Provider.BLE_HEART_RATE,
        accountId = MorningHrvRecord.ACCOUNT,
        externalId = null,
        type = MetricType.HR_RECOVERY,
        startUtcMs = r.atMs,
        endUtcMs = r.atMs + (if (r.drop120 == null) r.source.afterS else CURVE_TO_S) * HrTimeline.MS_PER_S,
        value = r.drop.toDouble(),
        zoneId = zoneId,
        localDate = localDate,
        quality = r.quality,
        origin = PREFIX + listOfNotNull(
            deviceName?.let(MorningHrvRecord::sanitize)?.takeIf { it.isNotBlank() }?.let { "device=$it" },
            "start=${r.startBpm}",
            r.drop120?.let { "drop120=$it" },
            "curve=" + r.curve.joinToString(",") { it?.toString().orEmpty() },
        ).joinToString(";"),
    )

    /** `null` pro smazaný nebo cizí řádek. */
    @Suppress("ReturnCount") // jedna podmínka na řádek se čte líp než vnořené větve
    fun parse(o: MetricObservation): HrRecovery? {
        if (o.type != MetricType.HR_RECOVERY || o.deleted) return null
        val fields = o.origin?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.split(';').orEmpty()
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        return HrRecovery(
            atMs = o.startUtcMs,
            source = RecoverySource.TEST,
            startBpm = fields["start"]?.toIntOrNull() ?: return null,
            drop = o.value.roundToInt(),
            drop120 = fields["drop120"]?.toIntOrNull(),
            curve = fields["curve"]?.split(',')?.map { it.toIntOrNull() }.orEmpty(),
            quality = o.quality,
        )
    }
}

/**
 * Pokles tepu z už uložené aktivity. Počítá se jen tam, kde záznam ukazuje, že se člověk opravdu zastavil a tep se
 * měřil dál. Aktivita ukončená hned po doběhu takové místo nemá a nic se z ní neodhaduje.
 */
object ActivityRecovery {
    private val SPORTS = setOf(Sport.RUNNING, Sport.CYCLING, Sport.WALKING, Sport.HIKING)
    private const val STANDING_MPS = 0.5
    private const val MAX_GAP_MS = 10_000L
    private const val MAX_SPEED_STEP_MS = 30_000L

    /** Zastavení musí trvat i o kousek déle než minutu, aby hodnota po minutě nebyla už z dalšího pohybu. */
    private const val STOP_MS = 60_000L + HrTimeline.AROUND_MS

    /** Nejnižší tep, po kterém má pokles co říct. */
    const val MIN_START_BPM = 100

    fun counts(sport: Sport): Boolean = sport in SPORTS

    /** Zastavení s nejvyšším tepem; po menší zátěži vychází pokles menší a mezi sebou by se nedaly srovnat. */
    fun ofTrack(activityId: String, sport: Sport, track: List<TrackPoint>): HrRecovery? {
        if (!counts(sport)) return null
        val beats = HrTimeline(track.mapNotNull { p -> p.heartRate?.takeIf { it in HrTimeline.PLAUSIBLE_BPM }?.let { p.tMs to it } })
        return stops(track).mapNotNull { stop ->
            val start = beats.atStop(stop)?.roundToInt()?.takeIf { it >= MIN_START_BPM } ?: return@mapNotNull null
            if (beats.longestGapMs(stop, stop + STOP_MS) > MAX_GAP_MS) return@mapNotNull null
            beats.drop(stop, RecoverySource.STOP.afterS)?.takeIf { it > 0 }?.let { HrRecovery(stop, RecoverySource.STOP, start, it, activityId = activityId) }
        }.maxByOrNull { it.startBpm }
    }

    /** Okamžiky, kdy pohyb přešel ve stání dlouhé aspoň [STOP_MS] bez přerušení záznamu. */
    private fun stops(track: List<TrackPoint>): List<Long> = buildList {
        var from: Long? = null
        var moved = false
        var last: TrackPoint? = null
        fun close(atMs: Long) {
            from?.let { if (atMs - it >= STOP_MS) add(it) }
            from = null
        }
        for (p in track) {
            val previous = last
            last = p
            if (previous == null) continue
            val speed = speed(previous, p)
            when {
                speed == null || p.tMs - previous.tMs > MAX_SPEED_STEP_MS -> close(previous.tMs)
                speed >= STANDING_MPS -> { close(previous.tMs); moved = true }
                from == null && moved -> { from = previous.tMs; moved = false }
            }
        }
        last?.let { close(it.tMs) }
    }

    @Suppress("ReturnCount") // jedna podmínka na řádek se čte líp než vnořené větve
    private fun speed(a: TrackPoint, b: TrackPoint): Double? {
        b.speedMps?.let { return it }
        val from = a.distanceM ?: return null
        val to = b.distanceM ?: return null
        return (b.tMs - a.tMs).takeIf { it > 0 }?.let { (to - from) * HrTimeline.MS_PER_S / it }
    }

    private const val WATCH_FROM_MS = 60_000L
    private const val WATCH_TO_MS = 300_000L
    private const val END_MS = 20_000L

    /**
     * Hodnota hodinek: [bpm] je tep asi dvě minuty po zastavení, zapsaný v čase [measuredAtMs]. Co ve skutečnosti
     * číslo znamená, veřejný popis souboru neříká. Kdyby to byl rovnou pokles, vyšlo by pod polovinou tepu na konci
     * zátěže, a takové se zahodí.
     */
    @Suppress("ReturnCount") // jedna podmínka na řádek se čte líp než vnořené větve
    fun ofWatch(activityId: String, endBpm: List<Pair<Long, Int>>, measuredAtMs: Long, bpm: Int): HrRecovery? {
        val stop = endBpm.lastOrNull { it.first <= measuredAtMs }?.first?.takeIf { measuredAtMs - it <= WATCH_TO_MS } ?: return null
        val start = HrTimeline(endBpm).between(stop - END_MS, stop)?.roundToInt()?.takeIf { it >= MIN_START_BPM } ?: return null
        if (measuredAtMs - stop < WATCH_FROM_MS || bpm * 2 < start || bpm >= start) return null
        return HrRecovery(stop, RecoverySource.WATCH, start, start - bpm, activityId = activityId)
    }
}
