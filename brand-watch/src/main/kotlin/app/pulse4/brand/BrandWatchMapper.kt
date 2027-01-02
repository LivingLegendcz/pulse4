package app.pulse4.brand

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityCopies
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.withings.HcHeartWindows
import app.pulse4.withings.HealthConnectDaily
import app.pulse4.withings.ofSource
import java.time.LocalDate
import java.time.ZoneId

/** Převod [BrandWatchData] na řádky aplikace. Nesmyslné hodnoty se vynechají, ať chybu udělaly hodinky nebo převod. */
object BrandWatchMapper {
    private const val RAW = "watch"
    private val SCORE = 0.0..100.0

    /** Které hodnoty mohou být skutečné. */
    private val VALID: Map<MetricType, ClosedFloatingPointRange<Double>> = mapOf(
        MetricType.STEPS to 1.0..200_000.0,
        MetricType.DISTANCE to 1.0..300_000.0,
        MetricType.ACTIVE_CALORIES to 1.0..20_000.0,
        MetricType.CALORIES to 1.0..25_000.0,
        MetricType.RESTING_HEART_RATE to 25.0..150.0,
        MetricType.HRV to 1.0..300.0,
        MetricType.RESPIRATION to 4.0..60.0,
        MetricType.SLEEP_SCORE to 1.0..100.0,
    )

    fun rows(data: BrandWatchData, provider: Provider, source: BrandSource, zone: String): List<MetricObservation> {
        val nights = HealthConnectDaily.sleep(data.sleep.map { it.copy(origin = RAW) }, zone)
        val all = data.days.flatMap { dayRows(it, zone) } + nights + data.nights.flatMap { nightRows(it, nights, zone) } +
            windows(data.heartRate, HcHeartWindows(), zone) +
            windows(data.spo2, HcHeartWindows(MetricType.SPO2, "spo2", 50.0..100.0), zone) +
            windows(data.temperature, HcHeartWindows(MetricType.TEMPERATURE, "temperature", 10.0..45.0), zone) +
            windows(data.stress, HcHeartWindows(MetricType.STRESS, "stress", SCORE), zone) +
            windows(data.energy, HcHeartWindows(MetricType.BODY_BATTERY, "energy", SCORE), zone)
        return all.map { it.ofSource(provider, source.id, source.name, RAW) }
    }

    private fun windows(samples: List<BrandSample>, into: HcHeartWindows, zone: String): List<MetricObservation> {
        samples.forEach { into.add(RAW, it.atMs, it.value) }
        return HealthConnectDaily.heartRate(into, zone)
    }

    private fun dayRows(d: BrandDay, zone: String): List<MetricObservation> {
        val start = startOf(d.date, zone)
        return rows(
            "day", d.date, start, start, zone,
            MetricType.STEPS to d.steps?.toDouble(), MetricType.DISTANCE to d.distanceM,
            MetricType.ACTIVE_CALORIES to d.activeKcal, MetricType.CALORIES to d.totalKcal,
        )
    }

    /** Souhrn noci má čas spánku; bez něj platí k začátku dne. */
    private fun nightRows(n: BrandNight, sleep: List<MetricObservation>, zone: String): List<MetricObservation> {
        val night = sleep.firstOrNull { it.type == MetricType.SLEEP_DURATION && it.localDate == n.date.toString() }
        val start = night?.startUtcMs ?: startOf(n.date, zone)
        return rows(
            "night", n.date, start, night?.endUtcMs ?: start, zone,
            MetricType.RESTING_HEART_RATE to n.restingHeartRate, MetricType.HRV to n.hrvMs,
            MetricType.RESPIRATION to n.respirationPerMin, MetricType.SLEEP_SCORE to n.sleepScore,
        )
    }

    private fun rows(key: String, date: LocalDate, start: Long, end: Long, zone: String, vararg values: Pair<MetricType, Double?>): List<MetricObservation> =
        values.mapNotNull { (type, value) ->
            value?.takeIf { it in VALID.getValue(type) }?.let { HealthConnectDaily.row(RAW, "$key:$date", type, it, start, end, date, zone) }
        }

    private fun startOf(date: LocalDate, zone: String): Long = date.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()

    fun activityId(brand: SourceBrand, externalId: String): String = ActivityCopies.prefix(brand.provider) + externalId

    /** Aktivita pod číslem aplikace; `null`, když nemá číslo u výrobce nebo rozumnou délku. */
    fun activity(brand: SourceBrand, source: BrandSource, a: Activity): Activity? {
        val external = a.externalId?.takeIf { it.isNotBlank() && a.totalTimeS in MIN_ACTIVITY_S..MAX_ACTIVITY_S } ?: return null
        return a.copy(id = activityId(brand, external), provider = brand.provider, accountId = source.id)
    }

    private const val MIN_ACTIVITY_S = 10.0
    private const val MAX_ACTIVITY_S = 172_800.0
}
