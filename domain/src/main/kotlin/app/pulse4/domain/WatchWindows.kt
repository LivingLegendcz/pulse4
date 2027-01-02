package app.pulse4.domain

import java.time.Instant
import java.time.ZoneId

/**
 * Měření přímo z hodinek ([Provider.GARMIN_DIRECT], [Provider.WITHINGS_DIRECT]) a tep z Health Connect se ukládají jako 15minutové průměry. Průměr je správný pro grafy,
 * ale „poslední hodnota“ musí být ta, kterou ukazují hodinky a Garmin Connect. Poslední vzorek okna je proto uložený
 * v `origin` za původem řádku: `Fenix 7 #1|last=98.0@1700000000000`.
 */
object WatchWindows {
    /** Typy, u kterých má smysl ukázat poslední vzorek. Kroky a klidový tep jsou denní hodnoty samy o sobě. */
    val TYPES: Set<MetricType> = setOf(
        MetricType.HEART_RATE, MetricType.STRESS, MetricType.BODY_BATTERY, MetricType.RESPIRATION, MetricType.SPO2,
        MetricType.ALTITUDE, MetricType.TEMPERATURE,
    )
    private const val TAG = "|last="
    private const val NOON = 12

    fun isWindow(obs: MetricObservation): Boolean = (obs.provider == Provider.GARMIN_DIRECT && obs.type in TYPES) ||
        (obs.provider == Provider.HEALTH_CONNECT && obs.type == MetricType.HEART_RATE) ||
        // Dech je u těchto hodinek průměr za noc, ne okno.
        (obs.provider in NIGHTLY_BREATH && obs.type in TYPES && obs.type != MetricType.RESPIRATION)

    private val NIGHTLY_BREATH = setOf(Provider.WITHINGS_DIRECT, Provider.COROS, Provider.POLAR_DIRECT, Provider.SUUNTO_DIRECT)

    /** Původ řádku bez přidaného posledního vzorku. */
    fun source(origin: String?): String = origin.orEmpty().substringBefore(TAG)

    fun tag(origin: String?, value: Double, atMs: Long): String = "${source(origin)}$TAG$value@$atMs"

    /** Okno jako jeho poslední vzorek; řádek bez vzorku (starší verze) platí ke svému konci, ostatní řádky beze změny. */
    fun lastSample(obs: MetricObservation): MetricObservation {
        if (!isWindow(obs)) return obs
        val sample = obs.origin?.substringAfter(TAG, "").orEmpty()
        val value = sample.substringBefore('@').toDoubleOrNull()?.takeIf { it.isFinite() }
        val at = sample.substringAfter('@', "").toLongOrNull()
        return if (value != null && at != null) {
            obs.copy(value = value, startUtcMs = at, endUtcMs = at)
        } else {
            (obs.endUtcMs ?: obs.startUtcMs).let { obs.copy(startUtcMs = it, endUtcMs = it) }
        }
    }

    /**
     * Zda řádky jednoho dne obsahují jeho maximum Body Battery. To bývá po probuzení: když hodinky předaly jen odpoledne
     * (první den čtení), byla by nejvyšší zachycená hodnota vydávaná za denní maximum chybou.
     */
    fun coverDayPeak(day: List<MetricObservation>): Boolean = day.any { !isWindow(it) || startHour(it) < NOON }

    /** Průběžné součty hodinek: během dne jen rostou, hodnotou dne je nejvyšší stav a nesčítají se. */
    val RUNNING_TOTALS: Set<MetricType> = setOf(
        MetricType.CALORIES, MetricType.ACTIVE_CALORIES, MetricType.DISTANCE, MetricType.FLOORS, MetricType.ASCENT, MetricType.INTENSITY_MINUTES,
    )

    /** Místní hodina začátku řádku. */
    fun startHour(obs: MetricObservation): Int = Instant.ofEpochMilli(obs.startUtcMs).atZone(ZoneId.of(obs.zoneId)).hour
}
