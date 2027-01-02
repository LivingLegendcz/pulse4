@file:Suppress("MagicNumber") // převody jednotek

package app.pulse4.suunto.ble

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityLap
import app.pulse4.domain.Provider
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.tr
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.roundToInt

/** Trénink připravený k uložení; účet doplní volající. */
class SuuntoWorkout(val activity: Activity, val track: List<TrackPoint>)

/** Hodnoty jednoho měření v čase, bez objektů na každý vzorek: dlouhá túra jich má statisíce. */
private class Samples {
    private var times = LongArray(256)
    private var values = DoubleArray(256)
    private var sorted = true
    var size = 0
        private set

    fun add(timeMs: Long, value: Double) {
        if (size == times.size) {
            times = times.copyOf(size * 2)
            values = values.copyOf(size * 2)
        }
        sorted = sorted && (size == 0 || times[size - 1] <= timeMs)
        times[size] = timeMs
        values[size++] = value
    }

    /** Každý snímač zapisuje zvlášť, časy proto nejdou přesně po sobě. */
    fun sort() {
        if (sorted) return
        val order = (0 until size).sortedBy { times[it] }
        times = LongArray(size) { times[order[it]] }.also { values = DoubleArray(size) { i -> values[order[i]] } }
        sorted = true
    }

    fun time(i: Int): Long = times[i]
    fun value(i: Int): Double = values[i]
    val allZero: Boolean get() = (0 until size).all { values[it] == 0.0 }

    private fun lastAtOrBefore(timeMs: Long): Int = times.binarySearch(timeMs, 0, size).let {
        var i = if (it >= 0) it else -it - 2
        while (it >= 0 && i + 1 < size && times[i + 1] == timeMs) i++
        i
    }

    /** Poslední hodnota před časem, není-li starší než [MAX_AGE_MS]; s [ahead] jinak i první po něm. */
    fun at(timeMs: Long, ahead: Boolean = false): Double? {
        val i = lastAtOrBefore(timeMs)
        return when {
            i >= 0 && timeMs - times[i] <= MAX_AGE_MS -> values[i]
            ahead && i + 1 < size && times[i + 1] - timeMs <= MAX_AGE_MS -> values[i + 1]
            else -> null
        }
    }

    /** Oprava výšky: hodinky po několika minutách srovnají tlakoměr podle GPS, starší hodnoty posuneme také, jinak by v profilu byl schod. */
    fun shiftBefore(timeMs: Long, by: Double) {
        var i = 0
        while (i < size && times[i] < timeMs) values[i++] += by
    }

    private companion object {
        const val MAX_AGE_MS = 10_000L
    }
}

/** Složí trénink z toho, co o něm hodinky poslaly: tabulky polí, souhrnu a zabalených dat. */
@Suppress("TooManyFunctions") // krátké převody jednotek
internal class SuuntoWorkoutReader(
    private val id: Long,
    descriptors: ByteArray,
    summary: ByteArray,
    data: ByteArray,
    private val provider: Provider,
    private val zone: ZoneId,
) {
    private val table = SbemTable(descriptors)
    private var header: Map<String, Double> = emptyMap()
    private var offsetMin = 0
    private var total: Map<String, Double> = emptyMap()
    private val laps = ArrayList<Pair<Long, Map<String, Double>>>()

    private val samples = FIELDS.associateWith { Samples() }
    private val pauses = Samples()
    private val corrections = Samples()

    init {
        table.read(summary) { time, offset, values ->
            when (values["Windows.Window.Type"]?.toInt()) {
                null -> if ("Header.Duration" in values) {
                    header = HashMap(values)
                    offsetMin = offset ?: 0
                }
                WHOLE -> total = HashMap(values)
                in LAP_KINDS -> laps += (time ?: 0L) to HashMap(values)
            }
        }
        if (header.isEmpty()) throw SuuntoException(tr("Trénink $id nemá souhrn.", "Workout $id has no summary."))
        table.read(unpack(data)) { time, _, values ->
            if (time == null) return@read
            for ((name, series) in samples) values[name]?.let { series.add(time, it) }
            values["Sample.Events.Array.Pause.State"]?.let { pauses.add(time, it) }
            values["Sample.Events.Array.Altitude.AltitudeOffset"]?.let { corrections.add(time, it) }
        }
        (samples.values + pauses + corrections).forEach(Samples::sort)
        for (i in 0 until corrections.size) series(ALTITUDE).shiftBefore(corrections.time(i), corrections.value(i))
    }

    private fun series(name: String): Samples = samples.getValue(name)
    private fun head(name: String): Double? = header["Header.$name"]?.takeIf(Double::isFinite)
    private fun above(name: String): Double? = head(name)?.takeIf { it > 0 }
    private fun window(name: String, from: Map<String, Double> = total): Double? = from["Windows.Window.$name"]?.takeIf(Double::isFinite)
    private fun positive(name: String, from: Map<String, Double> = total): Double? = window(name, from)?.takeIf { it > 0 }
    private fun bpm(hz: Double?): Int? = hz?.let { (it * 60).roundToInt() }?.takeIf { it in 25..250 }

    private val startMs = head("DateTime")?.toLong() ?: (id * 1000)
    private val sportId = head("ActivityType")?.toInt() ?: 0
    private val stepsPerTurn = if (SuuntoSports.onFoot(sportId)) 2 else 1

    /** Poslední čas v datech; podle něj se pozná nedokončený přenos. */
    fun reachesEnd(): Boolean {
        val last = samples.values.filter { it.size > 0 }.maxOfOrNull { it.time(it.size - 1) } ?: return true
        return last >= startMs + (((head("Duration") ?: 0.0) * 1000).toLong()) - END_SLACK_MS
    }

    fun read(): SuuntoWorkout {
        val track = track()
        val elapsed = head("Duration") ?: 0.0
        val active = (elapsed - (head("PauseDuration") ?: 0.0)).coerceAtLeast(0.0)
        val rates = track.mapNotNull { it.heartRate }
        return SuuntoWorkout(
            Activity(
                id = "suunto-$id",
                provider = provider,
                accountId = "",
                externalId = id.toString(),
                sport = SuuntoSports.sport(sportId),
                garminType = SuuntoSports.kind(sportId),
                startUtcMs = startMs,
                zoneId = zoneId(),
                totalTimeS = elapsed,
                movingTimeS = active,
                distanceM = above("Distance"),
                ascentM = head("Ascent"),
                descentM = head("Descent"),
                minElevationM = track.mapNotNull { it.elevationM }.minOrNull(),
                maxElevationM = track.mapNotNull { it.elevationM }.maxOrNull(),
                avgHeartRate = bpm(window("HR.Avg")) ?: rates.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
                maxHeartRate = bpm(window("HR.Max")) ?: rates.maxOrNull(),
                avgSpeedMps = positive("Speed.Avg"),
                maxSpeedMps = positive("Speed.Max"),
                caloriesKcal = above("Energy")?.let { it / JOULES_PER_KCAL },
                steps = above("StepCount")?.toInt(),
                avgCadence = cadence(total, "Avg"),
                maxCadence = cadence(total, "Max"),
                avgPowerW = positive("Power.Avg"),
                maxPowerW = positive("Power.Max"),
                avgGroundContactTimeMs = above("GroundContactTime.Avg")?.let { it * 1000 },
                avgVerticalOscillationCm = above("VerticalOscillation.Avg")?.let { it * 100 },
                aerobicTrainingEffect = above("PeakTrainingEffect"),
                hrZoneTimesS = (1..5).mapNotNull { head("HrZones.Zone${it}Duration") }.takeIf { it.size == 5 && it.sum() > 0 }.orEmpty(),
                poolLengthM = above("PoolLength"),
                laps = laps(),
            ),
            track,
        )
    }

    /** Místní čas tréninku podle hodinek. Zóna telefonu se použije, jen když v té době platil stejný posun. */
    private fun zoneId(): String {
        val offset = ZoneOffset.ofTotalSeconds(offsetMin.takeIf { abs(it) <= 18 * 60 }?.times(60) ?: 0)
        return if (zone.rules.getOffset(Instant.ofEpochMilli(startMs)) == offset) zone.id else offset.id
    }

    private fun cadence(from: Map<String, Double>, kind: String): Double? = positive("Cadence.$kind", from)?.let { it * 60 * stepsPerTurn }

    /** Poloha určuje body trasy; kde GPS chybí (hala, tunel), vede záznam tep. Během pauzy hodinky měří dál, ty body vynecháme. */
    @Suppress("CyclomaticComplexMethod") // jeden řádek na měřenou hodnotu
    private fun track(): List<TrackPoint> {
        val lat = series(LATITUDE)
        val lon = series(LONGITUDE)
        val heart = series(HEART)
        // Bez snímače hodinky píšou kadenci i výkon celou dobu jako nulu.
        val cadence = series(CADENCE).takeUnless { it.allZero }
        val power = series(POWER).takeUnless { it.allZero }
        val out = ArrayList<TrackPoint>(maxOf(lat.size, heart.size))
        fun add(t: Long, at: Int?) {
            if (t < startMs - EARLY_MS || paused(t) || out.lastOrNull()?.tMs == t) return
            out += TrackPoint(
                tMs = t,
                lat = at?.let { Math.toDegrees(lat.value(it)) },
                lon = at?.let { Math.toDegrees(lon.value(it)) },
                elevationM = series(ALTITUDE).at(t, ahead = true) ?: series(GPS_ALTITUDE).at(t),
                heartRate = bpm(heart.at(t)),
                speedMps = series(SPEED).at(t),
                cadence = cadence?.at(t)?.let { (it * 60 * stepsPerTurn).roundToInt() },
                powerW = power?.at(t)?.roundToInt(),
                distanceM = series(DISTANCE).at(t),
                verticalOscillationCm = series(OSCILLATION).at(t)?.let { it * 100 }?.takeIf { it > 0 },
                groundContactTimeMs = series(CONTACT).at(t)?.let { it * 1000 }?.takeIf { it > 0 },
            )
        }
        val positions = minOf(lat.size, lon.size)
        var beat = 0
        for (i in 0..positions) {
            val until = if (i < positions) lat.time(i) - GPS_GAP_MS else Long.MAX_VALUE
            val from = if (i > 0) lat.time(i - 1) + GPS_GAP_MS else Long.MIN_VALUE
            while (beat < heart.size && heart.time(beat) < until) {
                if (heart.time(beat) > from) add(heart.time(beat), null)
                beat++
            }
            if (i < positions) add(lat.time(i), i)
        }
        return out
    }

    private fun paused(timeMs: Long): Boolean {
        var state = false
        for (i in 0 until pauses.size) {
            if (pauses.time(i) > timeMs) break
            state = pauses.value(i) != 0.0
        }
        return state
    }

    /** Souhrn kola má čas jeho konce. */
    private fun laps(): List<ActivityLap> = laps.filter { it.first > 0 }.sortedBy { it.first }.mapIndexedNotNull { i, (endMs, lap) ->
        val duration = positive("Duration", lap) ?: return@mapIndexedNotNull null
        ActivityLap(
            index = i + 1,
            startUtcMs = endMs - (duration * 1000).toLong(),
            endUtcMs = endMs,
            durationS = duration,
            distanceM = positive("Distance", lap),
            avgHeartRate = bpm(window("HR.Avg", lap)),
            maxHeartRate = bpm(window("HR.Max", lap)),
            avgSpeedMps = positive("Speed.Avg", lap),
            maxSpeedMps = positive("Speed.Max", lap),
            ascentM = window("Ascent", lap),
            descentM = window("Descent", lap),
            avgCadence = cadence(lap, "Avg"),
            avgPowerW = positive("Power.Avg", lap)?.roundToInt(),
            caloriesKcal = positive("Energy", lap)?.let { it / JOULES_PER_KCAL },
        )
    }

    private companion object {
        const val LATITUDE = "Sample.Latitude"
        const val LONGITUDE = "Sample.Longitude"
        const val ALTITUDE = "Sample.Altitude"
        const val GPS_ALTITUDE = "Sample.GPSAltitude"
        const val HEART = "Sample.HR"
        const val SPEED = "Sample.Speed"
        const val CADENCE = "Sample.Cadence"
        const val POWER = "Sample.Power"
        const val DISTANCE = "Sample.Distance"
        const val OSCILLATION = "Sample.VerticalOscillation"
        const val CONTACT = "Sample.GroundContactTime"
        val FIELDS = listOf(LATITUDE, LONGITUDE, ALTITUDE, GPS_ALTITUDE, HEART, SPEED, CADENCE, POWER, DISTANCE, OSCILLATION, CONTACT)

        /** Druhy souhrnů: celek, kolo, automatické kolo, interval. */
        const val WHOLE = 0
        val LAP_KINDS = setOf(2, 3, 5)

        const val EARLY_MS = 5_000L
        const val GPS_GAP_MS = 3_000L
        const val END_SLACK_MS = 120_000L
    }
}

internal const val JOULES_PER_KCAL = 4184.0
