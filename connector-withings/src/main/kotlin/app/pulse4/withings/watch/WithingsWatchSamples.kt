package app.pulse4.withings.watch

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable

/** Řady, které hodinky vedou; z [MOTION] jsou kroky, vzdálenost i fáze spánku. */
@Serializable
enum class WatchSeries(internal val cmd: Int, internal val type: Int? = null) {
    MOTION(WppCmd.MOTION_GET),
    HEART_RATE(WppCmd.HEART_GET),
    SPO2(WppCmd.SERIES_GET, WppSeries.SPO2),
    TEMPERATURE(WppCmd.SERIES_GET, WppSeries.TEMPERATURE),
    HRV(WppCmd.SERIES_GET, WppSeries.HRV),
    RESPIRATION(WppCmd.SERIES_GET, WppSeries.RESPIRATION),
}

/** [value] je naměřená hodnota řady; u [WatchSeries.MOTION] počet kroků. [sleep] = fáze 0 vzhůru, 1 lehký, 2 hluboký, 3 REM. */
@Serializable
data class WatchSample(val atSec: Long, val seconds: Int = 60, val value: Double? = null, val distanceM: Double? = null, val sleep: Int? = null)

/**
 * Surové záznamy z hodinek za poslední dny. Denní součty a noci se počítají vždy z celých dnů, takže stačí z hodinek
 * číst jen přírůstky a uložené hodnoty se přitom nerozpadnou.
 *
 * @property fromSec odkdy jsou záznamy úplné; první celý den začíná [LEAD_S] poté.
 * @property wideAtSec kdy se naposledy četlo s dlouhým překryvem ([WIDE_OVERLAP_S]).
 */
@Serializable
data class WithingsWatchSamples(
    val fromSec: Long,
    val series: Map<WatchSeries, List<WatchSample>> = emptyMap(),
    val wideAtSec: Long = 0,
) {
    fun of(s: WatchSeries): List<WatchSample> = series[s].orEmpty()

    /** Odkud řadu číst. Poslední záznam ještě nemusel být celý a fáze spánku mohou hodinky dopočítat zpětně. */
    internal fun since(s: WatchSeries, wide: Boolean): Long {
        val last = of(s).lastOrNull()?.atSec ?: return fromSec
        val overlap = if (s != WatchSeries.MOTION) 0 else if (wide) WIDE_OVERLAP_S else OVERLAP_S
        return maxOf(fromSec, last - overlap)
    }

    /** Přečtený úsek nahradí dosavadní záznamy od [since]; prázdná odpověď nic nemaže. */
    internal fun with(s: WatchSeries, since: Long, read: List<WatchSample>): WithingsWatchSamples {
        val fresh = read.filter { it.atSec >= since }
        if (fresh.isEmpty()) return this
        return copy(series = series + (s to (of(s).filter { it.atSec < since } + fresh).distinctBy { it.atSec }.sortedBy { it.atSec }))
    }

    /** Zapomene záznamy před [sec]; hodnoty uložené z nich v aplikaci zůstávají. */
    fun keepFrom(sec: Long): WithingsWatchSamples =
        if (sec <= fromSec) this else copy(fromSec = sec, series = series.mapValues { (_, list) -> list.filter { it.atSec >= sec } })

    companion object {
        /** Noc začíná večer předtím, proto se před první celý den přidává půl dne. */
        const val LEAD_S = 12 * 3600L
        internal const val OVERLAP_S = 3600L
        internal const val WIDE_OVERLAP_S = 12 * 3600L
        internal const val WIDE_EVERY_S = 3 * 3600L
    }
}

/** Čte řady z přihlášených hodinek. Nic v nich nemaže ani nenastavuje, aplikace Withings dostane totéž co dřív. */
object WithingsWatchReader {
    /** Výsledek čtení; [failed] jsou řady, které hodinky nevydaly (starší model je nemusí mít). */
    class Result(val samples: WithingsWatchSamples, val failed: Set<WatchSeries>)

    suspend fun read(session: WppSession, before: WithingsWatchSamples, nowMs: Long): Result {
        val nowSec = TimeUnit.MILLISECONDS.toSeconds(nowMs)
        val wide = nowSec - before.wideAtSec !in 0 until WithingsWatchSamples.WIDE_EVERY_S
        var samples = if (wide) before.copy(wideAtSec = nowSec) else before
        val failed = LinkedHashSet<WatchSeries>()
        for (s in WatchSeries.entries) {
            val since = before.since(s, wide)
            try {
                // Hodinky s posunutým časem nesmí zapsat záznam do budoucna: další čtení by začínalo až za ním.
                samples = samples.with(s, since, fetch(session, s, since).filter { it.atSec <= nowSec + CLOCK_TOLERANCE_S })
            } catch (e: WppRejectedException) {
                if (s == WatchSeries.MOTION) throw e
                failed += s
            }
        }
        return Result(samples, failed)
    }

    private suspend fun fetch(session: WppSession, s: WatchSeries, sinceSec: Long): List<WatchSample> {
        val get = WppItem(WppObj.GET_SINCE, ByteBuffer.allocate(GET_SIZE).putInt(sinceSec.toInt()).putShort(0).array())
        val kind = s.type?.let { WppItem(WppObj.SERIES_TYPE, ByteBuffer.allocate(Int.SIZE_BYTES).putInt(it).array()) }
            ?: WppItem(WppObj.VERSION, byteArrayOf(MOTION_VERSION)).takeIf { s == WatchSeries.MOTION }
        return session.requestAll(s.cmd, *listOfNotNull(get, kind).toTypedArray()).flatMap { decode(s, it) }
    }

    /** Záznam začíná hlavičkou s časem, hodnoty za ní patří k němu. */
    internal fun decode(s: WatchSeries, frame: WppFrame): List<WatchSample> {
        val out = ArrayList<WatchSample>()
        for (item in frame.items) {
            val b = item.read()
            try {
                if (item.type == WppObj.RECORD_HEAD) out += WatchSample(b.u32()) else if (out.isNotEmpty()) out[out.lastIndex] = add(s, out.last(), item.type, b)
            } catch (@Suppress("SwallowedException") e: BufferUnderflowException) {
                continue // kratší položka, než jakou známe: jiný model hodinek ji může mít jinak
            }
        }
        return out.filter { it.value != null || it.sleep != null }
    }

    private fun add(s: WatchSeries, r: WatchSample, type: Int, b: ByteBuffer): WatchSample = when (type) {
        WppObj.DURATION -> b.u16().let { if (it > 0) r.copy(seconds = it) else r }
        WppObj.MOVEMENT -> r.copy(value = b.u16().toDouble(), distanceM = b.u32() / CM_PER_M)
        WppObj.SLEEP -> r.copy(sleep = b.u16())
        WppObj.ACTIVITY_TYPE -> if (b.u16() == ASLEEP_KIND) r.copy(sleep = b.u16()) else r
        else -> (if (type == VALUE_ITEM[s]) measured(s, b) else null)?.let { r.copy(value = it) } ?: r
    }

    private fun measured(s: WatchSeries, b: ByteBuffer): Double? = when (s) {
        WatchSeries.HEART_RATE -> b.u8().toDouble()
        WatchSeries.SPO2 -> (b.u16() / SPO2_SCALE).takeIf { b.u16(); b.u16() == 0 }
        WatchSeries.TEMPERATURE -> { b.u8(); val kind = b.u8(); (b.int / TEMPERATURE_SCALE).takeIf { kind != BASELINE } }
        WatchSeries.HRV -> { b.u8(); b.u16(); b.u16().toDouble() } // za SDNN následuje RMSSD, stejná míra jako u ostatních zdrojů
        WatchSeries.RESPIRATION -> b.u16().toDouble()
        WatchSeries.MOTION -> null
    }?.takeIf { it > 0 }

    private val VALUE_ITEM = mapOf(
        WatchSeries.HEART_RATE to WppObj.HEART_RATE, WatchSeries.SPO2 to WppObj.SPO2, WatchSeries.TEMPERATURE to WppObj.TEMPERATURE,
        WatchSeries.HRV to WppObj.HRV, WatchSeries.RESPIRATION to WppObj.RESPIRATION,
    )
    private const val GET_SIZE = 6
    private const val MOTION_VERSION: Byte = 3
    private const val CLOCK_TOLERANCE_S = 300L
    private const val CM_PER_M = 100.0
    private const val SPO2_SCALE = 10.0
    private const val TEMPERATURE_SCALE = 1000.0

    /** Druh záznamu teploty, který není měřením, ale základem pro srovnání. */
    private const val BASELINE = 5

    /** Druh činnosti „spánek“; stejné číslo používá i účet Withings. */
    private const val ASLEEP_KIND = 37
}
