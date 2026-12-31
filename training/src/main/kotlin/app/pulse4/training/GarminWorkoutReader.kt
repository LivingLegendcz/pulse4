package app.pulse4.training

import java.security.MessageDigest
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Čtení tréninku z odpovědi `workout-service` Garmin Connect.
 *
 * Garmin čísla zaokrouhluje a pořadí mezí nezaručuje, proto se cíle čtou tolerantně (menší a větší hodnota,
 * zaokrouhlení na celé jednotky pulse4) a pole, která doplňuje server (`stepId`, `displayOrder`, prázdné hodnoty),
 * se ignorují. Co pulse4 vyjádřit neumí (cíl podle zóny, vnořené opakování, více segmentů, neznámý typ kroku),
 * se nepřevádí vůbec.
 */
internal object GarminWorkoutReader {

    fun read(dto: JsonObject): Workout? {
        val segment = (dto["workoutSegments"] as? JsonArray)?.singleOrNull() as? JsonObject
        val nodes = (segment?.get("workoutSteps") as? JsonArray)?.let { steps -> ordered(steps).map(::nodeOf) }
        return if (nodes == null || nodes.any { it == null }) {
            null
        } else {
            val kind = WorkoutKind.ofGarmin(dto.obj("sportType")?.str("sportTypeKey")) ?: WorkoutKind.OTHER
            Workout(
                id = dto.str("workoutId").orEmpty(),
                name = dto.str("workoutName").orEmpty(),
                sport = kind.sport,
                nodes = nodes.filterNotNull(),
                ownerId = "",
                style = kind.style,
            )
        }
    }

    /** Podpis struktury: [Workout.signature], nebo otisk odpovědi, když trénink v pulse4 vyjádřit nejde. */
    fun signatureOf(dto: JsonObject): String =
        read(dto)?.signature() ?: ("garmin:" + sha256(canonical(dto["workoutSegments"] ?: JsonNull)))

    private fun ordered(steps: JsonArray): List<JsonObject> {
        val objects = steps.mapNotNull { it as? JsonObject }
        return if (objects.all { it.num("stepOrder") != null }) objects.sortedBy { it.num("stepOrder") } else objects
    }

    private fun nodeOf(raw: JsonObject): WorkoutNode? =
        if (raw.str("type") == GarminWorkoutCodes.REPEAT_GROUP) repeatOf(raw) else stepOf(raw)

    private fun repeatOf(raw: JsonObject): WorkoutNode.Repeat? {
        val count = raw.num("numberOfIterations")?.roundToInt()
        val children = (raw["workoutSteps"] as? JsonArray)?.let { steps ->
            // Vnořené opakování pulse4 nemá.
            ordered(steps).map { child -> if (child.str("type") == GarminWorkoutCodes.REPEAT_GROUP) null else stepOf(child) }
        }
        return if (count == null || children == null || children.any { it == null }) null else WorkoutNode.Repeat(count, children.filterNotNull())
    }

    private fun stepOf(raw: JsonObject): WorkoutNode.Step? {
        val typeKey = raw.obj("stepType")?.str("stepTypeKey")
        val stepType = GarminWorkoutCodes.STEP_TYPES.entries.firstOrNull { it.value.key == typeKey }?.key
        val duration = durationOf(raw)
        val target = targetOf(raw)
        return if (stepType == null || duration == null || target == null) null else WorkoutNode.Step(stepType, duration, target, exerciseOf(raw))
    }

    /** Krok bez cviku má v Garminu kategorii prázdnou, cvik bez váhy váhu prázdnou nebo zápornou. */
    private fun exerciseOf(raw: JsonObject): Exercise? {
        val category = raw.str("category")?.takeIf { it.isNotEmpty() } ?: return null
        val kg = raw.num("weightValue")?.takeIf { it > 0 }?.let { if (raw.obj("weightUnit")?.str("unitKey") == GarminWorkoutCodes.UNIT_POUND) it * KG_PER_LB else it }
        val reps = raw.num("endConditionValue")?.roundToInt().takeIf { raw.obj("endCondition")?.str("conditionTypeKey") == GarminWorkoutCodes.END_REPS.key }
        // Na desítky gramů, stejně jemně váhu zadává editor.
        return Exercise(category, raw.str("exerciseName").orEmpty(), reps, kg?.let { (it * KG_TENS).roundToInt() * G_PER_TEN })
    }

    private const val KG_PER_LB = 0.45359237
    private const val KG_TENS = 100
    private const val G_PER_TEN = 10

    private fun durationOf(raw: JsonObject): DurationSpec? {
        val value = raw.num("endConditionValue")?.roundToInt()
        return when (raw.obj("endCondition")?.str("conditionTypeKey")) {
            GarminWorkoutCodes.END_TIME.key, GarminWorkoutCodes.END_FIXED_REST.key -> value?.let(DurationSpec::Time)
            GarminWorkoutCodes.END_DISTANCE.key -> value?.let(DurationSpec::Distance)
            GarminWorkoutCodes.END_LAP_BUTTON.key, GarminWorkoutCodes.END_REPS.key -> DurationSpec.LapButton
            else -> null
        }
    }

    private fun targetOf(raw: JsonObject): TargetSpec? {
        val key = raw.obj("targetType")?.str("workoutTargetTypeKey") ?: GarminWorkoutCodes.TARGET_NONE.key
        val one = raw.num("targetValueOne")
        val two = raw.num("targetValueTwo")
        return when {
            key == GarminWorkoutCodes.TARGET_NONE.key -> TargetSpec.None
            one == null || two == null -> null
            else -> rangeTarget(key, minOf(one, two), maxOf(one, two))
        }
    }

    private fun rangeTarget(key: String, low: Double, high: Double): TargetSpec? = when (key) {
        // Tempo je v Garminu rychlost v m/s: vyšší rychlost je rychlejší (nižší) tempo.
        GarminWorkoutCodes.TARGET_PACE.key ->
            if (low > 0.0) {
                TargetSpec.Pace((GarminWorkoutCodes.METERS_PER_KM / high).roundToInt(), (GarminWorkoutCodes.METERS_PER_KM / low).roundToInt())
            } else {
                null
            }
        GarminWorkoutCodes.TARGET_HEART_RATE.key -> TargetSpec.HeartRate(low.roundToInt(), high.roundToInt())
        GarminWorkoutCodes.TARGET_POWER.key -> TargetSpec.Power(low.roundToInt(), high.roundToInt())
        GarminWorkoutCodes.TARGET_CADENCE.key -> TargetSpec.Cadence(low.roundToInt(), high.roundToInt())
        else -> null
    }
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.prim(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }
private fun JsonObject.str(key: String): String? = prim(key)?.contentOrNull
private fun JsonObject.num(key: String): Double? =
    prim(key)?.let { it.doubleOrNull ?: it.longOrNull?.toDouble() }?.takeIf { it.isFinite() }

/** Kanonický zápis JSON (klíče seřazené) bez identifikátorů, které Garmin přiděluje sám. */
private fun canonical(e: JsonElement): String = when (e) {
    is JsonObject -> e.entries.filter { it.key != "stepId" && it.key != "workoutId" }.sortedBy { it.key }
        .joinToString(",", "{", "}") { "${it.key}:${canonical(it.value)}" }
    is JsonArray -> e.joinToString(",", "[", "]") { canonical(it) }
    else -> e.toString()
}

private fun sha256(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
