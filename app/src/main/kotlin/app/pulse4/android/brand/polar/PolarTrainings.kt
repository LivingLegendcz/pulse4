package app.pulse4.android.brand.polar

import app.pulse4.brand.BrandActivity
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import com.polar.sdk.api.model.trainingsession.PolarExercise
import com.polar.sdk.api.model.trainingsession.PolarTrainingSession
import fi.polar.remote.representation.protobuf.ExerciseRouteSamples2.PbExerciseRouteSamples2
import fi.polar.remote.representation.protobuf.ExerciseSamples2.PbExerciseSamples2
import fi.polar.remote.representation.protobuf.ExerciseSamples2.PbExerciseIntervalledSample2List
import fi.polar.remote.representation.protobuf.Types.PbDuration
import fi.polar.remote.representation.protobuf.Types.PbLocalDateTime
import fi.polar.remote.representation.protobuf.Types.PbSampleType
import fi.polar.remote.representation.protobuf.Types.PbSystemDateTime
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TreeMap
import kotlin.math.roundToInt

/** Trénink Polaru ze souborů v hodinkách: souhrn, tep, tempo, kadence, výška a trasa. */
internal object PolarTrainings {
    private val PATH = Regex("/U/0/(\\d{8})/E/(\\d{6})/")
    private const val KMH_PER_MPS = 3.6
    private const val NANO = 1e-9
    private const val MS = 1_000L
    private const val NS_PER_MS = 1_000_000
    private const val CM_PER_M = 100.0
    private const val MM_PER_M = 1_000.0

    /** Čísla sportů, která knihovna pojmenovává. Ostatní uloží aplikace jako „Ostatní“ a číslo zapíše do diagnostiky. */
    private val SPORTS = mapOf(1L to Sport.RUNNING, 2L to Sport.CYCLING)

    /** Složka tréninku v hodinkách je jeho začátek, takže se nemění. */
    fun externalId(path: String): String? = PATH.find(path)?.let { it.groupValues[1] + it.groupValues[2] }

    fun activity(externalId: String, s: PolarTrainingSession, account: String, zone: String): BrandActivity? {
        val summary = s.sessionSummary ?: return null
        val exercises = s.exercises.sortedBy { it.index }.filter { it.exerciseSummary != null }
        val bases = exercises.mapNotNull { it.exerciseSummary }
        val startMs = utc(summary.start, zone)
        val pausesMs = exercises.sumOf { e -> pauses(e).sumOf { it.second } }
        val exerciseMs = bases.sumOf { ms(it.duration) }
        val movingMs = if (summary.hasDuration()) ms(summary.duration) else exerciseMs
        val totalMs = if (summary.hasEnd()) utc(summary.end, zone) - startMs else movingMs + pausesMs
        val ids = (bases.map { it.sport.value } + listOfNotNull(summary.sport.value.takeIf { summary.hasSport() && bases.isEmpty() })).distinct()
        (ids - SPORTS.keys).forEach { PLog.i("PolarDriver") { "sport id $it has no name" } }
        val track = exercises.flatMap { track(it, zone) }.sortedBy { it.tMs }
        fun total(value: (Int) -> Double?): Double? = bases.indices.mapNotNull(value).takeIf { it.isNotEmpty() }?.sum()
        val activity = Activity(
            id = "", provider = Provider.POLAR_DIRECT, accountId = account, externalId = externalId,
            sport = ids.singleOrNull()?.let(SPORTS::get) ?: Sport.OTHER,
            startUtcMs = startMs, zoneId = zone, totalTimeS = maxOf(totalMs, movingMs) / MS.toDouble(), movingTimeS = movingMs / MS.toDouble(),
            distanceM = (if (summary.hasDistance()) summary.distance.toDouble() else total { i -> bases[i].takeIf { it.hasDistance() }?.distance?.toDouble() })?.takeIf { it > 0 },
            ascentM = total { i -> bases[i].takeIf { it.hasAscent() }?.ascent?.toDouble() },
            descentM = total { i -> bases[i].takeIf { it.hasDescent() }?.descent?.toDouble() },
            avgHeartRate = summary.heartRate.average.takeIf { it > 0 }, maxHeartRate = summary.heartRate.maximum.takeIf { it > 0 },
            caloriesKcal = summary.calories.takeIf { it > 0 }?.toDouble(),
            title = summary.sessionName.text.trim().takeIf { summary.hasSessionName() && it.isNotEmpty() },
            garminType = ActivityKinds.MULTISPORT.takeIf { ids.size > 1 },
        )
        return BrandActivity(activity, track)
    }

    /** Začátek pauzy v čase bez pauz a její délka, obojí v ms. */
    private fun pauses(e: PolarExercise): List<Pair<Long, Long>> = e.samples?.pauseTimesList.orEmpty().map { ms(it.startTime) to ms(it.duration) }

    private fun track(e: PolarExercise, zone: String): List<TrackPoint> {
        val base = e.exerciseSummary ?: return emptyList()
        val start = utc(base.start, zone)
        val pauses = pauses(e)
        val limit = ms(base.duration) + MS
        val points = TreeMap<Long, TrackPoint>()
        fun put(atMs: Long, change: TrackPoint.() -> TrackPoint) {
            val second = atMs / MS * MS
            points[second] = (points[second] ?: TrackPoint(second)).change()
        }
        // Vzorky běží jen mimo pauzy; delší řada než samotný trénink pauzy už obsahuje.
        fun at(offsetMs: Long, lastMs: Long) = start + offsetMs + if (lastMs > limit) 0 else pauses.sumOf { (from, length) -> if (from < offsetMs) length else 0 }
        fun <T> series(values: List<T>, stepMs: Long, offline: (Int) -> Boolean, change: TrackPoint.(T) -> TrackPoint) =
            values.forEachIndexed { i, v -> if (!offline(i)) put(at(i * stepMs, (values.size - 1) * stepMs)) { change(v) } }

        e.samples?.let { s ->
            val step = ms(s.recordingInterval).coerceAtLeast(1)
            fun ranges(list: List<Pair<Int, Int>>) = { i: Int -> list.any { i in it.first..it.second } }
            series(s.heartRateSamplesList, step, ranges(s.heartRateOfflineList.map { it.startIndex to it.stopIndex })) { withHeartRate(it) }
            series(s.cadenceSamplesList, step, ranges(s.cadenceOfflineList.map { it.startIndex to it.stopIndex })) { copy(cadence = it) }
            series(s.altitudeSamplesList, step, ranges(s.altitudeOfflineList.map { it.startIndex to it.stopIndex })) { copy(elevationM = it.toDouble()) }
            series(s.speedSamplesList, step, ranges(s.speedOfflineList.map { it.startIndex to it.stopIndex })) { copy(speedMps = it / KMH_PER_MPS) }
            series(s.distanceSamplesList, step, ranges(s.distanceOfflineList.map { it.startIndex to it.stopIndex })) { copy(distanceM = it.toDouble()) }
        }
        e.samplesAdvanced?.let { advanced ->
            fun read(type: PbSampleType, deltas: (PbExerciseIntervalledSample2List) -> List<Int>, change: TrackPoint.(Double) -> TrackPoint) =
                advanced.exerciseIntervalledSample2ListList.filter { it.sampleType == type }.forEach { l ->
                    series(decode(l, type, deltas(l)), l.recordingIntervalMs.toLong().coerceAtLeast(1), { false }, change)
                }
            read(PbSampleType.SAMPLE_TYPE_HEART_RATE, { it.heartRateSamplesList }) { withHeartRate(it.roundToInt()) }
            read(PbSampleType.SAMPLE_TYPE_CADENCE, { it.cadenceSamplesList }) { copy(cadence = it.roundToInt()) }
            read(PbSampleType.SAMPLE_TYPE_SPEED, { it.speedSamplesList }) { copy(speedMps = it / KMH_PER_MPS) }
            read(PbSampleType.SAMPLE_TYPE_DISTANCE, { it.distanceSamplesList }) { copy(distanceM = it) }
        }
        val advancedRoute = e.routeAdvanced?.takeIf { it.latitudeCount > 0 }?.let(::route2)
        if (advancedRoute != null) {
            advancedRoute.forEach { p -> put(p.atMs) { at(p) } }
        } else e.route?.let { r ->
            val last = r.durationList.lastOrNull()?.toLong() ?: 0
            for (i in 0 until minOf(r.durationCount, r.latitudeCount, r.longitudeCount)) {
                val p = Position(at(r.getDuration(i).toLong(), last), r.getLatitude(i), r.getLongitude(i), r.gpsAltitudeList.getOrNull(i)?.toDouble())
                put(p.atMs) { at(p) }
            }
        }
        return points.values.toList()
    }

    private fun TrackPoint.withHeartRate(bpm: Int) = if (bpm > 0) copy(heartRate = bpm) else this

    /** Nadmořská výška z tlakoměru má přednost před GPS. */
    private fun TrackPoint.at(p: Position) =
        if (p.lat == 0.0 && p.lon == 0.0) this else copy(lat = p.lat, lon = p.lon, elevationM = elevationM ?: p.altitudeM)

    private class Position(val atMs: Long, val lat: Double, val lon: Double, val altitudeM: Double?)

    /** Řada uložená jako rozdíly od posledního záchytného bodu; v záchytném bodě platí jeho hodnota. */
    private fun decode(l: PbExerciseIntervalledSample2List, type: PbSampleType, deltas: List<Int>): List<Double> {
        val syncs = l.syncPointList.associateBy { it.index }
        var value = 0.0
        var granularity = 1.0
        return deltas.mapIndexed { i, delta ->
            value += delta / granularity
            syncs[i]?.let { p ->
                when (type) {
                    PbSampleType.SAMPLE_TYPE_HEART_RATE -> if (p.hasHeartRateSample()) value = p.heartRateSample.toDouble()
                    PbSampleType.SAMPLE_TYPE_CADENCE -> if (p.hasCadenceSample()) value = p.cadenceSample.toDouble()
                    PbSampleType.SAMPLE_TYPE_SPEED -> {
                        if (p.hasSpeedSample()) value = p.speedSample.toDouble()
                        granularity = p.speedSampleGranularity.coerceAtLeast(1).toDouble()
                    }
                    else -> {
                        if (p.hasDistanceSample()) value = p.distanceSample.toDouble()
                        granularity = p.distanceSampleGranularity.coerceAtLeast(1).toDouble()
                    }
                }
            }
            value
        }
    }

    private fun route2(r: PbExerciseRouteSamples2): List<Position> {
        val syncs = r.syncPointList.associateBy { it.index }
        var lat = 0.0
        var lon = 0.0
        var altitude = 0.0
        var time = 0L
        var coordinate = 0.0
        var tick = MS
        var height = 1.0
        return (0 until minOf(r.latitudeCount, r.longitudeCount, r.timestampCount)).map { i ->
            lat += r.getLatitude(i) * coordinate
            lon += r.getLongitude(i) * coordinate
            time += r.getTimestamp(i) * tick
            if (i < r.altitudeCount) altitude += r.getAltitude(i) * height
            syncs[i]?.let { p ->
                if (p.hasLocation()) {
                    lat = p.location.latitude
                    lon = p.location.longitude
                }
                if (p.hasGpsDateTime()) time = utc(p.gpsDateTime)
                if (p.hasAltitude()) altitude = p.altitude / CM_PER_M
                coordinate = p.coordinateGranularity * NANO
                tick = p.timestampGranularity.toLong()
                height = p.altitudeGranularity / MM_PER_M
            }
            Position(time, lat, lon, altitude.takeIf { r.altitudeCount > 0 })
        }
    }

    private fun ms(d: PbDuration): Long = ((d.hours * 60L + d.minutes) * 60L + d.seconds) * MS + d.millis

    private fun utc(t: PbLocalDateTime, zone: String): Long {
        val local = LocalDateTime.of(t.date.year, t.date.month, t.date.day, t.time.hour, t.time.minute, t.time.seconds, t.time.millis * NS_PER_MS)
        return (if (t.hasTimeZoneOffset()) local.toInstant(ZoneOffset.ofTotalSeconds(t.timeZoneOffset * 60)) else local.atZone(ZoneId.of(zone)).toInstant()).toEpochMilli()
    }

    private fun utc(t: PbSystemDateTime): Long =
        LocalDateTime.of(t.date.year, t.date.month, t.date.day, t.time.hour, t.time.minute, t.time.seconds, t.time.millis * NS_PER_MS).toInstant(ZoneOffset.UTC).toEpochMilli()
}
