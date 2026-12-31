package app.pulse4.training

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Číselníky služby `workout-service` Garmin Connect (typ kroku, ukončovací podmínka, typ cíle) tak, jak je
 * vrací `/workout-service/workout/types` a jak je posílá webová aplikace Garminu. Sporty jsou ve [WorkoutKind].
 */
internal object GarminWorkoutCodes {
    data class Coded(val id: Int, val key: String, val displayOrder: Int)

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

    /** Odpočinek na čas mezi úseky v bazénu; jinde má odpočinek obyčejný [END_TIME]. */
    val END_FIXED_REST = Coded(8, "fixed.rest", 8)
    val END_REPS = Coded(10, "reps", 10)

    val TARGET_NONE = Coded(1, "no.target", 1)
    val TARGET_POWER = Coded(2, "power.zone", 2)
    val TARGET_CADENCE = Coded(3, "cadence", 3)
    val TARGET_HEART_RATE = Coded(4, "heart.rate.zone", 4)
    val TARGET_PACE = Coded(6, "pace.zone", 6)

    const val REPEAT_GROUP = "RepeatGroupDTO"
    const val EXECUTABLE_STEP = "ExecutableStepDTO"
    const val METERS_PER_KM = 1000.0

    const val UNIT_KILOGRAM = "kilogram"
    const val UNIT_POUND = "pound"

    /** Váha se u tréninku posílá přímo v kilogramech; `factor` je jen popis jednotky. */
    fun weightUnit(): JsonObject = unit(WEIGHT_UNIT_ID, UNIT_KILOGRAM, Exercise.G_PER_KG)
    fun poolUnit(): JsonObject = unit(1, "meter", CM_PER_M)
    private const val WEIGHT_UNIT_ID = 8
    private const val CM_PER_M = 100.0

    private fun unit(id: Int, key: String, factor: Double): JsonObject = buildJsonObject {
        put("unitId", id)
        put("unitKey", key)
        put("factor", factor)
    }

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
