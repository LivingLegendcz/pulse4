package app.pulse4.garmin.ble

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.TimeRules
import app.pulse4.fit.FitHealth
import app.pulse4.fit.SleepStage
import app.pulse4.fit.TimedValue
import java.time.ZoneId

/**
 * Převod zdravotních dat z FIT souborů hodinek na [MetricObservation] s [Provider.GARMIN_DIRECT].
 *
 * Granularita odpovídá tomu, jak data přicházejí: hodinky dělí monitoring do více souborů a jeden den může být
 * rozložen do několika z nich. Proto se nic, co by se dalo rozbít rozdělením, nepočítá jako denní průměr:
 * - tep, stres, dech a SpO2 se ukládají jako 15minutové průměry (stabilní ID podle začátku okna),
 * - kroky jako denní součet s pravidlem „maximum vyhrává“ (viz [GarminDirectMerge]), protože čítače jsou kumulativní,
 * - klidový tep jako poslední hodnota dne (pole „dnes“; sedmidenní průměr hodinek jen jako odhad, když hodnota dne chybí),
 * - spánek a HRV jako jedna noc (den probuzení), stejně jako u cloudového konektoru.
 */
object GarminDirectMapper {
    const val BUCKET_MS = 15 * 60_000L

    fun map(health: FitHealth, accountId: String, zoneId: String, origin: String?): List<MetricObservation> {
        val out = ArrayList<MetricObservation>()
        fun obs(type: MetricType, start: Long, end: Long?, value: Double, stable: List<String>, localDate: String, quality: Quality = Quality.OK) {
            if (!value.isFinite()) return
            out += MetricObservation(
                id = ImportKey.of(Provider.GARMIN_DIRECT, accountId, null, listOf(type.name) + stable),
                provider = Provider.GARMIN_DIRECT,
                accountId = accountId,
                externalId = null,
                type = type,
                startUtcMs = start,
                endUtcMs = end?.coerceAtLeast(start),
                value = value,
                zoneId = zoneId,
                localDate = localDate,
                quality = quality,
                origin = origin,
            )
        }
        fun day(ms: Long) = TimeRules.localDate(ms, zoneId).toString()

        for ((type, series) in listOf(
            MetricType.HEART_RATE to health.heartRate,
            MetricType.STRESS to health.stress,
            MetricType.BODY_BATTERY to health.bodyBattery,
            MetricType.RESPIRATION to health.respiration,
            MetricType.SPO2 to health.spo2,
        )) {
            for ((bucket, values) in buckets(series)) {
                val last = values.maxOf { it.tMs }
                obs(type, bucket, maxOf(last, bucket + BUCKET_MS - 1), values.map { it.value }.average(), listOf(bucket.toString()), day(bucket))
            }
        }

        // Kroky: kumulativní čítač na typ aktivity, nuluje se o místní půlnoci → maximum za (den, typ), pak součet.
        health.stepSamples.groupBy { day(it.tMs) }.forEach { (date, samples) ->
            val total = samples.groupBy { it.activityType }.values.sumOf { s -> s.maxOf { it.cumulativeSteps } }
            val start = java.time.LocalDate.parse(date).atStartOfDay(ZoneId.of(zoneId)).toInstant().toEpochMilli()
            obs(MetricType.STEPS, start, samples.maxOf { it.tMs }, total.toDouble(), listOf(date), date)
        }

        // Klidový tep: hodnota dne z hodinek. Sedmidenní průměr jen jako odhad pro dny, kdy hodinky hodnotu dne neposlaly.
        val restingByDay = health.restingHeartRate.groupBy { day(it.tMs) }
        restingByDay.forEach { (date, values) ->
            val last = values.maxBy { it.tMs }
            obs(MetricType.RESTING_HEART_RATE, last.tMs, null, last.value, listOf(date), date)
        }
        health.restingHeartRateWeekAverage.groupBy { day(it.tMs) }.filterKeys { it !in restingByDay }.forEach { (date, values) ->
            val last = values.maxBy { it.tMs }
            obs(MetricType.RESTING_HEART_RATE, last.tMs, null, last.value, listOf(date), date, Quality.ESTIMATED)
        }

        mapSleep(health, ::obs, ::day)
        mapHrv(health, ::obs, ::day)
        return out
    }

    private fun mapSleep(
        health: FitHealth,
        obs: (MetricType, Long, Long?, Double, List<String>, String, Quality) -> Unit,
        day: (Long) -> String,
    ) {
        val segs = health.sleep.filter { it.stage != SleepStage.UNMEASURABLE }
        val asleep = segs.filter { it.stage != SleepStage.AWAKE }
        if (asleep.isEmpty()) return
        // Okno spánku: od prvního usnutí do posledního probuzení; probdělé úseky před a po se nepočítají.
        val start = asleep.first().startMs
        val end = asleep.last().endMs
        val inWindow = segs.filter { it.startMs >= start && it.endMs <= end }
        fun sum(stage: SleepStage) = inWindow.filter { it.stage == stage }.sumOf { it.durationS }.toDouble()
        val date = day(end)
        val stable = listOf(date)
        val deep = sum(SleepStage.DEEP)
        val light = sum(SleepStage.LIGHT)
        val rem = sum(SleepStage.REM)
        obs(MetricType.SLEEP_DURATION, start, end, deep + light + rem, stable, date, Quality.OK)
        obs(MetricType.SLEEP_DEEP, start, end, deep, stable, date, Quality.OK)
        obs(MetricType.SLEEP_LIGHT, start, end, light, stable, date, Quality.OK)
        obs(MetricType.SLEEP_REM, start, end, rem, stable, date, Quality.OK)
        obs(MetricType.SLEEP_AWAKE, start, end, sum(SleepStage.AWAKE), stable, date, Quality.OK)
        val awakenings = health.sleepAssessment?.awakeningsCount
            ?: inWindow.zipWithNext().count { (a, b) -> a.stage != SleepStage.AWAKE && b.stage == SleepStage.AWAKE }
        obs(MetricType.SLEEP_AWAKE_COUNT, start, end, awakenings.toDouble(), stable, date,
            if (health.sleepAssessment?.awakeningsCount != null) Quality.OK else Quality.ESTIMATED)
        health.sleepAssessment?.overallScore?.let { obs(MetricType.SLEEP_SCORE, start, end, it.toDouble(), stable, date, Quality.OK) }
    }

    private fun mapHrv(
        health: FitHealth,
        obs: (MetricType, Long, Long?, Double, List<String>, String, Quality) -> Unit,
        day: (Long) -> String,
    ) {
        val samples = health.hrvSamples
        val summary = health.hrvSummary
        val value = summary?.lastNightAvgMs ?: samples.takeIf { it.isNotEmpty() }?.map { it.value }?.average() ?: return
        val start = samples.minOfOrNull { it.tMs } ?: summary?.timestampMs ?: return
        val end = samples.maxOfOrNull { it.tMs } ?: summary?.timestampMs ?: start
        val date = day(summary?.timestampMs ?: end)
        obs(MetricType.HRV, start, end, value, listOf(date), date, if (summary?.lastNightAvgMs != null) Quality.OK else Quality.ESTIMATED)
    }

    private fun buckets(series: List<TimedValue>): Map<Long, List<TimedValue>> =
        series.groupBy { it.tMs - Math.floorMod(it.tMs, BUCKET_MS) }.toSortedMap()
}

/** Slučování s už uloženým pozorováním stejného ID. */
object GarminDirectMerge {
    fun merge(existing: MetricObservation?, incoming: MetricObservation): MetricObservation = when {
        existing == null || existing.deleted -> incoming
        // Kumulativní kroky: starší (dílčí) soubor nesmí přepsat vyšší denní stav z novějšího souboru.
        incoming.type == MetricType.STEPS && existing.value > incoming.value ->
            existing.copy(endUtcMs = maxOf(existing.endUtcMs ?: existing.startUtcMs, incoming.endUtcMs ?: incoming.startUtcMs))
        incoming.type == MetricType.RESTING_HEART_RATE && !restingHeartRateWins(existing, incoming) -> existing
        else -> incoming
    }

    /** Hodnota dne (OK) má přednost před odhadem ze sedmidenního průměru; mezi stejně kvalitními vyhrává pozdější záznam. */
    private fun restingHeartRateWins(existing: MetricObservation, incoming: MetricObservation): Boolean {
        val existingIsDayValue = existing.quality == Quality.OK
        val incomingIsDayValue = incoming.quality == Quality.OK
        return if (existingIsDayValue == incomingIsDayValue) incoming.startUtcMs >= existing.startUtcMs else incomingIsDayValue
    }
}
