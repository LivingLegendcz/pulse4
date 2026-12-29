package app.pulse4.withings

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.Activity
import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Sport
import app.pulse4.domain.TimeRules
import app.pulse4.domain.tr
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Datové modely, parsery a mappery pro hodinky a spánkové senzory Withings
 * (ScanWatch, ScanWatch 2, Nova, Steel HR, Sleep Analyzer), které vrací web Withings:
 * - `v2/measure?action=getactivity` (denní aktivita: kroky, kalorie, vzdálenost, tep),
 * - `v2/activity?action=getbyuserid` (noci i tréninky v jednom seznamu `series`).
 *
 * Názvy polí v `data` jsou stejné jako v oficiálním OAuth API, web má navíc `subcategory`, `completed` a skóre
 * spánku i jako objekt `sleep_score.score`. Chybějící nebo prázdná odpověď je prázdný seznam (účet bez hodinek).
 */
@Serializable
data class WithingsDailyActivity(
    val date: String,
    val timezone: String? = null,
    val deviceId: String? = null,
    val steps: Int? = null,
    val distanceM: Double? = null,
    val elevationM: Double? = null,
    val caloriesKcal: Double? = null,
    val totalCaloriesKcal: Double? = null,
    val softDurationS: Int? = null,
    val moderateDurationS: Int? = null,
    val intenseDurationS: Int? = null,
    val activeDurationS: Int? = null,
    val hrAverage: Int? = null,
    val hrMin: Int? = null,
    val hrMax: Int? = null,
    val hrZone0S: Int? = null,
    val hrZone1S: Int? = null,
    val hrZone2S: Int? = null,
    val hrZone3S: Int? = null,
)

@Serializable
data class WithingsSleepSummary(
    val id: Long,
    val date: String,
    val startDateSec: Long,
    val endDateSec: Long,
    val timezone: String? = null,
    val model: Int? = null,
    val deviceId: String? = null,
    val totalSleepTimeS: Int? = null,
    val totalTimeInBedS: Int? = null,
    val deepSleepDurationS: Int? = null,
    val lightSleepDurationS: Int? = null,
    val remSleepDurationS: Int? = null,
    val awakeDurationS: Int? = null,
    val wakeupCount: Int? = null,
    val sleepScore: Int? = null,
    val sleepEfficiency: Int? = null,
    val hrAverage: Int? = null,
    val hrMin: Int? = null,
    val hrMax: Int? = null,
    val rrAverage: Int? = null,
    val rrMin: Int? = null,
    val rrMax: Int? = null,
    val snoringDurationS: Int? = null,
    val apneaHypopneaIndex: Double? = null,
)

@Serializable
data class WithingsWorkout(
    val id: Long,
    val category: Int,
    val startDateSec: Long,
    val endDateSec: Long,
    val date: String? = null,
    val timezone: String? = null,
    val model: Int? = null,
    val deviceId: String? = null,
    val caloriesKcal: Double? = null,
    val manualCaloriesKcal: Double? = null,
    val effectiveDurationS: Double? = null,
    val pauseDurationS: Double? = null,
    val intensity: Int? = null,
    val steps: Int? = null,
    val distanceM: Double? = null,
    val manualDistanceM: Double? = null,
    val elevationM: Double? = null,
    val hrAverage: Int? = null,
    val hrMin: Int? = null,
    val hrMax: Int? = null,
    val hrZone0S: Double? = null,
    val hrZone1S: Double? = null,
    val hrZone2S: Double? = null,
    val hrZone3S: Double? = null,
    val spo2Average: Double? = null,
    val poolLaps: Int? = null,
    val strokes: Int? = null,
    val poolLengthM: Double? = null,
)

object WithingsWatchFields {
    const val ACTIVITY_DATA_FIELDS =
        "steps,distance,elevation,soft,moderate,intense,active,calories,totalcalories,hr_average,hr_min,hr_max,hr_zone_0,hr_zone_1,hr_zone_2,hr_zone_3"
}

/**
 * Převod oficiálních číselných kategorií Withings (`subcategory`, v oficiálním API `category`)
 * na doménový [Sport] a český název aktivity.
 */
object WithingsWorkoutCategory {
    fun toSport(category: Int): Sport = when (category) {
        1, 307 -> Sport.WALKING
        2, 308 -> Sport.RUNNING
        3 -> Sport.HIKING
        5, 6, 272 -> Sport.CYCLING
        7 -> Sport.SWIMMING
        16, 17, 19 -> Sport.STRENGTH
        else -> Sport.OTHER
    }

    fun czechTitle(category: Int): String = when (category) {
        1 -> tr("Chůze", "Walking")
        2 -> tr("Běh", "Running")
        3 -> tr("Turistika", "Hiking")
        4 -> tr("Bruslení", "Skating")
        5 -> "BMX"
        6 -> tr("Cyklistika", "Cycling")
        7 -> tr("Plavání", "Swimming")
        8 -> tr("Surfování", "Surfing")
        9 -> "Kitesurfing"
        10 -> "Windsurfing"
        11 -> "Bodyboarding"
        12 -> tr("Tenis", "Tennis")
        13 -> tr("Stolní tenis", "Table tennis")
        14 -> "Squash"
        15 -> "Badminton"
        16 -> tr("Posilování", "Strength training")
        17 -> tr("Kalistenika", "Calisthenics")
        18 -> tr("Eliptický trenažér", "Elliptical trainer")
        19 -> "Pilates"
        20 -> tr("Basketbal", "Basketball")
        21 -> tr("Fotbal", "Football")
        22 -> tr("Americký fotbal", "American football")
        23 -> tr("Ragby", "Rugby")
        24 -> tr("Volejbal", "Volleyball")
        25 -> tr("Vodní pólo", "Water polo")
        26 -> tr("Jízda na koni", "Horse riding")
        27 -> "Golf"
        28 -> tr("Jóga", "Yoga")
        29 -> tr("Tanec", "Dancing")
        30 -> tr("Box", "Boxing")
        31 -> tr("Šerm", "Fencing")
        32 -> tr("Zápas", "Wrestling")
        33 -> tr("Bojová umění", "Martial arts")
        34 -> tr("Lyžování", "Skiing")
        35 -> "Snowboarding"
        36 -> tr("Ostatní aktivita", "Other activity")
        187 -> tr("Veslování", "Rowing")
        188 -> "Zumba"
        191 -> "Baseball"
        192 -> tr("Házená", "Handball")
        193 -> tr("Pozemní hokej", "Field hockey")
        194 -> tr("Lední hokej", "Ice hockey")
        195 -> tr("Lezení", "Climbing")
        196 -> tr("Lední bruslení", "Ice skating")
        272 -> tr("Indoor cyklistika", "Indoor cycling")
        307 -> tr("Chůze uvnitř", "Indoor walking")
        308 -> tr("Běžecký pás", "Treadmill")
        else -> tr("Withings aktivita (#$category)", "Withings activity (#$category)")
    }
}

object WithingsWatchParser {
    fun parseDailyActivities(body: JsonObject): List<WithingsDailyActivity> {
        val arr = (body["activities"] as? JsonArray)
            ?: (body["series"] as? JsonArray)
            ?: return emptyList()
        return arr.mapNotNull { elem ->
            val o = elem as? JsonObject ?: return@mapNotNull null
            if (o["is_missing"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
            val date = o["date"]?.jsonPrimitive?.contentOrNull?.take(10)
                ?.takeIf { it.matches(DATE_REGEX) }
                ?: return@mapNotNull null
            val data = (o["data"] as? JsonObject) ?: o
            WithingsDailyActivity(
                date = date,
                timezone = o["timezone"]?.jsonPrimitive?.contentOrNull,
                deviceId = o["deviceid"]?.jsonPrimitive?.contentOrNull
                    ?: o["hash_deviceid"]?.jsonPrimitive?.contentOrNull,
                steps = data["steps"]?.jsonPrimitive?.intOrNull,
                distanceM = data["distance"]?.jsonPrimitive?.doubleOrNull,
                elevationM = data["elevation"]?.jsonPrimitive?.doubleOrNull,
                caloriesKcal = data["calories"]?.jsonPrimitive?.doubleOrNull,
                totalCaloriesKcal = data["totalcalories"]?.jsonPrimitive?.doubleOrNull,
                softDurationS = data["soft"]?.jsonPrimitive?.intOrNull,
                moderateDurationS = data["moderate"]?.jsonPrimitive?.intOrNull,
                intenseDurationS = data["intense"]?.jsonPrimitive?.intOrNull,
                activeDurationS = data["active"]?.jsonPrimitive?.intOrNull,
                hrAverage = data["hr_average"]?.jsonPrimitive?.intOrNull,
                hrMin = data["hr_min"]?.jsonPrimitive?.intOrNull,
                hrMax = data["hr_max"]?.jsonPrimitive?.intOrNull,
                hrZone0S = data["hr_zone_0"]?.jsonPrimitive?.intOrNull,
                hrZone1S = data["hr_zone_1"]?.jsonPrimitive?.intOrNull,
                hrZone2S = data["hr_zone_2"]?.jsonPrimitive?.intOrNull,
                hrZone3S = data["hr_zone_3"]?.jsonPrimitive?.intOrNull,
            )
        }
    }

    /** Druh záznamu v `series`: web ho posílá v `subcategory`, oficiální API v `category`. */
    private fun kind(o: JsonObject): Int? = int(o, "subcategory") ?: int(o, "category")

    /** Noc: druh [SLEEP_KIND] nebo fáze spánku v datech (druh může chybět). */
    internal fun isSleep(o: JsonObject): Boolean =
        kind(o) == SLEEP_KIND || SLEEP_STAGE_FIELDS.any { it in ((o["data"] as? JsonObject) ?: o) }

    /** Dokončené a nesmazané záznamy; rozepsaná noc by se uložila s neúplnými hodnotami. */
    private fun finishedSeries(body: JsonObject): List<JsonObject> =
        (body["series"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filterNot { flag(it, "completed") == false || flag(it, "deleted") == true }

    private fun int(o: JsonObject, key: String): Int? = (o[key] as? JsonPrimitive)?.intOrNull

    private fun flag(o: JsonObject, key: String): Boolean? =
        (o[key] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.intOrNull?.let { n -> n != 0 } }

    private fun sleepScore(o: JsonObject, data: JsonObject): Int? = int(data, "sleep_score")
        ?: int(data, "sleepscore")
        ?: int(o, "sleep_score")
        ?: (o["sleep_score"] as? JsonObject)?.let { int(it, "score") }

    fun parseSleepSummaries(body: JsonObject): List<WithingsSleepSummary> {
        return finishedSeries(body).filter(::isSleep).mapNotNull { o ->
            val start = o["startdate"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val end = o["enddate"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            if (end < start) return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: start
            val tz = o["timezone"]?.jsonPrimitive?.contentOrNull
            val date = o["date"]?.jsonPrimitive?.contentOrNull?.take(10)
                ?.takeIf { it.matches(DATE_REGEX) }
                ?: TimeRules.localDate(end * 1000L, validZone(tz, "UTC")).toString()
            val data = (o["data"] as? JsonObject) ?: o
            val deep = data["deepsleepduration"]?.jsonPrimitive?.intOrNull
            val light = data["lightsleepduration"]?.jsonPrimitive?.intOrNull
            val rem = data["remsleepduration"]?.jsonPrimitive?.intOrNull
            val stageSum = listOfNotNull(deep, light, rem).takeIf { it.isNotEmpty() }?.sum()
            // `asleepduration` a `manual_sleep_duration` platí jen pro noci bez fází; jinak jsou nula a nesmí přebít součet fází.
            val totalSleep = int(data, "total_sleep_time")?.takeIf { it > 0 }
                ?: stageSum?.takeIf { it > 0 }
                ?: int(data, "asleepduration")?.takeIf { it > 0 }
                ?: int(data, "manual_sleep_duration")
            val awake = data["waso"]?.jsonPrimitive?.intOrNull
                ?: data["wakeupduration"]?.jsonPrimitive?.intOrNull
            WithingsSleepSummary(
                id = id,
                date = date,
                startDateSec = start,
                endDateSec = end,
                timezone = tz,
                model = o["model"]?.jsonPrimitive?.intOrNull,
                deviceId = o["deviceid"]?.jsonPrimitive?.contentOrNull
                    ?: o["hash_deviceid"]?.jsonPrimitive?.contentOrNull,
                totalSleepTimeS = totalSleep,
                totalTimeInBedS = data["total_timeinbed"]?.jsonPrimitive?.intOrNull,
                deepSleepDurationS = deep,
                lightSleepDurationS = light,
                remSleepDurationS = rem,
                awakeDurationS = awake,
                wakeupCount = data["wakeupcount"]?.jsonPrimitive?.intOrNull,
                sleepScore = sleepScore(o, data),
                sleepEfficiency = data["sleep_efficiency"]?.jsonPrimitive?.intOrNull,
                hrAverage = data["hr_average"]?.jsonPrimitive?.intOrNull,
                hrMin = data["hr_min"]?.jsonPrimitive?.intOrNull,
                hrMax = data["hr_max"]?.jsonPrimitive?.intOrNull,
                rrAverage = data["rr_average"]?.jsonPrimitive?.intOrNull,
                rrMin = data["rr_min"]?.jsonPrimitive?.intOrNull,
                rrMax = data["rr_max"]?.jsonPrimitive?.intOrNull,
                snoringDurationS = data["snoring"]?.jsonPrimitive?.intOrNull,
                apneaHypopneaIndex = data["apnea_hypopnea_index"]?.jsonPrimitive?.doubleOrNull,
            )
        }
    }

    fun parseWorkouts(body: JsonObject): List<WithingsWorkout> {
        return finishedSeries(body).filterNot { isSleep(it) || kind(it) in NOT_WORKOUT_KINDS }.mapNotNull { o ->
            val start = o["startdate"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val end = o["enddate"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            if (end <= start) return@mapNotNull null
            val category = kind(o) ?: 36
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: start
            val data = (o["data"] as? JsonObject) ?: o
            val pause = data["pause_duration"]?.jsonPrimitive?.doubleOrNull
                ?: data["algo_pause_duration"]?.jsonPrimitive?.doubleOrNull
            WithingsWorkout(
                id = id,
                category = category,
                startDateSec = start,
                endDateSec = end,
                date = o["date"]?.jsonPrimitive?.contentOrNull?.take(10),
                timezone = o["timezone"]?.jsonPrimitive?.contentOrNull,
                model = o["model"]?.jsonPrimitive?.intOrNull,
                deviceId = o["deviceid"]?.jsonPrimitive?.contentOrNull
                    ?: o["hash_deviceid"]?.jsonPrimitive?.contentOrNull,
                caloriesKcal = data["calories"]?.jsonPrimitive?.doubleOrNull,
                manualCaloriesKcal = data["manual_calories"]?.jsonPrimitive?.doubleOrNull,
                effectiveDurationS = data["effduration"]?.jsonPrimitive?.doubleOrNull,
                pauseDurationS = pause,
                intensity = data["intensity"]?.jsonPrimitive?.intOrNull,
                steps = data["steps"]?.jsonPrimitive?.intOrNull,
                distanceM = data["distance"]?.jsonPrimitive?.doubleOrNull,
                manualDistanceM = data["manual_distance"]?.jsonPrimitive?.doubleOrNull,
                elevationM = data["elevation"]?.jsonPrimitive?.doubleOrNull,
                hrAverage = data["hr_average"]?.jsonPrimitive?.intOrNull,
                hrMin = data["hr_min"]?.jsonPrimitive?.intOrNull,
                hrMax = data["hr_max"]?.jsonPrimitive?.intOrNull,
                hrZone0S = data["hr_zone_0"]?.jsonPrimitive?.doubleOrNull,
                hrZone1S = data["hr_zone_1"]?.jsonPrimitive?.doubleOrNull,
                hrZone2S = data["hr_zone_2"]?.jsonPrimitive?.doubleOrNull,
                hrZone3S = data["hr_zone_3"]?.jsonPrimitive?.doubleOrNull,
                spo2Average = data["spo2_average"]?.jsonPrimitive?.doubleOrNull,
                poolLaps = data["pool_laps"]?.jsonPrimitive?.intOrNull,
                strokes = data["strokes"]?.jsonPrimitive?.intOrNull,
                poolLengthM = data["pool_length"]?.jsonPrimitive?.doubleOrNull,
            )
        }
    }

    internal fun validZone(tz: String?, fallback: String): String =
        tz?.takeIf { runCatchingCancellable { ZoneId.of(it) }.isSuccess } ?: fallback

    private const val SLEEP_KIND = 37
    /** 0 žádná aktivita, 127 ladicí záznam spánku, 128 bez aktivity. */
    private val NOT_WORKOUT_KINDS = setOf(0, 127, 128)
    private val SLEEP_STAGE_FIELDS = setOf("lightsleepduration", "deepsleepduration", "remsleepduration", "asleepduration")
    private val DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
}

object WithingsWatchMapper {
    fun mapDailyActivities(
        activities: List<WithingsDailyActivity>,
        userId: String,
        defaultZone: String,
    ): List<MetricObservation> {
        val out = ArrayList<MetricObservation>()
        for (a in activities) {
            val zone = WithingsWatchParser.validZone(a.timezone, defaultZone)
            val localDate = runCatchingCancellable { LocalDate.parse(a.date) }.getOrNull() ?: continue
            val startMs = localDate.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
            val origin = a.deviceId?.let { "withings:activity:$it" } ?: "withings:activity"

            fun emit(suffix: String, type: MetricType, value: Double) {
                if (!value.isFinite()) return
                val ext = "act:${a.date}:$suffix"
                out += MetricObservation(
                    id = ImportKey.of(Provider.WITHINGS_API, userId, ext, listOf(type.name, a.date)),
                    provider = Provider.WITHINGS_API,
                    accountId = userId,
                    externalId = ext,
                    type = type,
                    startUtcMs = startMs,
                    endUtcMs = null,
                    value = value,
                    zoneId = zone,
                    localDate = a.date,
                    quality = Quality.OK,
                    sourceVersion = 1,
                    origin = origin,
                )
            }

            a.steps?.takeIf { it > 0 }?.let { emit("steps", MetricType.STEPS, it.toDouble()) }
            a.hrAverage?.takeIf { it in 30..240 }?.let { emit("hr", MetricType.HEART_RATE, it.toDouble()) }
        }
        return out.distinctBy { it.id }
    }

    fun mapSleepSummaries(
        summaries: List<WithingsSleepSummary>,
        userId: String,
        defaultZone: String,
    ): List<MetricObservation> {
        val out = ArrayList<MetricObservation>()
        for (s in summaries) {
            val zone = WithingsWatchParser.validZone(s.timezone, defaultZone)
            val startMs = s.startDateSec * 1000L
            val endMs = s.endDateSec * 1000L
            val origin = buildString {
                append("withings:sleep")
                s.model?.let { append(":model=").append(it) }
                s.deviceId?.takeIf { it.isNotBlank() }?.let { append(':').append(it) }
            }

            fun emit(suffix: String, type: MetricType, value: Double) {
                if (!value.isFinite()) return
                val ext = "sleep:${s.id}:$suffix"
                out += MetricObservation(
                    id = ImportKey.of(Provider.WITHINGS_API, userId, ext, listOf(type.name, startMs.toString())),
                    provider = Provider.WITHINGS_API,
                    accountId = userId,
                    externalId = ext,
                    type = type,
                    startUtcMs = startMs,
                    endUtcMs = endMs,
                    value = value,
                    zoneId = zone,
                    localDate = s.date,
                    quality = Quality.OK,
                    sourceVersion = 1,
                    origin = origin,
                )
            }

            s.totalSleepTimeS?.takeIf { it > 0 }?.let { emit("dur", MetricType.SLEEP_DURATION, it.toDouble()) }
            s.sleepScore?.takeIf { it in 1..100 }?.let { emit("score", MetricType.SLEEP_SCORE, it.toDouble()) }
            s.deepSleepDurationS?.takeIf { it >= 0 }?.let { emit("deep", MetricType.SLEEP_DEEP, it.toDouble()) }
            s.lightSleepDurationS?.takeIf { it >= 0 }?.let { emit("light", MetricType.SLEEP_LIGHT, it.toDouble()) }
            s.remSleepDurationS?.takeIf { it >= 0 }?.let { emit("rem", MetricType.SLEEP_REM, it.toDouble()) }
            s.awakeDurationS?.takeIf { it >= 0 }?.let { emit("awake", MetricType.SLEEP_AWAKE, it.toDouble()) }
            s.wakeupCount?.takeIf { it >= 0 }?.let { emit("wakecnt", MetricType.SLEEP_AWAKE_COUNT, it.toDouble()) }
            s.rrAverage?.takeIf { it in 5..60 }?.let { emit("rr", MetricType.RESPIRATION, it.toDouble()) }
            val rhr = s.hrMin?.takeIf { it in 30..140 } ?: s.hrAverage?.takeIf { it in 30..140 }
            rhr?.let { emit("rhr", MetricType.RESTING_HEART_RATE, it.toDouble()) }
        }
        return out.distinctBy { it.id }
    }

    fun mapWorkouts(
        workouts: List<WithingsWorkout>,
        userId: String,
        defaultZone: String,
    ): Pair<List<Activity>, List<MetricObservation>> {
        val activities = ArrayList<Activity>(workouts.size)
        val extraObs = ArrayList<MetricObservation>()
        for (w in workouts) {
            val zone = WithingsWatchParser.validZone(w.timezone, defaultZone)
            val startMs = w.startDateSec * 1000L
            val endMs = w.endDateSec * 1000L
            val totalS = (w.endDateSec - w.startDateSec).coerceAtLeast(1L).toDouble()
            val pauseS = w.pauseDurationS?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val movingS = w.effectiveDurationS?.takeIf { it.isFinite() && it > 0.0 }
                ?: (totalS - pauseS).takeIf { it > 0.0 }
                ?: totalS
            val distanceM = w.distanceM?.takeIf { it.isFinite() && it > 0.0 }
                ?: w.manualDistanceM?.takeIf { it.isFinite() && it > 0.0 }
            val caloriesKcal = w.caloriesKcal?.takeIf { it.isFinite() && it > 0.0 }
                ?: w.manualCaloriesKcal?.takeIf { it.isFinite() && it > 0.0 }
            val avgSpeed = if (distanceM != null && movingS > 0.0) distanceM / movingS else null
            val zones = listOf(
                w.hrZone0S?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                w.hrZone1S?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                w.hrZone2S?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                w.hrZone3S?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            ).takeIf { list -> list.any { it > 0.0 } }.orEmpty()

            activities += Activity(
                id = "withings-${w.id}",
                provider = Provider.WITHINGS_API,
                accountId = userId,
                externalId = w.id.toString(),
                sport = WithingsWorkoutCategory.toSport(w.category),
                startUtcMs = startMs,
                zoneId = zone,
                totalTimeS = totalS,
                movingTimeS = movingS,
                distanceM = distanceM,
                ascentM = w.elevationM?.takeIf { it.isFinite() && it >= 0.0 },
                avgHeartRate = w.hrAverage?.takeIf { it in 30..240 },
                maxHeartRate = w.hrMax?.takeIf { it in 30..250 },
                title = WithingsWorkoutCategory.czechTitle(w.category),
                tags = setOf("withings"),
                avgSpeedMps = avgSpeed,
                caloriesKcal = caloriesKcal,
                steps = w.steps?.takeIf { it > 0 },
                hrZoneTimesS = zones,
                totalStrokes = w.strokes?.takeIf { it > 0 },
                poolLengthM = w.poolLengthM?.takeIf { it.isFinite() && it > 0.0 },
            )

            w.spo2Average?.takeIf { it.isFinite() && it in 50.0..100.0 }?.let { spo2 ->
                val ext = "wkt:${w.id}:spo2"
                val date = w.date ?: TimeRules.localDate(startMs, zone).toString()
                extraObs += MetricObservation(
                    id = ImportKey.of(Provider.WITHINGS_API, userId, ext, listOf(MetricType.SPO2.name, startMs.toString())),
                    provider = Provider.WITHINGS_API,
                    accountId = userId,
                    externalId = ext,
                    type = MetricType.SPO2,
                    startUtcMs = startMs,
                    endUtcMs = endMs,
                    value = spo2,
                    zoneId = zone,
                    localDate = date,
                    quality = Quality.OK,
                    sourceVersion = 1,
                    origin = w.deviceId?.let { "withings:workout:$it" } ?: "withings:workout",
                )
            }
        }
        return activities.distinctBy { it.id } to extraObs.distinctBy { it.id }
    }

    internal fun formatYmd(epochMs: Long, zoneId: String): String {
        val zone = runCatchingCancellable { ZoneId.of(zoneId) }.getOrDefault(ZoneId.of("UTC"))
        return Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate().toString()
    }
}
