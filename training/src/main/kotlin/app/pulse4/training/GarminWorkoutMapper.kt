package app.pulse4.training

import app.pulse4.domain.tr
import app.pulse4.training.GarminWorkoutCodes.Coded
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Převod tréninku pulse4 na DTO služby `workout-service` Garmin Connect a zpět.
 *
 * Tvar DTO odpovídá tomu, co Garmin sám vrací a co posílá jeho webová aplikace: `workoutName`, `sportType`,
 * `workoutSegments[].workoutSteps[]` s kroky `ExecutableStepDTO` a `RepeatGroupDTO`. Číselníky jsou v
 * [GarminWorkoutCodes], čtení odpovědi Garminu v [GarminWorkoutReader].
 *
 * Zpětný převod slouží kontrole uloženého objektu: podpis struktury z odpovědi Garminu se porovnává s
 * [Workout.signature].
 */
object GarminWorkoutMapper {
    const val MAX_NAME_LENGTH = 80
    private const val APP = "Pulse4"
    private const val PREFIX = "P4: "

    /** Garmin nemá typ tréninku pro chůzi a turistiku; takový trénink se do Garmin Connect uložit nedá. */
    fun supports(w: Workout): Boolean = w.kind != null

    /**
     * Název, jak ho uživatel uvidí v Garmin Connect i v hodinkách. Že je trénink z Pulse4, říká hned začátek: konec
     * dlouhého názvu hodinky uříznou.
     */
    fun nameInGarmin(w: Workout): String {
        val name = w.name.trim()
        return (if (name.startsWith(PREFIX)) name else PREFIX + name).take(MAX_NAME_LENGTH).trim().takeIf { name.isNotEmpty() } ?: APP
    }

    /**
     * Tělo požadavku na vytvoření (`POST /workout-service/workout`) nebo nahrazení
     * (`PUT /workout-service/workout/{id}`, pak je [existingId] i v těle jako `workoutId`).
     */
    fun toGarmin(w: Workout, marker: String, existingId: String? = null): JsonObject {
        val kind = requireNotNull(w.watchKind) { tr(
            "Garmin Connect nemá typ tréninku pro sport ${w.sport}",
            "Garmin Connect has no workout type for the sport ${w.sport}",
        ) }
        val swim = kind == WorkoutKind.SWIM
        var order = 0
        var group = 0
        val steps = buildJsonArray {
            for (node in w.nodes) when (node) {
                is WorkoutNode.Step -> add(step(node, ++order, childStepId = null, swim))
                is WorkoutNode.Repeat -> {
                    val groupOrder = ++order
                    val childId = ++group
                    val children = node.steps.map { step(it, ++order, childId, swim) }
                    add(repeatGroup(node.count, groupOrder, childId, children))
                }
            }
        }
        return buildJsonObject {
            existingId?.let { id -> put("workoutId", id.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(id)) }
            put("workoutName", nameInGarmin(w))
            // Poznámka tréninku: podle značky ho export dohledá, když po zápisu nepřijde odpověď.
            put("description", "$APP $marker")
            put("sportType", GarminWorkoutCodes.sportType(kind.garmin))
            put("estimatedDurationInSecs", estimatedSeconds(w))
            if (swim) {
                put("poolLength", WorkoutValidator.POOL_M.toDouble())
                put("poolLengthUnit", GarminWorkoutCodes.poolUnit())
            }
            put("workoutSegments", buildJsonArray {
                add(buildJsonObject {
                    put("segmentOrder", 1)
                    put("sportType", GarminWorkoutCodes.sportType(kind.garmin))
                    put("workoutSteps", steps)
                })
            })
        }
    }

    /**
     * Trénink z DTO Garminu, nebo `null`, když obsahuje něco, co pulse4 neumí vyjádřit. Název je bez úprav; ID a vlastník se z Garminu nepřebírají.
     */
    fun fromGarmin(dto: JsonObject): Workout? = GarminWorkoutReader.read(dto)

    /**
     * Podpis struktury tréninku uloženého v Garminu. Pro trénink, který pulse4 umí vyjádřit, je roven
     * [Workout.signature]; jinak je to otisk samotné odpovědi (stabilní, ale s žádným tréninkem pulse4 se neshodne).
     */
    fun signatureOf(dto: JsonObject): String = GarminWorkoutReader.signatureOf(dto)

    private fun repeatGroup(count: Int, order: Int, childStepId: Int, children: List<JsonObject>): JsonObject = buildJsonObject {
        put("type", GarminWorkoutCodes.REPEAT_GROUP)
        put("stepOrder", order)
        put("stepType", GarminWorkoutCodes.stepType(GarminWorkoutCodes.REPEAT))
        put("childStepId", childStepId)
        put("numberOfIterations", count)
        put("workoutSteps", buildJsonArray { children.forEach(::add) })
        put("endCondition", GarminWorkoutCodes.endCondition(GarminWorkoutCodes.END_ITERATIONS, displayable = false))
        put("endConditionValue", count.toDouble())
        put("smartRepeat", false)
    }

    private fun step(s: WorkoutNode.Step, order: Int, childStepId: Int?, swim: Boolean): JsonObject = buildJsonObject {
        put("type", GarminWorkoutCodes.EXECUTABLE_STEP)
        put("stepOrder", order)
        put("stepType", GarminWorkoutCodes.stepType(GarminWorkoutCodes.STEP_TYPES.getValue(s.stepType)))
        childStepId?.let { put("childStepId", it) }
        val reps = s.exercise?.reps
        if (reps != null) end(GarminWorkoutCodes.END_REPS, reps.toDouble()) else when (val d = s.duration) {
            is DurationSpec.Time ->
                end(if (swim && s.stepType == StepType.REST) GarminWorkoutCodes.END_FIXED_REST else GarminWorkoutCodes.END_TIME, d.seconds.toDouble())
            is DurationSpec.Distance -> end(GarminWorkoutCodes.END_DISTANCE, d.meters.toDouble())
            DurationSpec.LapButton -> end(GarminWorkoutCodes.END_LAP_BUTTON, null)
        }
        s.exercise?.let { e ->
            put("category", e.category)
            put("exerciseName", e.name)
            e.weightG?.let {
                put("weightValue", it / Exercise.G_PER_KG)
                put("weightUnit", GarminWorkoutCodes.weightUnit())
            }
        }
        target(s.target)
    }

    private fun JsonObjectBuilder.target(t: TargetSpec) {
        when (t) {
            TargetSpec.None -> put("targetType", GarminWorkoutCodes.targetType(GarminWorkoutCodes.TARGET_NONE))
            // Tempo se posílá jako rychlost v m/s; pomalejší tempo je dolní mez.
            is TargetSpec.Pace -> range(
                GarminWorkoutCodes.TARGET_PACE,
                GarminWorkoutCodes.METERS_PER_KM / t.maxSecPerKm,
                GarminWorkoutCodes.METERS_PER_KM / t.minSecPerKm,
            )
            is TargetSpec.HeartRate -> range(GarminWorkoutCodes.TARGET_HEART_RATE, t.minBpm.toDouble(), t.maxBpm.toDouble())
            is TargetSpec.Power -> range(GarminWorkoutCodes.TARGET_POWER, t.minW.toDouble(), t.maxW.toDouble())
            is TargetSpec.Cadence -> range(GarminWorkoutCodes.TARGET_CADENCE, t.min.toDouble(), t.max.toDouble())
        }
    }

    private fun JsonObjectBuilder.end(condition: Coded, value: Double?) {
        put("endCondition", GarminWorkoutCodes.endCondition(condition))
        value?.let { put("endConditionValue", it) }
    }

    private fun JsonObjectBuilder.range(type: Coded, low: Double, high: Double) {
        put("targetType", GarminWorkoutCodes.targetType(type))
        put("targetValueOne", low)
        put("targetValueTwo", high)
    }

    /** Součet časových kroků (vzdálenost a tlačítko kola odhadnout nelze); Garmin si hodnotu po uložení dopočítá. */
    private fun estimatedSeconds(w: Workout): Int {
        fun seconds(s: WorkoutNode.Step) = (s.duration as? DurationSpec.Time)?.seconds?.toLong() ?: 0L
        val total = w.nodes.sumOf { n ->
            when (n) {
                is WorkoutNode.Step -> seconds(n)
                is WorkoutNode.Repeat -> n.count.toLong() * n.steps.sumOf(::seconds)
            }
        }
        return total.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }
}
