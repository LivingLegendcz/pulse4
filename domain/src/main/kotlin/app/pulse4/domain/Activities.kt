package app.pulse4.domain

import kotlinx.serialization.Serializable

@Serializable
enum class Sport { RUNNING, CYCLING, WALKING, HIKING, SWIMMING, STRENGTH, OTHER }

fun Sport.czechName(): String = when (this) {
    Sport.RUNNING -> tr("Běh", "Running")
    Sport.CYCLING -> tr("Cyklistika", "Cycling")
    Sport.WALKING -> tr("Chůze", "Walking")
    Sport.HIKING -> tr("Turistika", "Hiking")
    Sport.SWIMMING -> tr("Plavání", "Swimming")
    Sport.STRENGTH -> tr("Silový trénink", "Strength training")
    Sport.OTHER -> tr("Ostatní aktivita", "Other activity")
}

/** Bod trasy. Chybějící GPS je `null`, nikdy 0°/0°. */
@Serializable
data class TrackPoint(
    val tMs: Long,
    val lat: Double? = null,
    val lon: Double? = null,
    val elevationM: Double? = null,
    val heartRate: Int? = null,
    val speedMps: Double? = null,
    val cadence: Int? = null,
    val powerW: Int? = null,
    val distanceM: Double? = null,
    // --- Rozšířená běžecká dynamika a fyziologie Garmin ---
    val strideLengthM: Double? = null,
    val verticalOscillationCm: Double? = null,
    val verticalRatioPct: Double? = null,
    val groundContactTimeMs: Double? = null,
    val groundContactBalancePct: Double? = null,
    val staminaPct: Double? = null,
    val staminaPotentialPct: Double? = null,
    val performanceCondition: Int? = null,
) {
    val hasPosition: Boolean get() = lat != null && lon != null
}

/** Z čeho je vzdálenost dopočítaná, když ji nezměřil přístroj. */
@Serializable
enum class DistanceFrom { LAPS, STEPS, PULSE, SPEED }

/** Ponechaná část oříznuté aktivity (UTC, včetně krajů). */
@Serializable
data class TrimWindow(val fromMs: Long, val toMs: Long)

@Serializable
data class ActivityLap(
    val index: Int,
    val startUtcMs: Long,
    val endUtcMs: Long,
    val durationS: Double,
    val distanceM: Double? = null,
    val avgHeartRate: Int? = null,
    val maxHeartRate: Int? = null,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val ascentM: Double? = null,
    val descentM: Double? = null,
    val avgCadence: Double? = null,
    val avgPowerW: Int? = null,
    val caloriesKcal: Double? = null,
)

@Serializable
data class StrengthSet(
    val index: Int,
    val setType: String, // "ACTIVE" or "REST"
    val reps: Int? = null,
    val weightKg: Double? = null,
    val durationS: Double? = null,
    val exerciseCategory: String? = null,
    val exerciseName: String? = null,
    val startUtcMs: Long? = null,
    val wktStepIndex: Int? = null,
) {
    val isActive: Boolean get() = setType.equals("ACTIVE", ignoreCase = true)
    val isRest: Boolean get() = setType.equals("REST", ignoreCase = true)
    val volumeKg: Double get() = if (isActive && reps != null && weightKg != null && weightKg > 0.0) reps * weightKg else 0.0
}

@Serializable
data class ActivitySplitSummary(
    val splitType: String,
    val noOfSplits: Int = 1,
    val durationS: Double,
    val distanceM: Double? = null,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val ascentM: Double? = null,
    val descentM: Double? = null,
    val avgCadence: Double? = null,
    val avgStrideLengthCm: Double? = null,
    val avgVerticalOscillationCm: Double? = null,
    val avgGroundContactTimeMs: Double? = null,
    val avgVerticalRatioPct: Double? = null,
)

@Serializable
data class Activity(
    val id: String,
    val provider: Provider,
    val accountId: String,
    val externalId: String?,
    val sport: Sport,
    val startUtcMs: Long,
    val zoneId: String,
    /** U souhrnu z účtu Garmin čas stopek, jinak celý čas od začátku do konce. Délku ukazuje [durationS]. */
    val totalTimeS: Double,
    /** U souhrnu z účtu Garmin čas pohybu, jinak čas bez pauz. */
    val movingTimeS: Double? = null,
    val distanceM: Double? = null,
    val ascentM: Double? = null,
    val avgHeartRate: Int? = null,
    val maxHeartRate: Int? = null,
    val title: String? = null,
    val notes: String? = null,
    val tags: Set<String> = emptySet(),
    val equipmentId: String? = null,
    /** Subjektivní náročnost 1–10, ruční zápis. */
    val perceivedEffort: Int? = null,
    /** „Jak jste se cítili“: 0, 25, 50, 75 nebo 100 (velmi slabě až velmi silně), stejná stupnice jako v Garmin Connect. */
    val feel: Int? = null,
    /** Přesný typ podle Garminu (`trail_running`); [sport] je jeho zařazení do přehledů. */
    val garminType: String? = null,
    // --- Rozšířená telemetrie Garmin Connect & FIT ---
    val locationName: String? = null,
    val descentM: Double? = null,
    val minElevationM: Double? = null,
    val maxElevationM: Double? = null,
    val avgElevationM: Double? = null,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val avgGradeAdjustedSpeedMps: Double? = null,
    val caloriesKcal: Double? = null,
    val bmrCaloriesKcal: Double? = null,
    val waterEstimatedMl: Double? = null,
    val steps: Int? = null,
    val avgCadence: Double? = null,
    val maxCadence: Double? = null,
    val avgPowerW: Double? = null,
    val maxPowerW: Double? = null,
    val normPowerW: Double? = null,
    val avgStrideLengthCm: Double? = null,
    val avgVerticalOscillationCm: Double? = null,
    val avgGroundContactTimeMs: Double? = null,
    val avgVerticalRatioPct: Double? = null,
    val aerobicTrainingEffect: Double? = null,
    val anaerobicTrainingEffect: Double? = null,
    val trainingEffectLabel: String? = null,
    val aerobicTrainingEffectMessage: String? = null,
    val anaerobicTrainingEffectMessage: String? = null,
    val trainingLoad: Double? = null,
    val moderateIntensityMinutes: Int? = null,
    val vigorousIntensityMinutes: Int? = null,
    val bodyBatteryImpact: Int? = null,
    val fastestSplit1kS: Double? = null,
    val fastestSplit1miS: Double? = null,
    val fastestSplit5kS: Double? = null,
    val hrZoneTimesS: List<Double> = emptyList(),
    val powerZoneTimesS: List<Double> = emptyList(),
    val laps: List<ActivityLap> = emptyList(),
    val splits: List<ActivitySplitSummary> = emptyList(),
    // --- Silový trénink (Garmin Connect & FIT) ---
    val strengthSets: List<StrengthSet> = emptyList(),
    val totalVolumeKg: Double? = null,
    val totalReps: Int? = null,
    val activeSetsCount: Int? = null,
    val workDurationS: Double? = null,
    val restDurationS: Double? = null,
    // --- Plavání (Garmin Connect & FIT) ---
    val totalStrokes: Int? = null,
    val avgSwolf: Int? = null,
    val poolLengthM: Double? = null,
    val swimStroke: String? = null,
    /** Vyplněné jen u vzdálenosti, kterou si člověk nechal dopočítat; taková je vždy jen odhad. */
    val distanceFrom: DistanceFrom? = null,
)

/** Délka aktivity: čas stopek, tedy bez pauz, ale i se stáním a odpočinkem mezi sériemi. Totéž ukazují hodinky a Garmin Connect. */
val Activity.durationS: Double get() = ActivityDuration.of(id, totalTimeS, movingTimeS) ?: 0.0

object ActivityDuration {
    private val LEG = Regex("-s\\d+$")

    /**
     * Zdroje ukládají časy různě: účet Garmin čas stopek a čas pohybu, soubor z hodinek, Withings a Health Connect celý
     * čas a čas bez pauz. Rozhoduje [id], takže to platí i pro dřív uložené a přijaté aktivity.
     */
    fun of(id: String, totalS: Double?, movingS: Double?): Double? {
        val total = totalS?.takeIf { it > 0.0 }
        val moving = movingS?.takeIf { it > 0.0 }
        return if (isAccountSummary(id)) total ?: moving else moving ?: total
    }

    /** Souhrn z účtu Garmin, ne soubor z hodinek ani úsek vícesportovní aktivity (ten se skládá ze souboru). */
    fun isAccountSummary(id: String): Boolean = id.startsWith("garmin-") && !LEG.containsMatchIn(id)
}
