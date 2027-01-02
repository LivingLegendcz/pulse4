package app.pulse4.domain

import java.time.Instant
import java.time.ZoneId

/**
 * Která ruční měření HRV platí jako ranní. HRV se během dne mění, proto se večerní měření s ránem nesrovnává: uloží se,
 * ale denní hodnotou, součástí 7denního průměru ani osobního pásma není.
 */
object MorningHrvDay {
    /** Hodiny místního času, ve kterých měření platí jako ranní (konec už ne). */
    val HOURS = 3 until 12

    /** Rozhoduje začátek měření v pásmu, ve kterém vzniklo. */
    fun isMorning(o: MetricObservation): Boolean =
        Instant.ofEpochMilli(o.startUtcMs).atZone(runCatching { ZoneId.of(o.zoneId) }.getOrDefault(ZoneId.systemDefault())).hour in HOURS

    /** Hodnota dne: z ranních měření nejlepší kvalita (v pořádku před orientační), v ní poslední; `null` bez ranního měření. */
    fun of(samples: List<MetricObservation>): MetricObservation? =
        samples.filter { !it.deleted && isMorning(it) }
            .maxWithOrNull(compareByDescending<MetricObservation> { it.quality.ordinal }.thenBy { it.startUtcMs })
}
