package app.pulse4.training

import app.pulse4.domain.Sport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Číselníky služby `workout-service` Garmin Connect (sport, typ kroku, ukončovací podmínka, typ cíle) tak, jak je
 * vrací `/workout-service/workout/types` a jak je posílá webová aplikace Garminu.
 */
internal object GarminWorkoutCodes {
    data class Coded(val id: Int, val key: String, val displayOrder: Int)

    /** Garmin nemá typ tréninku pro chůzi a turistiku. */
    val SPORTS: Map<Sport, Coded> = mapOf(
        Sport.RUNNING to Coded(1, "running", 1),
        Sport.CYCLING to Coded(2, "cycling", 2),
        Sport.SWIMMING to Coded(4, "swimming", 3),
        Sport.STRENGTH to Coded(5, "strength_training", 5),
    )

    val STEP_TYPES: Map<StepType, Coded> = mapOf(
        StepType.WARMUP to Coded(1, "warmup", 1),
        StepType.COOLDOWN to Coded(2, "cooldown", 2),
        StepType.WORK to Coded(3, "interval", 3),
        StepType.RECOVERY to Coded(4, "recovery", 4),
        StepType.REST to Coded(5, "rest", 5),
    )
    val REPEAT = Coded(6, "repeat", 6)

    val END_LAP_BUTTON = Coded(1, "lap.button", 1)
    val END_TIME = Coded(2, "time", 2)
    val END_DISTANCE = Coded(3, "distance", 3)
    val END_ITERATIONS = Coded(7, "iterations", 7)

    val TARGET_NONE = Coded(1, "no.target", 1)
    val TARGET_POWER = Coded(2, "power.zone", 2)
    val TARGET_CADENCE = Coded(3, "cadence", 3)
    val TARGET_HEART_RATE = Coded(4, "heart.rate.zone", 4)
    val TARGET_PACE = Coded(6, "pace.zone", 6)

    const val REPEAT_GROUP = "RepeatGroupDTO"
    const val EXECUTABLE_STEP = "ExecutableStepDTO"
    const val METERS_PER_KM = 1000.0

    fun sportType(c: Coded): JsonObject = buildJsonObject {
        put("sportTypeId", c.id)
        put("sportTypeKey", c.key)
        put("displayOrder", c.displayOrder)
    }

    fun stepType(c: Coded): JsonObject = buildJsonObject {
        put("stepTypeId", c.id)
        put("stepTypeKey", c.key)
        put("displayOrder", c.displayOrder)
    }

    fun endCondition(c: Coded, displayable: Boolean = true): JsonObject = buildJsonObject {
        put("conditionTypeId", c.id)
        put("conditionTypeKey", c.key)
        put("displayOrder", c.displayOrder)
        put("displayable", displayable)
    }

    fun targetType(c: Coded): JsonObject = buildJsonObject {
        put("workoutTargetTypeId", c.id)
        put("workoutTargetTypeKey", c.key)
        put("displayOrder", c.displayOrder)
    }
}
