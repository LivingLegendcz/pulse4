package app.pulse4.withings

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityCopies
import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TimeRules
import app.pulse4.domain.Tr
import app.pulse4.domain.WatchWindows
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Druhy údajů, které se z Health Connect čtou po dnech; každý má v Health Connect vlastní oprávnění. */
enum class HcKind(val types: Set<MetricType>) {
    SLEEP(
        setOf(
            MetricType.SLEEP_DURATION, MetricType.SLEEP_DEEP, MetricType.SLEEP_LIGHT, MetricType.SLEEP_REM,
            MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT, MetricType.SLEEP_NAP,
        ),
    ),
    HEART_RATE(setOf(MetricType.HEART_RATE)),
    RESTING_HEART_RATE(setOf(MetricType.RESTING_HEART_RATE)),
    HRV(setOf(MetricType.HRV)),
    STEPS(setOf(MetricType.STEPS)),
    ACTIVITIES(emptySet()),
    ;

    companion object {
        val DAILY_TYPES: Set<MetricType> = entries.flatMapTo(LinkedHashSet()) { it.types }
        fun of(type: MetricType): HcKind? = entries.firstOrNull { type in it.types }
    }
}

enum class HcStage { DEEP, LIGHT, REM, ASLEEP, AWAKE, OTHER }

data class HcSleepStage(val stage: HcStage, val startMs: Long, val endMs: Long)

data class HcSleep(val origin: String, val startMs: Long, val endMs: Long, val zoneOffsetSeconds: Int?, val stages: List<HcSleepStage> = emptyList())

/** Jednotlivé měření (klidový tep, HRV). */
data class HcPoint(val origin: String, val timeMs: Long, val zoneOffsetSeconds: Int?, val value: Double)

/** Kroky jedné aplikace za místní den; překryvy uvnitř aplikace už sečetl Health Connect. */
data class HcDaySteps(val origin: String, val date: LocalDate, val steps: Long)

data class HcExercise(
    val id: String,
    val origin: String,
    val startMs: Long,
    val endMs: Long,
    val exerciseType: Int,
    val title: String? = null,
    val notes: String? = null,
    val distanceM: Double? = null,
    val caloriesKcal: Double? = null,
    val avgHeartRate: Int? = null,
    val maxHeartRate: Int? = null,
    val steps: Int? = null,
    /** Pauzy, které aplikace zapsala uvnitř tréninku. */
    val pausedMs: Long = 0,
)

/** Tep (nebo jiná průběžná hodnota) po čtvrthodinách: vzorků bývají tisíce denně, proto se průměrují už při čtení. */
class HcHeartWindows(private val type: MetricType, private val key: String, private val valid: ClosedFloatingPointRange<Double>) {
    constructor() : this(MetricType.HEART_RATE, "hr", BPM)

    private class Window(var sum: Double = 0.0, var count: Int = 0, var firstMs: Long = Long.MAX_VALUE, var lastMs: Long = Long.MIN_VALUE, var last: Double = 0.0)

    private val windows = LinkedHashMap<Pair<String, Long>, Window>()

    fun add(origin: String, timeMs: Long, bpm: Double) {
        if (bpm !in valid) return
        val w = windows.getOrPut(origin to Math.floorDiv(timeMs, WINDOW_MS)) { Window() }
        w.sum += bpm
        w.count++
        w.firstMs = minOf(w.firstMs, timeMs)
        if (timeMs >= w.lastMs) { w.lastMs = timeMs; w.last = bpm }
    }

    internal fun rows(zone: String): List<MetricObservation> = windows.map { (key, w) ->
        val (origin, index) = key
        HealthConnectDaily.row(
            origin, "$key:$index", type, w.sum / w.count, w.firstMs, w.lastMs,
            TimeRules.localDate(index * WINDOW_MS, zone), zone,
        ).copy(origin = WatchWindows.tag(origin, w.last, w.lastMs))
    }

    internal companion object {
        const val WINDOW_MS = 15 * 60_000L
        val BPM = 25.0..250.0
    }
}

/** Skládání úseků spánku do nocí a zdřímnutí. */
private object HcNights {
    /** Úseky spánku s kratší mezerou jsou jedna noc (probuzení, kvůli kterému aplikace noc rozdělila). */
    private const val NIGHT_GAP_MS = 90 * 60_000L
    private const val NAP_MAX_MS = 3 * 3_600_000L
    private val NAP_START_HOURS = 9..19

    /** Úseky jedné aplikace bez překryvů (delší vyhrává), spojené do nocí. */
    fun nights(sessions: List<HcSleep>): List<List<HcSleep>> {
        val distinct = ArrayList<HcSleep>()
        for (s in sessions.sortedBy { it.startMs }) {
            val last = distinct.lastOrNull()
            when {
                last == null || s.startMs >= last.endMs -> distinct += s
                s.endMs - s.startMs > last.endMs - last.startMs -> distinct[distinct.lastIndex] = s
            }
        }
        val out = ArrayList<MutableList<HcSleep>>()
        for (s in distinct) {
            val current = out.lastOrNull()
            if (current != null && s.startMs - current.last().endMs <= NIGHT_GAP_MS) current += s else out += mutableListOf(s)
        }
        return out
    }

    fun isNap(cluster: List<HcSleep>, zone: String): Boolean =
        asleepMs(cluster) < NAP_MAX_MS && Instant.ofEpochMilli(cluster.first().startMs).atZone(ZoneId.of(zone)).hour in NAP_START_HOURS

    fun List<HcSleep>.stageMs(vararg wanted: HcStage): Long =
        sumOf { s -> s.stages.filter { it.stage in wanted }.sumOf { (it.endMs - it.startMs).coerceAtLeast(0) } }

    fun asleepMs(cluster: List<HcSleep>): Long = cluster.sumOf { s ->
        val one = listOf(s)
        one.stageMs(HcStage.DEEP, HcStage.LIGHT, HcStage.REM, HcStage.ASLEEP).takeIf { it > 0 }
            ?: (s.endMs - s.startMs - one.stageMs(HcStage.AWAKE)).coerceAtLeast(0)
    }
}

/** Týž řádek jako měření zdroje [provider]. [raw] = zástupný původ, se kterým řádek vznikl; nahradí ho název [name]. */
fun MetricObservation.ofSource(provider: Provider, account: String, name: String, raw: String): MetricObservation {
    val external = "${type.name}:${externalId.orEmpty().removeSuffix(":$raw")}"
    return copy(
        id = ImportKey.of(provider, account, external, emptyList()), provider = provider, accountId = account,
        externalId = external, origin = WatchWindows.source(name) + origin.orEmpty().removePrefix(raw),
    )
}

/** Převod denních údajů z Health Connect na řádky aplikace. Každá aplikace má vlastní řádky; mezi nimi vybírá [HealthConnectOverlap]. */
object HealthConnectDaily {
    private const val LONGEST_SLEEP_MS = 24 * 3_600_000L
    private const val MS_PER_S = 1000.0
    private val HRV_MS = 1.0..300.0

    fun row(
        origin: String, key: String, type: MetricType, value: Double, startMs: Long, endMs: Long, date: LocalDate, zone: String,
    ): MetricObservation {
        val externalId = "$key:$origin"
        return MetricObservation(
            id = HealthConnectMapper.observationId(externalId), provider = Provider.HEALTH_CONNECT, accountId = HealthConnectMapper.ACCOUNT,
            externalId = externalId, type = type, startUtcMs = startMs, endUtcMs = endMs, value = value, zoneId = zone,
            localDate = date.toString(), origin = origin,
        )
    }

    private fun day(ms: Long, offsetSeconds: Int?, zone: String): LocalDate =
        offsetSeconds?.let { Instant.ofEpochMilli(ms).atOffset(ZoneOffset.ofTotalSeconds(it)).toLocalDate() } ?: TimeRules.localDate(ms, zone)

    /** Noc patří ke dni probuzení, stejně jako u Garminu. Krátký spánek přes den je zdřímnutí a k noci se nepřičítá. */
    fun sleep(sessions: List<HcSleep>, zone: String): List<MetricObservation> =
        sessions.filter { it.endMs - it.startMs in 1..LONGEST_SLEEP_MS }.groupBy { it.origin }.flatMap { (origin, own) ->
            HcNights.nights(own).groupBy { n -> n.last().let { day(it.endMs, it.zoneOffsetSeconds, zone) } }.flatMap { (date, clusters) ->
                val (naps, nights) = clusters.partition { HcNights.isNap(it, zone) }
                val main = nights.maxByOrNull(HcNights::asleepMs)
                val extra = naps + nights.filter { it !== main }
                main?.let { nightRows(origin, date, it, zone) }.orEmpty() + listOfNotNull(
                    extra.takeIf { it.isNotEmpty() }?.let {
                        row(origin, "sleep:$date:nap", MetricType.SLEEP_NAP, seconds(it.sumOf(HcNights::asleepMs)), it.first().first().startMs, it.last().last().endMs, date, zone)
                    },
                )
            }
        }

    private fun seconds(ms: Long) = ms / MS_PER_S

    private fun nightRows(origin: String, date: LocalDate, night: List<HcSleep>, zone: String): List<MetricObservation> = with(HcNights) {
        val values = LinkedHashMap<MetricType, Double>()
        values[MetricType.SLEEP_DURATION] = seconds(HcNights.asleepMs(night))
        val stages = listOf(MetricType.SLEEP_DEEP to HcStage.DEEP, MetricType.SLEEP_LIGHT to HcStage.LIGHT, MetricType.SLEEP_REM to HcStage.REM)
        if (night.stageMs(*stages.map { it.second }.toTypedArray()) > 0) {
            stages.forEach { (type, stage) -> values[type] = seconds(night.stageMs(stage)) }
        }
        val gaps = night.zipWithNext { a, b -> b.startMs - a.endMs }
        if (night.any { it.stages.isNotEmpty() } || gaps.isNotEmpty()) {
            values[MetricType.SLEEP_AWAKE] = seconds(night.stageMs(HcStage.AWAKE) + gaps.sum())
            values[MetricType.SLEEP_AWAKE_COUNT] = (night.sumOf { s -> s.stages.count { it.stage == HcStage.AWAKE } } + gaps.size).toDouble()
        }
        values.filter { (type, v) -> type != MetricType.SLEEP_DURATION || v > 0 }
            .map { (type, v) -> row(origin, "sleep:$date:${type.name}", type, v, night.first().startMs, night.last().endMs, date, zone) }
    }

    /** Klidový tep dne: poslední záznam každé aplikace. */
    fun resting(points: List<HcPoint>, zone: String): List<MetricObservation> =
        points.filter { it.value in HcHeartWindows.BPM }.groupBy { it.origin to day(it.timeMs, it.zoneOffsetSeconds, zone) }.map { (key, day) ->
            val p = day.maxBy { it.timeMs }
            row(key.first, "rhr:${key.second}", MetricType.RESTING_HEART_RATE, p.value, p.timeMs, p.timeMs, key.second, zone)
        }

    /**
     * HRV dne: průměr měření během spánku (den probuzení), jako noční HRV hodinek. Měření mimo spánek se použijí
     * jen v den bez nočních, jinak by jedno měření při sportu srazilo celou noc.
     */
    fun hrv(points: List<HcPoint>, sleep: List<HcSleep>, zone: String): List<MetricObservation> {
        val nights = HcNights.nights(sleep.sortedBy { it.startMs }).filterNot { HcNights.isNap(it, zone) }
        return points.filter { it.value in HRV_MS }.map { p ->
            val night = nights.firstOrNull { p.timeMs in it.first().startMs..it.last().endMs }?.last()
            Triple(p, night != null, night?.let { day(it.endMs, it.zoneOffsetSeconds, zone) } ?: day(p.timeMs, p.zoneOffsetSeconds, zone))
        }.groupBy { (p, _, date) -> p.origin to date }.map { (key, all) ->
            val used = all.filter { it.second }.ifEmpty { all }.map { it.first }
            row(key.first, "hrv:${key.second}", MetricType.HRV, used.sumOf { it.value } / used.size, used.minOf { it.timeMs }, used.maxOf { it.timeMs }, key.second, zone)
        }
    }

    fun heartRate(windows: HcHeartWindows, zone: String): List<MetricObservation> = windows.rows(zone)

    fun steps(days: List<HcDaySteps>, zone: String): List<MetricObservation> = days.filter { it.steps in 1..MAX_DAY_STEPS }.map {
        val start = it.date.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
        row(it.origin, "steps:${it.date}", MetricType.STEPS, it.steps.toDouble(), start, start, it.date, zone)
    }

    private const val MAX_DAY_STEPS = 200_000L

    /** Účtem aktivity je aplikace, která ji zapsala. */
    fun activity(e: HcExercise, zone: String): Activity? {
        val seconds = seconds(e.endMs - e.startMs).takeIf { it >= MIN_ACTIVITY_S && it <= MAX_ACTIVITY_S } ?: return null
        val activeS = (seconds - seconds(e.pausedMs)).takeIf { it > 0.0 } ?: seconds
        val (sport, name) = HcExerciseTypes.of(e.exerciseType)
        val distance = e.distanceM?.takeIf { it.isFinite() && it > 0.0 }
        return Activity(
            id = HealthConnectActivities.ID_PREFIX + e.id, provider = Provider.HEALTH_CONNECT, accountId = e.origin, externalId = e.id, sport = sport,
            startUtcMs = e.startMs, zoneId = zone, totalTimeS = seconds, movingTimeS = activeS, distanceM = distance,
            avgSpeedMps = distance?.div(activeS),
            avgHeartRate = e.avgHeartRate?.takeIf { it.toDouble() in HcHeartWindows.BPM }, maxHeartRate = e.maxHeartRate?.takeIf { it.toDouble() in HcHeartWindows.BPM },
            title = e.title?.takeIf { it.isNotBlank() } ?: name?.invoke(), notes = e.notes?.takeIf { it.isNotBlank() },
            caloriesKcal = e.caloriesKcal?.takeIf { it.isFinite() && it > 0.0 }, steps = e.steps?.takeIf { it > 0 },
        )
    }

    private const val MIN_ACTIVITY_S = 60.0
    private const val MAX_ACTIVITY_S = 172_800.0
}

/** Typ cvičení (`ExerciseSessionRecord.EXERCISE_TYPE_*`) → sport přehledů; co do něj nepatří, je „Ostatní“ s vlastním názvem. */
private object HcExerciseTypes {
    private val TYPES: Map<Int, Pair<Sport, Tr?>> = mapOf(
        56 to (Sport.RUNNING to null),
        57 to (Sport.RUNNING to Tr("Běh na pásu", "Treadmill running")),
        8 to (Sport.CYCLING to null),
        9 to (Sport.CYCLING to Tr("Rotoped", "Stationary bike")),
        79 to (Sport.WALKING to null),
        37 to (Sport.HIKING to null),
        51 to (Sport.HIKING to Tr("Lezení", "Climbing")),
        63 to (Sport.HIKING to Tr("Sněžnice", "Snowshoeing")),
        73 to (Sport.SWIMMING to Tr("Plavání venku", "Open water swimming")),
        74 to (Sport.SWIMMING to null),
        70 to (Sport.STRENGTH to null),
        81 to (Sport.STRENGTH to Tr("Vzpírání", "Weightlifting")),
        13 to (Sport.STRENGTH to Tr("Cvičení s vlastní vahou", "Calisthenics")),
        36 to (Sport.STRENGTH to Tr("Intervalový trénink", "Interval training")),
        10 to (Sport.STRENGTH to Tr("Kruhový trénink", "Boot camp")),
        2 to other(Tr("Badminton", "Badminton")),
        5 to other(Tr("Basketbal", "Basketball")),
        11 to other(Tr("Box", "Boxing")),
        16 to other(Tr("Tanec", "Dancing")),
        25 to other(Tr("Eliptický trenažér", "Elliptical")),
        26 to other(Tr("Skupinová lekce", "Exercise class")),
        32 to other(Tr("Golf", "Golf")),
        33 to other(Tr("Dechové cvičení", "Guided breathing")),
        35 to other(Tr("Házená", "Handball")),
        38 to other(Tr("Lední hokej", "Ice hockey")),
        39 to other(Tr("Bruslení", "Ice skating")),
        44 to other(Tr("Bojové sporty", "Martial arts")),
        46 to other(Tr("Pádlování", "Paddling")),
        48 to other(Tr("Pilates", "Pilates")),
        53 to other(Tr("Veslování", "Rowing")),
        54 to other(Tr("Veslařský trenažér", "Rowing machine")),
        60 to other(Tr("Bruslení", "Skating")),
        61 to other(Tr("Lyžování", "Skiing")),
        62 to other(Tr("Snowboard", "Snowboarding")),
        64 to other(Tr("Fotbal", "Football")),
        66 to other(Tr("Squash", "Squash")),
        68 to other(Tr("Chůze do schodů", "Stair climbing")),
        69 to other(Tr("Schodový trenažér", "Stair machine")),
        71 to other(Tr("Protahování", "Stretching")),
        75 to other(Tr("Stolní tenis", "Table tennis")),
        76 to other(Tr("Tenis", "Tennis")),
        78 to other(Tr("Volejbal", "Volleyball")),
        83 to other(Tr("Jóga", "Yoga")),
    )

    private fun other(name: Tr) = Sport.OTHER to name

    fun of(type: Int): Pair<Sport, Tr?> = TYPES[type] ?: (Sport.OTHER to null)
}

/** Který z překrývajících se záznamů téhož tréninku zůstane. */
object HealthConnectActivities {
    const val ID_PREFIX = ActivityCopies.HEALTH_CONNECT
    private const val MS_PER_S = 1000

    /** Týž trénink z jiného zařízení začíná a končí o minuty jinak; stačí, že se kratší záznam z poloviny kryje s delším. */
    fun same(aStart: Long, aEnd: Long, bStart: Long, bEnd: Long): Boolean {
        val shared = minOf(aEnd, bEnd) - maxOf(aStart, bStart)
        return shared > 0 && shared * 2 >= minOf(aEnd - aStart, bEnd - bStart)
    }

    fun same(a: Activity, b: Activity): Boolean = same(a.startUtcMs, end(a), b.startUtcMs, end(b))

    fun end(a: Activity): Long = a.startUtcMs + (a.totalTimeS * MS_PER_S).toLong()

    /** Z tréninků z Health Connect ponechá ty, které nejsou v [direct], a z kopií více aplikací tu s nejvíc údaji. */
    fun keep(found: List<Activity>, direct: List<Activity>): List<Activity> {
        val kept = ArrayList<Activity>()
        val richestFirst = compareByDescending<Activity> { a -> listOf(a.distanceM, a.avgHeartRate, a.caloriesKcal).count { it != null } }
            .thenByDescending { it.totalTimeS }.thenBy { it.id }
        for (a in found.sortedWith(richestFirst)) {
            if (direct.none { same(it, a) } && kept.none { same(it, a) }) kept += a
        }
        return kept
    }
}

/** Den a druh údaje, který už hlásí přímo připojený zdroj. */
data class HcDirectDay(val kind: HcKind, val date: String)

/**
 * Které denní řádky z Health Connect se započítají (E-V03: hodnota dne má jeden zdroj). Garmin Connect i jiné aplikace
 * zapisují do Health Connect totéž, co Pulse4 čte přímo, proto má přímý zdroj v daném dni a druhu údaje vždy přednost.
 * Píše-li do Health Connect víc aplikací, platí pro den a druh jediná; sečtené kroky telefonu a hodinek by byly dvojnásobné.
 */
object HealthConnectOverlap {
    fun originOf(row: MetricObservation): String = WatchWindows.source(row.origin)

    fun visible(rows: List<MetricObservation>, direct: Set<HcDirectDay>, hiddenOrigins: Set<String>): Set<String> {
        val out = HashSet<String>()
        for ((key, day) in rows.groupBy { HcKind.of(it.type) to it.localDate }) {
            val (kind, date) = key
            if (kind == null || date == null || HcDirectDay(kind, date) in direct) continue
            val byOrigin = day.groupBy(::originOf).filterKeys { it !in hiddenOrigins }
            byOrigin.entries.sortedBy { it.key }.maxWithOrNull(compareBy(completeness(kind)) { it.value })?.value?.forEach { out += it.id }
        }
        return out
    }

    private fun completeness(kind: HcKind): Comparator<List<MetricObservation>> = when (kind) {
        HcKind.SLEEP -> compareBy<List<MetricObservation>> { r -> r.any { it.type == MetricType.SLEEP_DURATION } }
            .thenBy { r -> r.any { it.type == MetricType.SLEEP_DEEP } }
            .thenBy { r -> r.filter { it.type == MetricType.SLEEP_DURATION || it.type == MetricType.SLEEP_NAP }.maxOfOrNull { it.value } ?: 0.0 }
        HcKind.STEPS -> compareBy { r -> r.sumOf { it.value } }
        else -> compareBy { it.size }
    }
}
