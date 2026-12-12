package app.pulse4.ble.hr

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.TimeRules

/** Průběh měření pro UI. */
data class HrvProgress(val elapsedMs: Long, val durationMs: Long, val currentBpm: Int?, val beats: Int, val runningRmssd: Double?, val contactLost: Boolean) {
    val fraction: Double get() = (elapsedMs.toDouble() / durationMs).coerceIn(0.0, 1.0)
    val finished: Boolean get() = elapsedMs >= durationMs
}

data class HrvSessionResult(
    val startMs: Long,
    val endMs: Long,
    val hrv: HrvResult?,
    val meanBpmReported: Double?,
    val rrCount: Int,
)

/**
 * Ranní měření HRV: 2–5 minut v klidu vleže, ideálně hned po probuzení. Sbírá RR intervaly z notifikací,
 * průběžně hlásí stav a po uplynutí [durationMs] spočítá výsledek. Čas běží od první notifikace s RR,
 * aby se nezapočítalo „usazování“ pásu.
 */
class HrvSession(
    private val durationMs: Long = DEFAULT_DURATION_MS,
    private val calculator: HrvCalculator = HrvCalculator(),
) {
    private val rr = ArrayList<Double>()
    private val bpms = ArrayList<Int>()
    private var startMs: Long? = null
    private var lastMs: Long? = null
    private var lastBpm: Int? = null
    private var contactLost = false

    fun onMeasurement(m: HeartRateMeasurement, arrivalMs: Long): HrvProgress {
        lastBpm = m.bpm.takeIf { it in MIN_BPM..MAX_BPM }
        lastBpm?.let { bpms += it }
        contactLost = m.contact == SensorContact.NOT_DETECTED
        if (m.rrMs.isNotEmpty() && !contactLost) {
            if (startMs == null) startMs = arrivalMs
            if (!finishedAt(arrivalMs)) rr += m.rrMs
        }
        lastMs = arrivalMs
        return progress(arrivalMs)
    }

    private fun finishedAt(nowMs: Long) = startMs?.let { nowMs - it >= durationMs } ?: false

    fun progress(nowMs: Long): HrvProgress {
        val elapsed = startMs?.let { (nowMs - it).coerceAtLeast(0) } ?: 0L
        val running = if (rr.size >= RUNNING_MIN) HrvCalculator(minIntervals = RUNNING_MIN, minCleanDurationMs = 0.0).compute(rr)?.rmssdMs else null
        return HrvProgress(elapsed.coerceAtMost(durationMs), durationMs, lastBpm, rr.size, running, contactLost)
    }

    fun result(): HrvSessionResult {
        val s = startMs ?: lastMs ?: 0L
        val e = minOf(lastMs ?: s, s + durationMs)
        return HrvSessionResult(s, e, calculator.compute(rr), bpms.takeIf { it.isNotEmpty() }?.average(), rr.size)
    }

    companion object {
        const val DEFAULT_DURATION_MS = 180_000L
        private const val RUNNING_MIN = 10
        private const val MIN_BPM = 25
        private const val MAX_BPM = 250
    }
}

/** Převod výsledku ranního měření na pozorování ([Provider.BLE_SENSOR] nebo jiný zdroj podle volajícího). */
object HrvSessionMapper {
    const val QUALITY_OK_MAX_ARTIFACT_PCT = 5.0
    const val QUALITY_ESTIMATED_MAX_ARTIFACT_PCT = 15.0

    fun quality(artifactPct: Double): Quality = when {
        artifactPct < QUALITY_OK_MAX_ARTIFACT_PCT -> Quality.OK
        artifactPct < QUALITY_ESTIMATED_MAX_ARTIFACT_PCT -> Quality.ESTIMATED
        else -> Quality.SUSPECT
    }

    fun toObservations(
        result: HrvSessionResult,
        provider: Provider,
        accountId: String,
        zoneId: String,
        deviceLabel: String?,
    ): List<MetricObservation> {
        val hrv = result.hrv ?: return emptyList()
        val date = TimeRules.localDate(result.startMs, zoneId).toString()
        val q = quality(hrv.artifactPct)
        fun obs(type: MetricType, value: Double) = MetricObservation(
            id = ImportKey.of(provider, accountId, null, listOf("hrv-test", type.name, result.startMs.toString())),
            provider = provider,
            accountId = accountId,
            externalId = null,
            type = type,
            startUtcMs = result.startMs,
            endUtcMs = result.endMs.coerceAtLeast(result.startMs),
            value = value,
            zoneId = zoneId,
            localDate = date,
            quality = q,
            origin = deviceLabel,
        )
        return listOf(obs(MetricType.HRV, hrv.rmssdMs), obs(MetricType.HEART_RATE, hrv.meanHr))
    }
}
