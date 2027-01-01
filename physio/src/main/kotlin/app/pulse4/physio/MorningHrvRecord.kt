package app.pulse4.physio

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import java.util.Locale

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

    internal fun sanitize(s: String) = s.replace(';', ' ').replace('=', ' ').trim().take(MAX_DEVICE_NAME)
    private fun fmt(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    private fun round1(v: Double) = Math.round(v * TENTHS) / TENTHS
}
