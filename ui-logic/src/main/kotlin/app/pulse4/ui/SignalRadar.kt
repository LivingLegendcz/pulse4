package app.pulse4.ui

/** Jak blízko zařízení nejspíš je. Síla signálu neříká metry ani směr, proto jen čtyři stupně. */
@Suppress("MagicNumber") // meze v dBm jsou odhad, dokud je nezkusí skutečné hodinky
enum class SignalZone(internal val fromDbm: Double) { AT_HAND(-52.0), NEAR(-64.0), AROUND(-77.0), FAR(Double.NEGATIVE_INFINITY) }

enum class SignalTrend { CLOSER, AWAY, STEADY }

/** @param closeness 0 (na hraně dosahu) až 1 (u telefonu) pro kreslení */
data class SignalReading(val closeness: Float, val zone: SignalZone, val trend: SignalTrend)

/**
 * Z kolísavé síly signálu Bluetooth (RSSI) dělá klidný údaj: medián potlačí výkyvy z odrazů a stínění tělem, průměr
 * vyhladí zbytek a stupeň se změní, až když je rozdíl zřetelný. Trend srovnává s dobou před několika sekundami.
 */
class SignalRadar {
    private val raw = ArrayDeque<Int>()
    private val smooth = ArrayDeque<Pair<Long, Double>>()
    private var zone: SignalZone? = null

    /** @return nový údaj; `null` = naměřená hodnota je neplatná (některé telefony hlásí 127) */
    fun add(dbm: Int, nowMs: Long): SignalReading? {
        if (dbm !in VALID) return null
        raw.addLast(dbm)
        if (raw.size > MEDIAN) raw.removeFirst()
        val median = raw.sorted()[raw.size / 2].toDouble()
        val level = smooth.lastOrNull()?.second?.let { it + (median - it) * SMOOTHING } ?: median
        smooth.addLast(nowMs to level)
        while (smooth.size > 1 && nowMs - smooth[1].first >= TREND_MS) smooth.removeFirst()
        val (since, before) = smooth.first()
        val change = if (nowMs - since < TREND_MS) 0.0 else level - before
        val trend = if (change >= TREND_DB) SignalTrend.CLOSER else if (change <= -TREND_DB) SignalTrend.AWAY else SignalTrend.STEADY
        return SignalReading(((level - WEAKEST) / (STRONGEST - WEAKEST)).coerceIn(0.0, 1.0).toFloat(), zoneOf(level), trend)
    }

    /** Spojení se přerušilo: staré hodnoty s novými nesrovnávat. */
    fun reset() {
        raw.clear()
        smooth.clear()
        zone = null
    }

    private fun zoneOf(level: Double): SignalZone {
        val now = SignalZone.entries.first { level >= it.fromDbm }
        val old = zone ?: now
        val edge = if (now < old) now.fromDbm else old.fromDbm
        val next = if (kotlin.math.abs(level - edge) >= HYSTERESIS_DB || old == now) now else old
        zone = next
        return next
    }

    private companion object {
        val VALID = -120..0
        const val MEDIAN = 5
        const val SMOOTHING = 0.5
        const val TREND_MS = 3_000L
        const val TREND_DB = 4.0
        const val HYSTERESIS_DB = 2.0
        const val WEAKEST = -95.0
        const val STRONGEST = -42.0
    }
}
