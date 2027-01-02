@file:Suppress("MagicNumber") // rozložení bajtů je dané protokolem (viz docs/suunto-ble.md)

package app.pulse4.suunto.ble

import kotlin.math.roundToInt

/** Deset minut dne: kroky, energie z pohybu a tep, když ho hodinky v té době měřily. */
data class SuuntoBlock(val timeMs: Long, val steps: Int, val activeKcal: Double, val heartRate: Int?)

/** Zdroje (Resources): kolik sil podle hodinek zbývá, v procentech po půl hodině. */
data class SuuntoResources(val timeMs: Long, val percent: Int)

enum class SuuntoStage { AWAKE, REM, LIGHT, DEEP }

data class SuuntoSleepStage(val stage: SuuntoStage, val startMs: Long, val endMs: Long)

/** Úsek spánku. Starší hodinky dělí noc po každém probuzení a fáze neznají, jen celkovou dobu hlubokého spánku. */
data class SuuntoSleep(
    val startMs: Long,
    val endMs: Long,
    val asleepS: Int,
    val deepS: Int?,
    val lightS: Int?,
    val remS: Int?,
    val qualityPercent: Int?,
    val minHeartRate: Int?,
    val avgHeartRate: Int?,
    val hrvMs: Int?,
    val maxSpo2Percent: Int?,
    val nap: Boolean,
    val stages: List<SuuntoSleepStage>,
)

/**
 * Denní řady. Záznamům předchází hlavička, jejíž stavbu nikdo nepopsal, proto se začátek hledá podle pravidelného
 * odstupu časů dvou sousedních záznamů. Za skutečnými záznamy bývají prázdná nebo stará místa; čtení končí tam, kde
 * čas přestane růst.
 */
internal object SuuntoSeries {
    private const val EARLIEST_MS = 1_500_000_000_000L // rok 2017
    private const val AHEAD_MS = 24 * 3_600_000L
    private const val BLOCK_MS = 600_000L
    private const val JITTER_MS = 5_000L
    private const val BLOCK_SIZE = 40
    private const val RESOURCE_SIZE = 8
    private const val RESOURCE_MS = 1_800_000L

    /** Vrací bloky a čas posledního z nich přesně podle hodinek; od něj se žádá o další. */
    fun blocks(body: ByteArray, nowMs: Long): Pair<List<SuuntoBlock>, Long?> {
        val records = records(body, BLOCK_SIZE, BLOCK_MS, nowMs) { u64(body, it + 8) }
        val blocks = records.map { (at, time) ->
            // Bez měření zůstává na místě tepu stará hodnota, platí jen s příznakem.
            val measured = u8(body, at + 16) != 0
            val joules = f32(body, at).takeIf { it.isFinite() && it > 0 } ?: 0f
            SuuntoBlock(
                timeMs = (time + BLOCK_MS / 2) / BLOCK_MS * BLOCK_MS,
                steps = u16(body, at + 4),
                activeKcal = joules / JOULES_PER_KCAL,
                heartRate = u8(body, at + 17).takeIf { measured && it in 25..250 },
            )
        }
        return blocks to records.lastOrNull()?.second
    }

    fun resources(body: ByteArray, nowMs: Long): List<SuuntoResources> =
        records(body, RESOURCE_SIZE, RESOURCE_MS, nowMs) { u32(body, it) * 1000 }
            .map { (at, time) -> SuuntoResources(time, u8(body, at + 4)) }
            .takeWhile { it.percent <= 100 }

    private fun records(body: ByteArray, size: Int, stepMs: Long, nowMs: Long, time: (Int) -> Long): List<Pair<Int, Long>> {
        val valid = EARLIEST_MS..nowMs + AHEAD_MS
        val last = body.size - size
        val start = (0..last - size).firstOrNull {
            val first = time(it)
            first in valid && time(it + size) - first in stepMs - JITTER_MS..stepMs + JITTER_MS
        } ?: (0..last).firstOrNull { (body.size - it) % size == 0 && time(it) in valid } ?: return emptyList()
        // Před prvním pravidelným odstupem může být ještě starší záznam (hodinky byly vypnuté).
        var at = start
        while (at >= size && time(at - size) in EARLIEST_MS until time(at)) at -= size
        val out = ArrayList<Pair<Int, Long>>()
        while (at <= last) {
            val t = time(at)
            if (t !in valid || out.isNotEmpty() && t <= out.last().second) break
            out += at to t
            at += size
        }
        return out
    }
}

/** Soubor se spánkem. Čísla bloků jsou pevná, tabulku k nim hodinky neposílají. */
internal object SuuntoSleepFile {
    private const val MAGIC = "SBEM0102"
    private const val MARK = 1
    private const val START = 2
    private const val DURATION = 3
    private const val QUALITY = 5
    private const val DEEP = 6
    private const val MIN_HEART = 7
    private const val AVG_HEART = 8
    private const val LIGHT = 9
    private const val ENTRY = 14
    private const val SPO2 = 15
    private const val HRV = 17
    private const val NAP = 20
    private const val REM = 21
    private const val STAGE = 25
    private const val STAGE_START = 26
    private const val STAGE_DURATION = 27

    private val STAGES = listOf(SuuntoStage.AWAKE, SuuntoStage.REM, SuuntoStage.LIGHT, SuuntoStage.DEEP)
    private const val LONGEST_S = 24 * 3600

    private class Entry(val startMs: Long) {
        val numbers = HashMap<Int, Double>()
    }

    fun read(file: ByteArray): List<SuuntoSleep> {
        val entries = ArrayList<Entry>()
        val stages = ArrayList<SuuntoSleepStage>()
        var stage: SuuntoStage? = null
        var stageStart = 0L
        val ends = ArrayList<Long>()
        for (chunk in sbemChunks(file, MAGIC, strict = false)) {
            val number = number(chunk) ?: continue
            when (chunk.id) {
                ENTRY -> entries += Entry(number.toLong() / 1000)
                MARK -> if (number == 1.0) entries.lastOrNull()?.let { ends += it.startMs }
                STAGE -> stage = STAGES.getOrNull(number.toInt())
                STAGE_START -> stageStart = number.toLong() / 1000
                STAGE_DURATION -> {
                    stage?.let { stages += SuuntoSleepStage(it, stageStart, stageStart + number.toLong() * 1000) }
                    stage = null
                }
                else -> entries.lastOrNull()?.numbers?.put(chunk.id, number)
            }
        }
        // Stejný začátek znamená přepočítanou noc, platí poslední.
        return entries.mapNotNull { sleep(it, stages, ends) }.associateBy { it.startMs }.values.sortedBy { it.startMs }
    }

    @Suppress("CyclomaticComplexMethod") // jeden řádek na údaj o noci
    private fun sleep(entry: Entry, stages: List<SuuntoSleepStage>, ends: List<Long>): SuuntoSleep? {
        fun value(id: Int) = entry.numbers[id]?.takeIf { it.isFinite() && it > 0 }
        fun seconds(id: Int) = entry.numbers[id]?.takeIf { it.isFinite() && it >= 0 }?.roundToInt()
        fun percent(id: Int) = value(id)?.roundToInt()?.takeIf { it <= 100 }
        fun bpm(id: Int) = value(id)?.let { (it * 60).roundToInt() }?.takeIf { it in 25..250 }
        val duration = seconds(DURATION)?.takeIf { it in 1..LONGEST_S } ?: return null
        val start = value(START)?.let { it.toLong() / 1000 } ?: entry.startMs
        val computedEnd = start + duration * 1000L
        val own = stages.filter { it.startMs in start..computedEnd && it.endMs > it.startMs }.distinctBy { it.startMs }.sortedBy { it.startMs }
        // Značka konce u starších hodinek je přesnější než zaokrouhlená délka; od cizího úseku ji odliší vzdálenost.
        val end = ends.lastOrNull { it > start && it in computedEnd - MARK_SLACK_MS..computedEnd + MARK_SLACK_MS } ?: computedEnd
        val awake = own.filter { it.stage == SuuntoStage.AWAKE }.sumOf { it.endMs - it.startMs }
        val deep = seconds(DEEP)
        return SuuntoSleep(
            startMs = start,
            endMs = maxOf(end, own.maxOfOrNull { it.endMs } ?: 0L),
            asleepS = if (own.any { it.stage != SuuntoStage.AWAKE }) (own.sumOf { it.endMs - it.startMs } - awake).toInt() / 1000 else duration,
            deepS = deep,
            lightS = seconds(LIGHT),
            remS = seconds(REM),
            qualityPercent = percent(QUALITY),
            minHeartRate = bpm(MIN_HEART),
            avgHeartRate = bpm(AVG_HEART),
            hrvMs = value(HRV)?.roundToInt()?.takeIf { it < NO_VALUE },
            maxSpo2Percent = value(SPO2)?.let { if (it <= 1.0) it * 100 else it }?.roundToInt()?.takeIf { it in 50..100 },
            nap = value(NAP) != null,
            stages = own,
        )
    }

    private fun number(chunk: SbemChunk): Double? = when (chunk.value.size) {
        1 -> u8(chunk.value, 0).toDouble()
        4 -> if (chunk.id == STAGE_DURATION) u32(chunk.value, 0).toDouble() else f32(chunk.value, 0).toDouble()
        8 -> u64(chunk.value, 0).toDouble()
        else -> null
    }

    private const val NO_VALUE = 255
    private const val MARK_SLACK_MS = 90_000L
}
