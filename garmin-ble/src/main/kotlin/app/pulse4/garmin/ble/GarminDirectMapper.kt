package app.pulse4.garmin.ble

import app.pulse4.domain.HealthSnapshots
import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.WatchWindows
import app.pulse4.fit.FitHealth
import app.pulse4.fit.TimedValue
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Převod zdravotních dat z FIT souborů hodinek na [MetricObservation] s [Provider.GARMIN_DIRECT].
 *
 * Granularita odpovídá tomu, jak data přicházejí: hodinky dělí monitoring do více souborů a jeden den může být
 * rozložen do několika z nich. Každý řádek proto nese i to, co je potřeba ke správnému složení s ostatními soubory
 * (viz [GarminDirectMerge]):
 * - tep, stres, Body Battery, dech a SpO2 jsou 15minutové průměry se stabilním ID podle začátku okna; časový rozsah
 *   řádku je jen ta část okna, kterou vzorky souboru pokrývají, aby šly dvě části okna zvážit,
 * - kroky, kalorie, patra a minuty intenzity jsou stav dne hodinek s pravidlem „maximum vyhrává“, protože čítače jen rostou,
 * - klidový tep je poslední hodnota dne (pole „dnes“; sedmidenní průměr hodinek jen jako odhad, když hodnota dne chybí),
 * - zdravotní snímek je jeden řádek na měření, klíčovaný jeho začátkem ([HealthSnapshots]),
 * - spánek a HRV jsou jedna noc (den probuzení), stejně jako u cloudového konektoru; krátký denní spánek je zdřímnutí.
 */
object GarminDirectMapper {
    const val BUCKET_MS = 15 * 60_000L
    private const val DEFAULT_CADENCE_MS = 60_000L
    private const val MIN_CADENCE_MS = 1_000L

    /**
     * @param zoneId pásmo, ve kterém pulse4 dělí měření do dní (pásmo analýzy z nastavení).
     * @param watchZoneId pásmo, podle kterého běží hodinky (telefon, který jim nastavuje čas). Používá se jen pro
     *   kroky: čítače se nulují o půlnoci hodinek. Nese-li soubor vlastní posun místního času, má přednost.
     */
    fun map(health: FitHealth, accountId: String, zoneId: String, origin: String?, watchZoneId: String = zoneId): List<MetricObservation> {
        val rows = GarminDirectRows(accountId, zoneId, origin)
        mapBuckets(health, rows)
        mapSteps(health, rows, watchZoneId)
        mapDayTotals(health, rows, watchZoneId)
        mapRestingHeartRate(health, rows)
        GarminDirectSleep.map(health, rows)
        mapHrv(health, rows)
        for (s in health.snapshots) {
            rows.add(
                MetricType.HEALTH_SNAPSHOT, s.startMs, s.endMs, s.heartRate.average, rows.day(s.startMs),
                key = s.startMs.toString(), from = HealthSnapshots.origin(origin, s),
            )
        }
        return rows.out
    }

    private fun mapBuckets(health: FitHealth, rows: GarminDirectRows) {
        for ((type, series) in listOf(
            MetricType.HEART_RATE to health.heartRate,
            MetricType.STRESS to health.stress,
            MetricType.BODY_BATTERY to health.bodyBattery,
            MetricType.RESPIRATION to health.respiration,
            MetricType.SPO2 to health.spo2,
            MetricType.ALTITUDE to health.altitude,
        )) {
            val cadence = cadenceMs(series)
            for ((bucket, values) in buckets(series)) {
                // Pokrytí: od prvního vzorku do konce intervalu posledního vzorku, nejdál do konce okna.
                val first = values.minOf { it.tMs }
                val covered = minOf(values.maxOf { it.tMs } + cadence, bucket + BUCKET_MS) - 1
                rows.add(type, first, covered, values.map { it.value }.average(), rows.day(bucket), key = bucket.toString(), last = values.maxBy { it.tMs })
            }
        }
    }

    /** Obvyklý rozestup vzorků řady (medián); jediný vzorek se počítá jako minuta. */
    private fun cadenceMs(series: List<TimedValue>): Long {
        val gaps = series.zipWithNext { a, b -> b.tMs - a.tMs }.filter { it > 0 }.sorted()
        return (gaps.getOrNull(gaps.size / 2) ?: DEFAULT_CADENCE_MS).coerceIn(MIN_CADENCE_MS, BUCKET_MS)
    }

    private fun buckets(series: List<TimedValue>): Map<Long, List<TimedValue>> =
        series.groupBy { it.tMs - Math.floorMod(it.tMs, BUCKET_MS) }.toSortedMap()

    /**
     * Čítače dne: [items] po dnech hodinek. Hodinky zapisují konečný stav dne přesně o půlnoci, takže záznam z 00:00
     * uzavírá předchozí den; stav nového dne začíná až po něm. Řádek dne končí nejpozději s ním.
     */
    private fun <T> eachDay(items: List<T>, zone: ZoneId, time: (T) -> Long, row: (LocalDate, Long, Long, List<T>) -> Unit) =
        items.groupBy { Instant.ofEpochMilli(time(it) - 1).atZone(zone).toLocalDate() }.forEach { (date, states) ->
            val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
            row(date, date.atStartOfDay(zone).toInstant().toEpochMilli(), minOf(states.maxOf(time), end), states)
        }

    /**
     * Řádky kroků, do kterých se dřív započetl konečný stav předchozího dne: dny, na jejichž začátku (přesně o půlnoci)
     * soubor nese stav čítače. Protože u kroků platí nejvyšší hodnota, samo další čtení je neopraví.
     */
    fun stepRowsAfterMidnight(health: FitHealth, accountId: String, watchZoneId: String): Set<String> {
        val zone = watchZone(health, watchZoneId, health.stepSamples.firstOrNull()?.tMs ?: return emptySet())
        return health.stepSamples.map { Instant.ofEpochMilli(it.tMs).atZone(zone) }.filter { it == it.toLocalDate().atStartOfDay(zone) }
            .mapTo(HashSet()) { GarminDirectIds.of(accountId, MetricType.STEPS, it.toLocalDate().toString()) }
    }

    /** Kroky: kumulativní čítač na typ aktivity, nuluje se o půlnoci hodinek → maximum za (den, typ), pak součet. */
    private fun mapSteps(health: FitHealth, rows: GarminDirectRows, watchZoneId: String) {
        if (health.stepSamples.isEmpty()) return
        val zone = watchZone(health, watchZoneId, health.stepSamples.first().tMs)
        eachDay(health.stepSamples, zone, { it.tMs }) { date, start, end, samples ->
            val total = samples.groupBy { it.activityType }.values.sumOf { s -> s.maxOf { it.cumulativeSteps } }
            rows.add(MetricType.STEPS, start, end, total.toDouble(), date.toString(), zone = zone.id)
        }
    }

    /** Průběžné součty hodinek (kalorie, vzdálenost, patra, minuty intenzity): nejvyšší stav dne hodinek. */
    private fun mapDayTotals(health: FitHealth, rows: GarminDirectRows, watchZoneId: String) {
        if (health.dayTotals.isEmpty()) return
        val zone = watchZone(health, watchZoneId, health.dayTotals.first().tMs)
        health.dayTotals.groupBy { it.type }.forEach { (type, totals) ->
            eachDay(totals, zone, { it.tMs }) { date, start, end, states ->
                rows.add(type, start, end, states.maxOf { it.value }, date.toString(), zone = zone.id)
            }
        }
    }

    /**
     * Pásmo dne hodinek. Posun ze souboru (`monitoring_info`) rozhoduje, když se liší od pásma telefonu (cesta, hodinky
     * ještě nepřevzaly nové pásmo). Když se shoduje, použije se pásmo telefonu s jeho pravidly letního času, protože
     * pevný posun ze začátku souboru by den po změně času posunul půlnoc o hodinu.
     */
    private fun watchZone(health: FitHealth, watchZoneId: String, atMs: Long): ZoneId {
        val zone = ZoneId.of(watchZoneId)
        val fileOffset = health.localTimeOffsetS ?: return zone
        return if (zone.rules.getOffset(Instant.ofEpochMilli(atMs)).totalSeconds == fileOffset) zone else ZoneOffset.ofTotalSeconds(fileOffset)
    }

    /** Klidový tep: hodnota dne z hodinek. Sedmidenní průměr jen jako odhad pro dny, kdy hodinky hodnotu dne neposlaly. */
    private fun mapRestingHeartRate(health: FitHealth, rows: GarminDirectRows) {
        val byDay = health.restingHeartRate.groupBy { rows.day(it.tMs) }
        byDay.forEach { (date, values) ->
            val last = values.maxBy { it.tMs }
            rows.add(MetricType.RESTING_HEART_RATE, last.tMs, null, last.value, date)
        }
        health.restingHeartRateWeekAverage.groupBy { rows.day(it.tMs) }.filterKeys { it !in byDay }.forEach { (date, values) ->
            val last = values.maxBy { it.tMs }
            rows.add(MetricType.RESTING_HEART_RATE, last.tMs, null, last.value, date, Quality.ESTIMATED)
        }
    }

    private fun mapHrv(health: FitHealth, rows: GarminDirectRows) {
        val samples = health.hrvSamples
        val summary = health.hrvSummary
        val nightAverage = summary?.lastNightAvgMs
        val value = nightAverage ?: samples.takeIf { it.isNotEmpty() }?.map { it.value }?.average()
        val start = samples.minOfOrNull { it.tMs } ?: summary?.timestampMs
        if (value == null || start == null) return
        val end = samples.maxOfOrNull { it.tMs } ?: start
        val date = when {
            summary != null -> rows.day(summary.timestampMs)
            // Vzorky noci, která teprve začala (soubor načtený večer, ještě bez souhrnu), patří k následujícímu ránu.
            rows.startsInEvening(start, end) -> rows.local(end).toLocalDate().plusDays(1).toString()
            else -> rows.day(end)
        }
        rows.add(MetricType.HRV, start, end, value, date, if (nightAverage != null) Quality.OK else Quality.ESTIMATED)
    }
}

/** Stabilní ID řádků z hodinek: (typ, klíč), kde klíč je místní den nebo začátek 15minutového okna. */
internal object GarminDirectIds {
    fun of(accountId: String, type: MetricType, key: String): String =
        ImportKey.of(Provider.GARMIN_DIRECT, accountId, null, listOf(type.name, key))
}

/** Sběr řádků jednoho souboru a pravidla místního času společná pro mapper. */
internal class GarminDirectRows(private val accountId: String, private val zoneId: String, private val origin: String?) {
    val out = ArrayList<MetricObservation>()
    private val zone: ZoneId = ZoneId.of(zoneId)

    fun local(ms: Long): ZonedDateTime = Instant.ofEpochMilli(ms).atZone(zone)

    fun day(ms: Long): String = local(ms).toLocalDate().toString()

    /** Úsek začíná večer a končí ještě týž den: noc, která teprve začala. */
    fun startsInEvening(startMs: Long, endMs: Long): Boolean {
        val start = local(startMs)
        return start.hour >= EVENING_HOUR && start.toLocalDate() == local(endMs).toLocalDate()
    }

    /** Den noci: den probuzení; noc načtená ještě před půlnocí patří k následujícímu dni. */
    fun nightDate(startMs: Long, endMs: Long): LocalDate {
        val wake = local(endMs).toLocalDate()
        return if (startsInEvening(startMs, endMs)) wake.plusDays(1) else wake
    }

    @Suppress("LongParameterList") // jeden řádek měření; pojmenované argumenty drží volání čitelná
    fun add(
        type: MetricType,
        start: Long,
        end: Long?,
        value: Double,
        date: String,
        quality: Quality = Quality.OK,
        key: String = date,
        zone: String = zoneId,
        deleted: Boolean = false,
        last: TimedValue? = null,
        from: String? = origin,
    ) {
        if (!value.isFinite()) return
        out += MetricObservation(
            id = GarminDirectIds.of(accountId, type, key),
            provider = Provider.GARMIN_DIRECT,
            accountId = accountId,
            externalId = null,
            type = type,
            startUtcMs = start,
            endUtcMs = end?.coerceAtLeast(start),
            value = value,
            zoneId = zone,
            localDate = date,
            quality = quality,
            deleted = deleted,
            origin = if (last == null) from else WatchWindows.tag(origin, last.value, last.tMs),
        )
    }

    private companion object {
        const val EVENING_HOUR = 18
    }
}
