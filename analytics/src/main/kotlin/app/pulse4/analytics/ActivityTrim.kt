package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityLap
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.TrimWindow
import kotlin.math.roundToInt

data class TrimmedActivity(val activity: Activity, val points: List<TrackPoint>)

/**
 * Oříznutí začátku a konce aktivity.
 *
 * Souhrn se nepočítá z bodů od nuly: hodinky měří jinak než součet bodů, takže by ořez o deset sekund změnil třeba
 * převýšení celé aktivity. Místo toho se původní hodnota vynásobí podílem, který zbyl v záznamu (průměrný tep v
 * ponechané části ku průměrnému tepu celku, vzdálenost ku vzdálenosti). Co ořez určit neumí (časy v zónách
 * a rozpoznané úseky z hodinek), se vynechá; zóny si detail dopočítá z trasy.
 */
object ActivityTrim {
    /** Kratší zbytek už není aktivita. */
    const val MIN_KEPT_MS = 10_000L
    private const val MIN_POINTS = 2

    /** Oříznout jde jen záznam, jehož body nesou skutečný čas. */
    fun isPossible(points: List<TrackPoint>): Boolean =
        points.size > MIN_POINTS && points.first().tMs > 0L && points.last().tMs - points.first().tMs > MIN_KEPT_MS &&
            points.zipWithNext().all { (a, b) -> b.tMs >= a.tMs }

    /** `null`, když by v okně nezůstal použitelný záznam. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // výčet polí aktivity: každé má svůj podíl, rozdělení by ho jen rozházelo
    fun apply(full: Activity, points: List<TrackPoint>, window: TrimWindow): TrimmedActivity? {
        val kept = points.filter { it.tMs in window.fromMs..window.toMs }
        if (kept.size < MIN_POINTS || kept.last().tMs - kept.first().tMs < MIN_KEPT_MS) return null
        val whole = ActivityMath.summarize(points)
        val part = ActivityMath.summarize(kept)
        val active = share(activeS(points), activeS(kept)) ?: 1.0
        val distance = share(whole.distanceM, part.distanceM) ?: active
        val moving = share(whole.movingTimeS, part.movingTimeS) ?: active
        val speed = if (moving > 0.0) distance / moving else 1.0
        val totalS = full.totalTimeS * active
        val movingS = full.movingTimeS?.let { (it * moving).coerceAtMost(totalS) }
        val distanceM = full.distanceM?.let { it * distance }
        fun mean(of: (TrackPoint) -> Double?) = share(points.meanOf(of), kept.meanOf(of)) ?: 1.0
        fun peak(of: (TrackPoint) -> Double?) = share(points.mapNotNull(of).maxOrNull(), kept.mapNotNull(of).maxOrNull()) ?: 1.0
        val heart = { p: TrackPoint -> p.heartRate?.toDouble() }
        val cadence = { p: TrackPoint -> p.cadence?.toDouble() }
        val power = { p: TrackPoint -> p.powerW?.toDouble() }
        val heights = kept.mapNotNull { it.elevationM }
        val sets = full.strengthSets.filter { set -> set.startUtcMs?.let { it in window.fromMs..window.toMs } ?: true }
        val activity = full.copy(
            startUtcMs = kept.first().tMs,
            totalTimeS = totalS,
            movingTimeS = movingS,
            distanceM = distanceM,
            ascentM = full.ascentM?.times(share(whole.ascentM, part.ascentM) ?: 1.0),
            descentM = full.descentM?.times(share(whole.descentM, part.descentM) ?: 1.0),
            minElevationM = heights.minOrNull() ?: full.minElevationM,
            maxElevationM = heights.maxOrNull() ?: full.maxElevationM,
            avgElevationM = heights.takeIf { it.isNotEmpty() }?.average() ?: full.avgElevationM,
            avgHeartRate = full.avgHeartRate?.times(mean(heart))?.roundToInt(),
            maxHeartRate = full.maxHeartRate?.times(peak(heart))?.roundToInt(),
            avgSpeedMps = full.avgSpeedMps?.times(speed),
            maxSpeedMps = full.maxSpeedMps?.times(peak { it.speedMps }),
            avgGradeAdjustedSpeedMps = full.avgGradeAdjustedSpeedMps?.times(speed),
            avgCadence = full.avgCadence?.times(mean(cadence)),
            maxCadence = full.maxCadence?.times(peak(cadence)),
            avgPowerW = full.avgPowerW?.times(mean(power)),
            maxPowerW = full.maxPowerW?.times(peak(power)),
            normPowerW = full.normPowerW?.times(mean(power)),
            avgStrideLengthCm = full.avgStrideLengthCm?.times(mean { it.strideLengthM }),
            avgVerticalOscillationCm = full.avgVerticalOscillationCm?.times(mean { it.verticalOscillationCm }),
            avgGroundContactTimeMs = full.avgGroundContactTimeMs?.times(mean { it.groundContactTimeMs }),
            avgVerticalRatioPct = full.avgVerticalRatioPct?.times(mean { it.verticalRatioPct }),
            caloriesKcal = full.caloriesKcal?.times(active),
            bmrCaloriesKcal = full.bmrCaloriesKcal?.times(active),
            waterEstimatedMl = full.waterEstimatedMl?.times(active),
            steps = full.steps?.times(moving)?.roundToInt(),
            moderateIntensityMinutes = full.moderateIntensityMinutes?.times(active)?.roundToInt(),
            vigorousIntensityMinutes = full.vigorousIntensityMinutes?.times(active)?.roundToInt(),
            fastestSplit1kS = null,
            fastestSplit1miS = null,
            fastestSplit5kS = null,
            hrZoneTimesS = emptyList(),
            powerZoneTimesS = emptyList(),
            laps = laps(full.laps, points, window),
            splits = emptyList(),
            strengthSets = sets,
            totalVolumeKg = if (sets.size == full.strengthSets.size) full.totalVolumeKg else sets.sumOf { it.volumeKg },
            totalReps = if (sets.size == full.strengthSets.size) full.totalReps else sets.filter { it.isActive }.sumOf { it.reps ?: 0 },
            activeSetsCount = if (sets.size == full.strengthSets.size) full.activeSetsCount else sets.count { it.isActive },
        )
        // Ujetá vzdálenost v bodech začíná zase od nuly, aby osa grafu nezačínala uprostřed trasy.
        val offsetM = kept.firstNotNullOfOrNull { it.distanceM } ?: 0.0
        return TrimmedActivity(activity, if (offsetM > 0.0) kept.map { p -> p.copy(distanceM = p.distanceM?.minus(offsetM)) } else kept)
    }

    /** Kola mimo okno zmizí, kolo přeříznuté hranou se zkrátí; čísluje se znovu od jedné. */
    private fun laps(laps: List<ActivityLap>, points: List<TrackPoint>, window: TrimWindow): List<ActivityLap> =
        laps.filter { it.startUtcMs < window.toMs && it.endUtcMs > window.fromMs }.mapNotNull { lap ->
            if (lap.startUtcMs >= window.fromMs && lap.endUtcMs <= window.toMs) return@mapNotNull lap
            val from = maxOf(lap.startUtcMs, window.fromMs)
            val to = minOf(lap.endUtcMs, window.toMs)
            val inLap = points.filter { it.tMs in lap.startUtcMs..lap.endUtcMs }
            val rest = inLap.filter { it.tMs in from..to }
            if (rest.size < MIN_POINTS) return@mapNotNull null
            val whole = ActivityMath.summarize(inLap)
            val part = ActivityMath.summarize(rest)
            val time = (to - from).toDouble() / (lap.endUtcMs - lap.startUtcMs)
            val distanceM = lap.distanceM?.times(share(whole.distanceM, part.distanceM) ?: time)
            val durationS = lap.durationS * time
            lap.copy(
                startUtcMs = from,
                endUtcMs = to,
                durationS = durationS,
                distanceM = distanceM,
                avgHeartRate = rest.meanOf { it.heartRate?.toDouble() }?.roundToInt() ?: lap.avgHeartRate,
                maxHeartRate = rest.mapNotNull { it.heartRate }.maxOrNull() ?: lap.maxHeartRate,
                avgSpeedMps = if (distanceM != null && durationS > 0.0) distanceM / durationS else lap.avgSpeedMps,
                ascentM = lap.ascentM?.times(share(whole.ascentM, part.ascentM) ?: 1.0),
                descentM = lap.descentM?.times(share(whole.descentM, part.descentM) ?: 1.0),
                caloriesKcal = lap.caloriesKcal?.times(time),
            )
        }.mapIndexed { i, lap -> lap.copy(index = i + 1) }

    /** Čas záznamu bez dlouhých mezer (zastavené hodinky). */
    private fun activeS(points: List<TrackPoint>): Double =
        points.zipWithNext().sumOf { (a, b) -> ((b.tMs - a.tMs) / MS_PER_S).takeIf { it <= MAX_GAP_S } ?: 0.0 }

    private fun List<TrackPoint>.meanOf(of: (TrackPoint) -> Double?): Double? = mapNotNull(of).takeIf { it.isNotEmpty() }?.average()

    /** Podíl ponechané části; `null`, když ho ze záznamu určit nejde. */
    private fun share(whole: Double?, part: Double?): Double? =
        if (whole == null || part == null || whole <= 0.0) null else part / whole

    private const val MS_PER_S = 1000.0
    private const val MAX_GAP_S = 120.0
}
