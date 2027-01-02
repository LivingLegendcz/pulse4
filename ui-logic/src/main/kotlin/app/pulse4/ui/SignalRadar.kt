package app.pulse4.ui

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** Jak blízko zařízení nejspíš je. Síla signálu neříká metry ani směr, proto jen čtyři stupně. */
@Suppress("MagicNumber") // meze v dBm jsou odhad, dokud je nezkusí skutečné hodinky
enum class SignalZone(internal val fromDbm: Double) { AT_HAND(-52.0), NEAR(-64.0), AROUND(-77.0), FAR(Double.NEGATIVE_INFINITY) }

enum class SignalTrend { CLOSER, AWAY, STEADY }

/** @param closeness 0 (na hraně dosahu) až 1 (u telefonu) pro kreslení */
data class SignalReading(val closeness: Float, val zone: SignalZone, val trend: SignalTrend, val dbm: Int)

/**
 * Průběh signálu za poslední minutu, jeden sloupec za sekundu.
 *
 * @param bars [SignalReading.closeness] od nejstaršího, `null` = hodinky tehdy nebyly slyšet
 * @param best nejsilnější signál za celé hledání, i když už z grafu odjel
 */
data class SignalTrack(val bars: List<Float?>, val best: Float, val bestDbm: Int)

/**
 * Z kolísavé síly signálu Bluetooth (RSSI) dělá klidný údaj: medián potlačí výkyvy z odrazů a stínění tělem, průměr
 * vyhladí zbytek (obojí podle času, protože hodnoty chodí různě často) a stupeň se změní, až když je rozdíl zřetelný. Trend srovnává s dobou před několika sekundami.
 */
class SignalRadar {
    private val raw = ArrayDeque<Pair<Long, Int>>()
    private val smooth = ArrayDeque<Pair<Long, Double>>()
    private var zone: SignalZone? = null
    private val seconds = ArrayDeque<Pair<Long, Double>>()
    private var best = Double.NEGATIVE_INFINITY

    /** Průběh k poslední naměřené hodnotě; `null` = ještě žádná není. Výpadek spojení ho nemaže, zůstane v něm mezera. */
    val track: SignalTrack?
        get() {
            val last = seconds.lastOrNull()?.first ?: return null
            val at = seconds.toMap()
            return SignalTrack((last - TRACK_S + 1..last).map { s -> at[s]?.let(::closeness) }, closeness(best), best.roundToInt())
        }

    /** @return nový údaj; `null` = naměřená hodnota je neplatná (některé telefony hlásí 127) */
    fun add(dbm: Int, nowMs: Long): SignalReading? {
        if (dbm !in VALID) return null
        raw.addLast(nowMs to dbm)
        while (nowMs - raw.first().first >= MEDIAN_MS) raw.removeFirst()
        val median = raw.map { it.second }.sorted()[raw.size / 2].toDouble()
        val level = smooth.lastOrNull()?.let { (at, old) -> median + (old - median) * 0.5.pow((nowMs - at) / HALF_MS) } ?: median
        remember(level, nowMs / MS_PER_S, joined = smooth.isNotEmpty())
        smooth.addLast(nowMs to level)
        while (smooth.size > 1 && nowMs - smooth[1].first >= TREND_MS) smooth.removeFirst()
        val (since, before) = smooth.first()
        val change = if (nowMs - since < TREND_MS) 0.0 else level - before
        val trend = if (change >= TREND_DB) SignalTrend.CLOSER else if (change <= -TREND_DB) SignalTrend.AWAY else SignalTrend.STEADY
        return SignalReading(closeness(level), zoneOf(level), trend, level.roundToInt())
    }

    /** Spojení se přerušilo: staré hodnoty s novými nesrovnávat. */
    fun reset() {
        raw.clear()
        smooth.clear()
        zone = null
    }

    private fun closeness(level: Double) = ((level - WEAKEST) / (STRONGEST - WEAKEST)).coerceIn(0.0, 1.0).toFloat()

    /** @param joined spojení od minula drželo, takže sekundy bez měření jsou jen pomalá odpověď telefonu, ne mezera */
    private fun remember(level: Double, second: Long, joined: Boolean) {
        val last = seconds.lastOrNull()?.first
        if (last == second) seconds.removeLast()
        val from = if (joined && last != null) maxOf(last + 1, second - TRACK_S + 1) else second
        for (s in minOf(from, second)..second) seconds.addLast(s to level)
        while (seconds.first().first <= second - TRACK_S) seconds.removeFirst()
        best = maxOf(best, level)
    }

    private fun zoneOf(level: Double): SignalZone {
        val now = SignalZone.entries.first { level >= it.fromDbm }
        val old = zone ?: now
        val edge = if (now < old) now.fromDbm else old.fromDbm
        val next = if (abs(level - edge) >= HYSTERESIS_DB || old == now) now else old
        zone = next
        return next
    }

    private companion object {
        val VALID = -120..0
        const val MEDIAN_MS = 2_500L
        const val HALF_MS = 500.0
        const val TREND_MS = 5_000L
        const val TREND_DB = 4.0
        const val HYSTERESIS_DB = 2.0
        const val WEAKEST = -95.0
        const val STRONGEST = -42.0
        const val TRACK_S = 60
        const val MS_PER_S = 1_000L
    }
}
