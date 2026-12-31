package app.pulse4.android.di

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import app.pulse4.domain.PLog
import app.pulse4.domain.TimeRules
import app.pulse4.provider.SyncArea
import app.pulse4.withings.HcDaySteps
import app.pulse4.withings.HcExercise
import app.pulse4.withings.HcHeartWindows
import app.pulse4.withings.HcKind
import app.pulse4.withings.HcPoint
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HcSleepStage
import app.pulse4.withings.HcStage
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import kotlin.reflect.KClass

/** Oprávnění Health Connect k denním údajům. */
internal object HcPermissions {
    val RECORD_OF_KIND: Map<HcKind, KClass<out Record>> = mapOf(
        HcKind.SLEEP to SleepSessionRecord::class,
        HcKind.HEART_RATE to HeartRateRecord::class,
        HcKind.RESTING_HEART_RATE to RestingHeartRateRecord::class,
        HcKind.HRV to HeartRateVariabilityRmssdRecord::class,
        HcKind.STEPS to StepsRecord::class,
        HcKind.ACTIVITIES to ExerciseSessionRecord::class,
    )
    val OF_KIND: Map<HcKind, String> = RECORD_OF_KIND.mapValues { HealthPermission.getReadPermission(it.value) }
    val DISTANCE = HealthPermission.getReadPermission(DistanceRecord::class)
    val CALORIES = HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)

    /** Vzdálenost a kalorie Health Connect ukládá mimo trénink; čtou se jen v jeho čase. */
    val ACTIVITY_DETAILS: Set<String> = setOf(DISTANCE, CALORIES)

    fun kinds(granted: Set<String>): Set<HcKind> = OF_KIND.filterValues { it in granted }.keys

    fun area(kind: HcKind): SyncArea = when (kind) {
        HcKind.SLEEP -> SyncArea.SLEEP
        HcKind.HEART_RATE, HcKind.RESTING_HEART_RATE -> SyncArea.HEART_RATE
        HcKind.HRV -> SyncArea.HRV
        HcKind.STEPS -> SyncArea.STEPS_STRESS
        HcKind.ACTIVITIES -> SyncArea.ACTIVITIES
    }
}

private const val MAX_PAGES = 500

/** Projde všechny stránky záznamů jednoho druhu, volitelně jen od jedné aplikace. */
internal suspend fun <T : Record> HealthConnectClient.readAll(
    type: KClass<T>, range: TimeRangeFilter, origins: Set<DataOrigin> = emptySet(), onRecord: (T) -> Unit,
) {
    var pageToken: String? = null
    var pages = 0
    do {
        val r = readRecords(ReadRecordsRequest(type, range, origins, pageToken = pageToken))
        r.records.forEach(onRecord)
        pageToken = r.pageToken
    } while (pageToken != null && ++pages < MAX_PAGES)
}

internal class HcClientDailyReader(private val client: HealthConnectClient, private val granted: Set<String>) : HcDailyReader {
    override suspend fun newToken(kinds: Set<HcKind>): String =
        client.getChangesToken(ChangesTokenRequest(kinds.mapTo(HashSet()) { HcPermissions.RECORD_OF_KIND.getValue(it) }))

    override suspend fun changes(token: String, zone: String): HcDailyChanges {
        val expired = HcDailyChanges(emptySet(), deletions = false, nextToken = token, hasMore = false, expired = true)
        val r = try {
            client.getChanges(token)
        } catch (e: IllegalArgumentException) {
            // Neplatný token (např. po obnově dat Health Connect) se už nikdy nezplatní: stejná cesta jako vypršení.
            PLog.w("HealthConnect", e) { "daily changes token rejected, re-reading the window" }
            return expired
        }
        if (r.changesTokenExpired) return expired
        val days = HashSet<LocalDate>()
        r.changes.forEach { c ->
            val (from, to) = when (val rec = (c as? UpsertionChange)?.record) {
                is SleepSessionRecord -> rec.startTime to rec.endTime
                is HeartRateRecord -> rec.startTime to rec.endTime
                is StepsRecord -> rec.startTime to rec.endTime
                is ExerciseSessionRecord -> rec.startTime to rec.endTime
                is RestingHeartRateRecord -> rec.time to rec.time
                is HeartRateVariabilityRmssdRecord -> rec.time to rec.time
                else -> return@forEach
            }
            val last = TimeRules.localDate(to.toEpochMilli(), zone)
            var day = TimeRules.localDate(from.toEpochMilli(), zone)
            while (day <= last) { days += day; day = day.plusDays(1) }
        }
        return HcDailyChanges(days, r.changes.any { it is DeletionChange }, r.nextChangesToken, r.hasMore, expired = false)
    }

    private fun range(fromMs: Long, toMs: Long) = TimeRangeFilter.between(Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs))

    override suspend fun sleep(fromMs: Long, toMs: Long): List<HcSleep> = buildList {
        client.readAll(SleepSessionRecord::class, range(fromMs, toMs)) { s ->
            add(
                HcSleep(
                    s.metadata.dataOrigin.packageName, s.startTime.toEpochMilli(), s.endTime.toEpochMilli(), s.endZoneOffset?.totalSeconds,
                    s.stages.map { HcSleepStage(stage(it.stage), it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) },
                ),
            )
        }
    }

    private fun stage(type: Int): HcStage = when (type) {
        SleepSessionRecord.STAGE_TYPE_DEEP -> HcStage.DEEP
        SleepSessionRecord.STAGE_TYPE_LIGHT -> HcStage.LIGHT
        SleepSessionRecord.STAGE_TYPE_REM -> HcStage.REM
        SleepSessionRecord.STAGE_TYPE_SLEEPING -> HcStage.ASLEEP
        SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED, SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> HcStage.AWAKE
        else -> HcStage.OTHER
    }

    override suspend fun heartRate(fromMs: Long, toMs: Long) = HcHeartWindows().also { out ->
        client.readAll(HeartRateRecord::class, range(fromMs, toMs)) { r ->
            r.samples.forEach { s ->
                val at = s.time.toEpochMilli()
                if (at in fromMs until toMs) out.add(r.metadata.dataOrigin.packageName, at, s.beatsPerMinute.toDouble())
            }
        }
    }

    override suspend fun resting(fromMs: Long, toMs: Long): List<HcPoint> = buildList {
        client.readAll(RestingHeartRateRecord::class, range(fromMs, toMs)) {
            add(HcPoint(it.metadata.dataOrigin.packageName, it.time.toEpochMilli(), it.zoneOffset?.totalSeconds, it.beatsPerMinute.toDouble()))
        }
    }

    override suspend fun hrv(fromMs: Long, toMs: Long): List<HcPoint> = buildList {
        client.readAll(HeartRateVariabilityRmssdRecord::class, range(fromMs, toMs)) {
            add(HcPoint(it.metadata.dataOrigin.packageName, it.time.toEpochMilli(), it.zoneOffset?.totalSeconds, it.heartRateVariabilityMillis))
        }
    }

    /** Kroky sčítá Health Connect sám, protože aplikace zapisují i překrývající se úseky. */
    override suspend fun steps(from: LocalDate, to: LocalDate, known: Set<String>): List<HcDaySteps> {
        val range = TimeRangeFilter.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay())
        suspend fun totals(origins: Set<DataOrigin>) =
            client.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(setOf(StepsRecord.COUNT_TOTAL), range, Period.ofDays(1), origins))
        val origins = totals(emptySet()).flatMapTo(LinkedHashSet()) { day -> day.result.dataOrigins.map { it.packageName } } + known
        return origins.take(MAX_ORIGINS).flatMap { origin ->
            totals(setOf(DataOrigin(origin))).mapNotNull { day ->
                day.result[StepsRecord.COUNT_TOTAL]?.let { HcDaySteps(origin, day.startTime.toLocalDate(), it) }
            }
        }
    }

    override suspend fun exercise(fromMs: Long, toMs: Long): List<HcExercise> {
        val sessions = ArrayList<ExerciseSessionRecord>()
        client.readAll(ExerciseSessionRecord::class, range(fromMs, toMs)) { if (it.startTime.toEpochMilli() in fromMs until toMs) sessions += it }
        val metrics = buildSet {
            if (HcPermissions.DISTANCE in granted) add(DistanceRecord.DISTANCE_TOTAL)
            if (HcPermissions.OF_KIND[HcKind.STEPS] in granted) add(StepsRecord.COUNT_TOTAL)
            if (HcPermissions.OF_KIND[HcKind.HEART_RATE] in granted) { add(HeartRateRecord.BPM_AVG); add(HeartRateRecord.BPM_MAX) }
        }
        return sessions.map { s ->
            val origin = setOf(s.metadata.dataOrigin)
            val totals = if (metrics.isEmpty()) null else client.aggregate(AggregateRequest(metrics, TimeRangeFilter.between(s.startTime, s.endTime), origin))
            HcExercise(
                id = s.metadata.id, origin = s.metadata.dataOrigin.packageName, startMs = s.startTime.toEpochMilli(), endMs = s.endTime.toEpochMilli(),
                exerciseType = s.exerciseType, title = s.title, notes = s.notes,
                distanceM = totals?.get(DistanceRecord.DISTANCE_TOTAL)?.inMeters, caloriesKcal = calories(s, origin),
                avgHeartRate = totals?.get(HeartRateRecord.BPM_AVG)?.toInt(), maxHeartRate = totals?.get(HeartRateRecord.BPM_MAX)?.toInt(),
                steps = totals?.get(StepsRecord.COUNT_TOTAL)?.toInt(),
                pausedMs = s.segments.filter { it.segmentType == ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE }
                    .sumOf { it.endTime.toEpochMilli() - it.startTime.toEpochMilli() },
            )
        }
    }

    /** Jen kalorie zapsané k tréninku. Součet od Health Connect by chybějící záznam nahradil odhadem klidového výdeje. */
    private suspend fun calories(s: ExerciseSessionRecord, origin: Set<DataOrigin>): Double? {
        if (HcPermissions.CALORIES !in granted) return null
        var sum = 0.0
        client.readAll(TotalCaloriesBurnedRecord::class, TimeRangeFilter.between(s.startTime, s.endTime), origin) {
            if (it.startTime >= s.startTime.minusSeconds(EDGE_S) && it.endTime <= s.endTime.plusSeconds(EDGE_S)) sum += it.energy.inKilocalories
        }
        return sum.takeIf { it > 0.0 }
    }

    private companion object {
        const val MAX_ORIGINS = 8
        const val EDGE_S = 60L
    }
}
