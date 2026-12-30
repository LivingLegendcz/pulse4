package app.pulse4.domain

import kotlin.math.abs

/** Jedno číslo snímku: průměr za celé měření a krajní hodnoty, pokud je zdroj uvádí. */
data class SnapshotReading(val average: Double, val min: Double? = null, val max: Double? = null)

/** Zdravotní snímek z hodinek. Co hodinky nezměřily (SpO2 nebo HRV při pohybu), je `null`, nikdy nula. */
data class HealthSnapshot(
    val startMs: Long,
    val endMs: Long,
    val heartRate: SnapshotReading,
    val respiration: SnapshotReading? = null,
    val stress: SnapshotReading? = null,
    val spo2: SnapshotReading? = null,
    val rmssdMs: Double? = null,
    val sdrrMs: Double? = null,
)

/**
 * Uložení snímku v jednom řádku měření ([MetricType.HEALTH_SNAPSHOT]) a čtení zpět. Tentýž snímek může přijít přímo
 * z hodinek i z účtu Garmin; oba řádky zůstávají uložené a [read] je spojí do jednoho.
 */
object HealthSnapshots {
    /** Dvě kopie téhož snímku začínají skoro stejně; další snímek nemůže začít dřív než za dvě minuty. */
    private const val SAME_START_MS = 60_000L
    private const val SEPARATOR = '|'
    private const val MAX_BPM = 250.0
    private const val MAX_BREATHS = 100.0
    private const val MAX_STRESS = 100.0
    private const val MIN_SPO2 = 50.0
    private const val MAX_SPO2 = 100.0
    private const val MAX_HRV_MS = 500.0

    /** Původ řádku: zařízení a za ním čísla snímku. Názvy čísel sdílí s `garmin_endpoints.json`. */
    fun origin(device: String?, s: HealthSnapshot): String {
        val numbers = readings(s).flatMap { (name, r) -> listOf(name to r?.average, "${name}_min" to r?.min, "${name}_max" to r?.max) } +
            listOf("rmssd" to s.rmssdMs, "sdrr" to s.sdrrMs)
        return device.orEmpty().replace(SEPARATOR, ' ') + SEPARATOR +
            numbers.mapNotNull { (name, value) -> value?.let { "$name=$it" } }.joinToString(":")
    }

    private fun readings(s: HealthSnapshot) = listOf("hr" to s.heartRate, "resp" to s.respiration, "stress" to s.stress, "spo2" to s.spo2)

    /** Snímky z uložených řádků od nejnovějšího; kopie téhož snímku z více zdrojů jsou spojené. */
    fun read(rows: List<MetricObservation>): List<HealthSnapshot> {
        val out = ArrayList<HealthSnapshot>()
        rows.filter { it.type == MetricType.HEALTH_SNAPSHOT && !it.deleted }.sortedBy { it.startUtcMs }.mapNotNull(::parse).forEach { s ->
            val twin = out.lastOrNull()?.takeIf { abs(it.startMs - s.startMs) < SAME_START_MS }
            if (twin == null) out += s else out[out.lastIndex] = combine(twin, s)
        }
        return out.asReversed()
    }

    private fun parse(row: MetricObservation): HealthSnapshot? {
        val numbers = row.origin.orEmpty().substringAfterLast(SEPARATOR).split(':').mapNotNull { part ->
            part.substringAfter('=', "").toDoubleOrNull()?.takeIf { it.isFinite() }?.let { part.substringBefore('=') to it }
        }.toMap()
        fun reading(name: String, average: Double?, range: ClosedRange<Double>): SnapshotReading? = average?.takeIf { it in range }
            ?.let { SnapshotReading(it, numbers["${name}_min"]?.takeIf { v -> v in range }, numbers["${name}_max"]?.takeIf { v -> v in range }) }
        return HealthSnapshot(
            startMs = row.startUtcMs,
            endMs = row.endUtcMs ?: row.startUtcMs,
            heartRate = reading("hr", row.value, 1.0..MAX_BPM) ?: return null,
            respiration = reading("resp", numbers["resp"], 1.0..MAX_BREATHS),
            stress = reading("stress", numbers["stress"], 0.0..MAX_STRESS),
            spo2 = reading("spo2", numbers["spo2"], MIN_SPO2..MAX_SPO2),
            rmssdMs = numbers["rmssd"]?.takeIf { it in 1.0..MAX_HRV_MS },
            sdrrMs = numbers["sdrr"]?.takeIf { it in 1.0..MAX_HRV_MS },
        )
    }

    private fun combine(a: HealthSnapshot, b: HealthSnapshot) = a.copy(
        endMs = maxOf(a.endMs, b.endMs),
        heartRate = combine(a.heartRate, b.heartRate) ?: a.heartRate,
        respiration = combine(a.respiration, b.respiration),
        stress = combine(a.stress, b.stress),
        spo2 = combine(a.spo2, b.spo2),
        rmssdMs = a.rmssdMs ?: b.rmssdMs,
        sdrrMs = a.sdrrMs ?: b.sdrrMs,
    )

    private fun combine(a: SnapshotReading?, b: SnapshotReading?) = a?.copy(min = a.min ?: b?.min, max = a.max ?: b?.max) ?: b
}
