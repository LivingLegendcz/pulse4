package app.pulse4.physio

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import java.util.Locale

/** Uložené cvičení, jak ho ukazuje historie. */
data class BreathingDetails(
    val findsRate: Boolean,
    val rate: Double,
    val swingBpm: Double,
    val follow: Double?,
    val rmssdMs: Double?,
    val rmssdBeforeMs: Double?,
    val durationS: Long?,
)

/**
 * Převod výsledku dechového cvičení na řádek [MetricType.BREATHING_HRV] a zpět. HRV při pomalém dechu je vždy vyšší
 * než v klidu, proto má vlastní druh a do ranního ani nočního HRV nevstupuje.
 */
object BreathingRecord {
    private const val PREFIX = "breathing;"
    private const val MAX_ARTIFACTS = 0.05
    private const val MS_PER_S = 1000

    /** [utcOffsetMs] převádí čas měření (monotónní hodiny) na UTC. */
    fun observation(r: BreathingResult, utcOffsetMs: Long, deviceName: String?, zoneId: String, localDate: (Long) -> String): MetricObservation {
        val start = r.startMs + utcOffsetMs
        return MetricObservation(
            id = ImportKey.of(Provider.BLE_HEART_RATE, MorningHrvRecord.ACCOUNT, null, listOf("breathing", start.toString())),
            provider = Provider.BLE_HEART_RATE,
            accountId = MorningHrvRecord.ACCOUNT,
            externalId = null,
            type = MetricType.BREATHING_HRV,
            startUtcMs = start,
            endUtcMs = r.endMs + utcOffsetMs,
            value = tenths(r.swingBpm).toDouble(),
            zoneId = zoneId,
            localDate = localDate(start),
            quality = if (r.during.artifactRatio > MAX_ARTIFACTS) Quality.ESTIMATED else Quality.OK,
            origin = origin(r, deviceName),
        )
    }

    private fun origin(r: BreathingResult, deviceName: String?): String = PREFIX + listOfNotNull(
        "mode=" + if (r.findsRate) "find" else "train",
        "rate=${tenths(r.rate)}",
        "follow=${tenths(r.follow * PERCENT)}",
        "rmssd=${tenths(r.during.rmssdMs)}",
        r.before?.let { "rmssdBefore=${tenths(it.rmssdMs)}" },
        "hr=${tenths(r.during.meanBpm)}",
        r.before?.let { "hrBefore=${tenths(it.meanBpm)}" },
        "artifacts=${tenths(r.during.artifactRatio * PERCENT)}",
        "durationS=${(r.endMs - r.startMs) / MS_PER_S}",
        // Hledání: každé tempo a jeho rozkmit, ať jde výsledek později znovu posoudit.
        r.stages.takeIf { r.findsRate }?.joinToString(",", "stages=") { "${tenths(it.rate)}:${it.response?.swingBpm?.let(::tenths) ?: "-"}" },
        deviceName?.let { "device=" + it.replace(';', ' ').replace('=', ' ').trim().take(MAX_DEVICE_NAME) },
    ).joinToString(";")

    /** Toleruje cizí nebo poškozený `origin`; bez tempa záznam nic neříká. */
    @Suppress("ReturnCount")
    fun parse(row: MetricObservation): BreathingDetails? {
        val origin = row.origin?.takeIf { row.type == MetricType.BREATHING_HRV && it.startsWith(PREFIX) } ?: return null
        val parts = origin.removePrefix(PREFIX).split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        fun number(key: String) = parts[key]?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val rate = number("rate") ?: return null
        return BreathingDetails(
            findsRate = parts["mode"] == "find",
            rate = rate,
            swingBpm = row.value,
            follow = number("follow")?.div(PERCENT),
            rmssdMs = number("rmssd"),
            rmssdBeforeMs = number("rmssdBefore"),
            durationS = number("durationS")?.toLong(),
        )
    }

    private const val PERCENT = 100.0
    private const val MAX_DEVICE_NAME = 64
    private fun tenths(v: Double) = String.format(Locale.ROOT, "%.1f", v)
}
