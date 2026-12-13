package app.pulse4.physio

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** Doplňující údaje ranního měření uložené v [MetricObservation.origin]. */
data class MorningHrvDetails(
    val device: String?,
    val meanHrBpm: Double?,
    val sdnnMs: Double?,
    val pnn50: Double?,
    val artifactRatio: Double?,
    val beats: Int?,
    val durationS: Long?,
)

/** Převod výsledku ranního testu na [MetricObservation] a zpět. */
object MorningHrvRecord {
    const val ACCOUNT = "ble-local"

    fun observation(
        outcome: MorningHrvOutcome.Accepted,
        deviceName: String?,
        zoneId: String,
        localDate: String,
    ): MetricObservation {
        val id = ImportKey.of(Provider.BLE_HEART_RATE, ACCOUNT, null, listOf("morning-hrv", outcome.startUtcMs.toString()))
        return MetricObservation(
            id = id,
            provider = Provider.BLE_HEART_RATE,
            accountId = ACCOUNT,
            externalId = null,
            type = MetricType.HRV_MORNING,
            startUtcMs = outcome.startUtcMs,
            endUtcMs = outcome.endUtcMs,
            value = round1(outcome.metrics.rmssdMs),
            zoneId = zoneId,
            localDate = localDate,
            quality = outcome.quality,
            origin = encodeOrigin(outcome, deviceName),
        )
    }

    fun encodeOrigin(outcome: MorningHrvOutcome.Accepted, deviceName: String?): String {
        val m = outcome.metrics
        val parts = buildList {
            deviceName?.let { sanitize(it) }?.takeIf { it.isNotBlank() }?.let { add("device=$it") }
            add("meanHr=${fmt(m.meanHrBpm)}")
            add("sdnn=${fmt(m.sdnnMs)}")
            add("pnn50=${String.format(Locale.ROOT, "%.3f", m.pnn50)}")
            add("artifacts=${String.format(Locale.ROOT, "%.3f", m.artifactRatio)}")
            add("beats=${m.acceptedBeats}")
            add("durationS=${(outcome.endUtcMs - outcome.startUtcMs) / MS_PER_S}")
        }
        return "ble-hrs;" + parts.joinToString(";")
    }

    /** Toleruje cizí nebo poškozený `origin`; neznámé položky ignoruje. */
    fun parseOrigin(origin: String?): MorningHrvDetails? {
        if (origin == null || !origin.startsWith("ble-hrs;")) return null
        val kv = origin.removePrefix("ble-hrs;").split(';').mapNotNull { p ->
            val i = p.indexOf('=')
            if (i <= 0) null else p.substring(0, i) to p.substring(i + 1)
        }.toMap()
        return MorningHrvDetails(
            device = kv["device"],
            meanHrBpm = kv["meanHr"]?.toDoubleOrNull(),
            sdnnMs = kv["sdnn"]?.toDoubleOrNull(),
            pnn50 = kv["pnn50"]?.toDoubleOrNull(),
            artifactRatio = kv["artifacts"]?.toDoubleOrNull(),
            beats = kv["beats"]?.toIntOrNull(),
            durationS = kv["durationS"]?.toLongOrNull(),
        )
    }

    private const val MAX_DEVICE_NAME = 64
    private const val MS_PER_S = 1000
    private const val TENTHS = 10.0

    private fun sanitize(s: String) = s.replace(';', ' ').replace('=', ' ').trim().take(MAX_DEVICE_NAME)
    private fun fmt(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    private fun round1(v: Double) = Math.round(v * TENTHS) / TENTHS
}

/**
 * Porovnání ranní HRV s osobním pásmem. Pracuje s lnRMSSD (rozdělení RMSSD je pravostranně
 * zešikmené): pásmo = průměr ± 0,5 SD z posledních [normalDays] dní bez dneška, což je běžný
 * postup u ranních testů (např. HRV4Training, Plews et al. 2012).
 */
object MorningHrvTrend {
    enum class Status { BELOW, WITHIN, ABOVE, NOT_ENOUGH_DATA }

    data class Evaluation(
        val status: Status,
        /** Průměr posledních 7 dní (geometrický, ms) včetně dneška, pokud jsou aspoň 3 hodnoty. */
        val baseline7Ms: Double?,
        val normalLowMs: Double?,
        val normalHighMs: Double?,
        val historyCount: Int,
    )

    const val MIN_HISTORY = 7

    /**
     * @param dailyRmssd denní hodnoty RMSSD (ms) podle data, nejvýše jedna na den, včetně dneška.
     */
    fun evaluate(
        dailyRmssd: Map<java.time.LocalDate, Double>,
        today: java.time.LocalDate,
        normalDays: Int = 30,
    ): Evaluation {
        val valid = dailyRmssd.filterValues { it.isFinite() && it > 0 }
        val last7 = valid.filterKeys { !it.isAfter(today) && it.isAfter(today.minusDays(7)) }.values
        val baseline7 = if (last7.size >= 3) exp(last7.map { ln(it) }.average()) else null
        val history = valid.filterKeys { it.isBefore(today) && !it.isBefore(today.minusDays(normalDays.toLong())) }
            .values.map { ln(it) }
        if (history.size < MIN_HISTORY) return Evaluation(Status.NOT_ENOUGH_DATA, baseline7, null, null, history.size)
        val mean = history.average()
        val sd = sqrt(history.sumOf { (it - mean) * (it - mean) } / (history.size - 1))
        val low = mean - 0.5 * sd
        val high = mean + 0.5 * sd
        val todayValue = valid[today]?.let { ln(it) }
        val status = when {
            todayValue == null -> Status.NOT_ENOUGH_DATA
            todayValue < low -> Status.BELOW
            todayValue > high -> Status.ABOVE
            else -> Status.WITHIN
        }
        return Evaluation(status, baseline7, exp(low), exp(high), history.size)
    }
}
