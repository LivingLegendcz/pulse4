package app.pulse4.training

import app.pulse4.domain.Sport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Smlouva s `workout-service` Garmin Connect. Tvar DTO a číselníky jsou ověřené proti odpovědi, jakou Garmin vrací
 * pro uložený trénink (zaznamenaný tvar je v `src/test/resources/garmin_workout_response.json`), a proti klientům,
 * kteří tutéž službu používají. Skutečný server v tomto prostředí k dispozici není.
 */
class GarminWorkoutMapperTest {
    private val intervals = Workout(
        id = "w1", name = "Intervaly 5x1 km", sport = Sport.RUNNING,
        nodes = listOf(
            WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600)),
            WorkoutNode.Repeat(5, listOf(
                WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(1000), TargetSpec.Pace(240, 270)),
                WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(120), TargetSpec.HeartRate(110, 135)),
            )),
            WorkoutNode.Step(StepType.REST, DurationSpec.LapButton),
            WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.Time(600), TargetSpec.Cadence(165, 180)),
        ),
        ownerId = "me",
    )

    private fun JsonObject.steps(): JsonArray = getValue("workoutSegments").jsonArray[0].jsonObject.getValue("workoutSteps").jsonArray
    private fun JsonObject.key(obj: String, key: String) = getValue(obj).jsonObject.getValue(key).jsonPrimitive.content
    private fun JsonObject.id(obj: String, key: String) = getValue(obj).jsonObject.getValue(key).jsonPrimitive.int

    @Test fun `workout is sent as Garmin's DTO with the marker in the note, not in the name`() {
        val dto = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]")
        assertEquals("P4: Intervaly 5x1 km", dto.getValue("workoutName").jsonPrimitive.content)
        assertEquals("Pulse4 [p4-abc123]", dto.getValue("description").jsonPrimitive.content)
        assertEquals(1, dto.id("sportType", "sportTypeId")); assertEquals("running", dto.key("sportType", "sportTypeKey"))
        assertFalse("workoutId" in dto, "a new workout has no id in the body")
        assertEquals(600 + 5 * 120 + 600, dto.getValue("estimatedDurationInSecs").jsonPrimitive.int)
        val segment = dto.getValue("workoutSegments").jsonArray.single().jsonObject
        assertEquals(1, segment.getValue("segmentOrder").jsonPrimitive.int)
        assertEquals("running", segment.key("sportType", "sportTypeKey"))
        // None of pulse4's own keys may leak into the body.
        assertTrue(dto.keys.none { it in setOf("id", "name", "sport", "nodes", "ownerId") }, "keys: ${dto.keys}")
    }

    @Test fun `steps carry Garmin's step types, end conditions and sequential order`() {
        val steps = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]").steps().map { it.jsonObject }
        assertEquals(listOf("ExecutableStepDTO", "RepeatGroupDTO", "ExecutableStepDTO", "ExecutableStepDTO"), steps.map { it.getValue("type").jsonPrimitive.content })
        assertEquals(listOf(1, 2, 5, 6), steps.map { it.getValue("stepOrder").jsonPrimitive.int })

        val warmup = steps[0]
        assertEquals(1, warmup.id("stepType", "stepTypeId")); assertEquals("warmup", warmup.key("stepType", "stepTypeKey"))
        assertEquals(2, warmup.id("endCondition", "conditionTypeId")); assertEquals("time", warmup.key("endCondition", "conditionTypeKey"))
        assertEquals(600.0, warmup.getValue("endConditionValue").jsonPrimitive.double)
        assertEquals(1, warmup.id("targetType", "workoutTargetTypeId")); assertEquals("no.target", warmup.key("targetType", "workoutTargetTypeKey"))

        val rest = steps[2]
        assertEquals(5, rest.id("stepType", "stepTypeId")); assertEquals("rest", rest.key("stepType", "stepTypeKey"))
        assertEquals(1, rest.id("endCondition", "conditionTypeId")); assertEquals("lap.button", rest.key("endCondition", "conditionTypeKey"))
        assertFalse("endConditionValue" in rest)

        val cooldown = steps[3]
        assertEquals(2, cooldown.id("stepType", "stepTypeId")); assertEquals("cooldown", cooldown.key("stepType", "stepTypeKey"))
        assertEquals(3, cooldown.id("targetType", "workoutTargetTypeId")); assertEquals("cadence", cooldown.key("targetType", "workoutTargetTypeKey"))
        assertEquals(165.0, cooldown.getValue("targetValueOne").jsonPrimitive.double)
        assertEquals(180.0, cooldown.getValue("targetValueTwo").jsonPrimitive.double)
    }

    @Test fun `repeat becomes a repeat group with iterations and numbered child steps`() {
        val group = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]").steps()[1].jsonObject
        assertEquals(6, group.id("stepType", "stepTypeId")); assertEquals("repeat", group.key("stepType", "stepTypeKey"))
        assertEquals(5, group.getValue("numberOfIterations").jsonPrimitive.int)
        assertEquals(7, group.id("endCondition", "conditionTypeId")); assertEquals("iterations", group.key("endCondition", "conditionTypeKey"))
        assertEquals(5.0, group.getValue("endConditionValue").jsonPrimitive.double)
        assertEquals(1, group.getValue("childStepId").jsonPrimitive.int)
        val children = group.getValue("workoutSteps").jsonArray.map { it.jsonObject }
        assertEquals(listOf(3, 4), children.map { it.getValue("stepOrder").jsonPrimitive.int })
        assertTrue(children.all { it.getValue("childStepId").jsonPrimitive.int == 1 })
        assertEquals(listOf("interval", "recovery"), children.map { it.key("stepType", "stepTypeKey") })
        assertEquals(3, children[0].id("endCondition", "conditionTypeId")); assertEquals("distance", children[0].key("endCondition", "conditionTypeKey"))
        assertEquals(1000.0, children[0].getValue("endConditionValue").jsonPrimitive.double)
    }

    @Test fun `pace target is sent as speed in metres per second with the slower pace as the lower limit`() {
        val work = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]").steps()[1].jsonObject.getValue("workoutSteps").jsonArray[0].jsonObject
        assertEquals(6, work.id("targetType", "workoutTargetTypeId")); assertEquals("pace.zone", work.key("targetType", "workoutTargetTypeKey"))
        // 4:30 min/km = 3.7037 m/s (slower, lower limit); 4:00 min/km = 4.1667 m/s (faster, upper limit).
        assertEquals(1000.0 / 270, work.getValue("targetValueOne").jsonPrimitive.double, 1e-9)
        assertEquals(1000.0 / 240, work.getValue("targetValueTwo").jsonPrimitive.double, 1e-9)
        val recovery = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]").steps()[1].jsonObject.getValue("workoutSteps").jsonArray[1].jsonObject
        assertEquals(4, recovery.id("targetType", "workoutTargetTypeId")); assertEquals("heart.rate.zone", recovery.key("targetType", "workoutTargetTypeKey"))
        assertEquals(110.0, recovery.getValue("targetValueOne").jsonPrimitive.double)
        assertEquals(135.0, recovery.getValue("targetValueTwo").jsonPrimitive.double)
    }

    @Test fun `cycling power target and the other sport types use Garmin's ids`() {
        val ride = Workout("w2", "Sweet spot", Sport.CYCLING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(1200), TargetSpec.Power(220, 240))), "me")
        val dto = GarminWorkoutMapper.toGarmin(ride, "[p4-zzz999]")
        assertEquals(2, dto.id("sportType", "sportTypeId")); assertEquals("cycling", dto.key("sportType", "sportTypeKey"))
        val step = dto.steps()[0].jsonObject
        assertEquals(2, step.id("targetType", "workoutTargetTypeId")); assertEquals("power.zone", step.key("targetType", "workoutTargetTypeKey"))
        assertEquals(220.0, step.getValue("targetValueOne").jsonPrimitive.double)
        assertEquals(4, GarminWorkoutMapper.toGarmin(ride.copy(sport = Sport.SWIMMING), "m").id("sportType", "sportTypeId"))
        assertEquals("strength_training", GarminWorkoutMapper.toGarmin(ride.copy(sport = Sport.STRENGTH), "m").key("sportType", "sportTypeKey"))
        // Garmin has no workout sport type for walking and hiking.
        assertFalse(GarminWorkoutMapper.supports(ride.copy(sport = Sport.WALKING))); assertFalse(GarminWorkoutMapper.supports(ride.copy(sport = Sport.HIKING)))
        assertFailsWith<IllegalArgumentException> { GarminWorkoutMapper.toGarmin(ride.copy(sport = Sport.HIKING), "m") }
    }

    @Test fun `update carries the workout id in the body`() {
        val dto = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]", existingId = "1055637")
        assertEquals(1055637L, dto.getValue("workoutId").jsonPrimitive.long)
    }

    @Test fun `long name is shortened and an empty one replaced`() {
        val full = GarminWorkoutMapper.nameInGarmin(intervals.copy(name = "Dlouhý název tréninku ".repeat(6)))
        assertTrue(full.length <= GarminWorkoutMapper.MAX_NAME_LENGTH, "length ${full.length}")
        assertEquals("Pulse4", GarminWorkoutMapper.nameInGarmin(intervals.copy(name = " ")))
        assertEquals("P4: Klus", GarminWorkoutMapper.nameInGarmin(intervals.copy(name = "P4: Klus")), "začátek se nezdvojí")
    }

    @Test fun `signature of the stored workout equals the signature of what was sent`() {
        val sent = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]")
        assertEquals(intervals.signature(), GarminWorkoutMapper.signatureOf(sent))
        val back = GarminWorkoutMapper.fromGarmin(sent)!!
        assertEquals(intervals.nodes, back.nodes); assertEquals(Sport.RUNNING, back.sport)
        assertEquals("P4: Intervaly 5x1 km", back.name)
    }

    @Test fun `signature survives what the server does to a stored workout`() {
        // Garmin adds ids and default objects, rounds numbers to single precision and returns steps in any order.
        fun server(e: JsonObject): JsonObject = JsonObject(e.mapValues { (k, v) ->
            when {
                v is JsonObject -> server(v)
                v is JsonArray -> JsonArray(v.map { if (it is JsonObject) server(it) else it }.reversed())
                k.startsWith("targetValue") -> Json.parseToJsonElement(v.jsonPrimitive.double.toFloat().toString())
                else -> v
            }
        } + mapOf("stepId" to Json.parseToJsonElement("633927266"), "strokeType" to Json.parseToJsonElement("""{"strokeTypeId":0,"displayOrder":0}""")))
        val stored = server(GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]"))
        assertEquals(intervals.signature(), GarminWorkoutMapper.signatureOf(stored))
    }

    @Test fun `edit made in Garmin Connect changes the signature`() {
        val sent = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]")
        val edited = Json.parseToJsonElement(sent.toString().replace("\"numberOfIterations\":5", "\"numberOfIterations\":6")).jsonObject
        assertNotEquals(intervals.signature(), GarminWorkoutMapper.signatureOf(edited))
        // A rename alone is not a structural change.
        val renamed = JsonObject(sent + ("workoutName" to Json.parseToJsonElement("\"Jiný název\"")))
        assertEquals(intervals.signature(), GarminWorkoutMapper.signatureOf(renamed))
    }

    @Test fun `recorded Garmin response maps back to a workout`() {
        val recorded = Json.parseToJsonElement(javaClass.getResource("/garmin_workout_response.json")!!.readText()).jsonObject
        val w = GarminWorkoutMapper.fromGarmin(recorded)!!
        assertEquals(Sport.RUNNING, w.sport); assertEquals("Simple session", w.name); assertEquals("1055637", w.id)
        assertEquals(
            listOf(
                WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(180)),
                WorkoutNode.Repeat(6, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(60)), WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(60)))),
                WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.LapButton),
            ),
            w.nodes,
        )
        assertEquals(w.signature(), GarminWorkoutMapper.signatureOf(recorded))
    }

    @Test fun `workout pulse4 cannot express gets a signature that matches nothing`() {
        val sent = GarminWorkoutMapper.toGarmin(intervals, "[p4-abc123]")
        // A zone based heart rate target (no explicit limits) set in Garmin Connect.
        val zoned = Json.parseToJsonElement(
            sent.toString().replace(""""targetValueOne":110.0,"targetValueTwo":135.0""", """"zoneNumber":2"""),
        ).jsonObject
        assertNull(GarminWorkoutMapper.fromGarmin(zoned))
        val signature = GarminWorkoutMapper.signatureOf(zoned)
        assertTrue(signature.startsWith("garmin:")); assertNotEquals(intervals.signature(), signature)
        assertEquals(signature, GarminWorkoutMapper.signatureOf(zoned), "stable, so a later comparison still works")
    }

    @Test fun `strength sets carry the exercise, reps and kilograms and read back with the same signature`() {
        val sets = WorkoutNode.Repeat(
            3,
            listOf(
                WorkoutNode.Step(StepType.WORK, DurationSpec.LapButton, exercise = Exercise("SQUAT", "GOBLET_SQUAT", 10, 12_500)),
                WorkoutNode.Step(StepType.WORK, DurationSpec.Time(45), exercise = Exercise("PLANK", "PLANK")),
                WorkoutNode.Step(StepType.REST, DurationSpec.Time(90)),
            ),
        )
        val w = Workout("s", "Sila", Sport.STRENGTH, listOf(sets), "me")
        assertEquals(emptyList(), WorkoutValidator.validate(w))
        val dto = GarminWorkoutMapper.toGarmin(w, "m")
        val (squat, plank, rest) = dto.steps()[0].jsonObject.getValue("workoutSteps").jsonArray.map { it.jsonObject }
        assertEquals(10, squat.id("endCondition", "conditionTypeId")); assertEquals("reps", squat.key("endCondition", "conditionTypeKey"))
        assertEquals(listOf("10.0", "SQUAT", "GOBLET_SQUAT", "12.5"), listOf("endConditionValue", "category", "exerciseName", "weightValue").map { squat.getValue(it).jsonPrimitive.content })
        assertEquals("kilogram", squat.key("weightUnit", "unitKey"))
        assertEquals("time", plank.key("endCondition", "conditionTypeKey")); assertFalse("weightValue" in plank); assertFalse("category" in rest)
        assertEquals(w.signature(), GarminWorkoutMapper.signatureOf(dto)); assertEquals(w.nodes, GarminWorkoutMapper.fromGarmin(dto)!!.nodes)
    }

    @Test fun `a workout for another activity goes to Garmin under that one and keeps its exercises`() {
        for (own in WorkoutKind.entries) for (k in own.watchKinds) {
            val w = Workout("k", "K", own.sport, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(20))), "me", own.style).inWatchAs(k)
            val dto = GarminWorkoutMapper.toGarmin(w, "m")
            assertEquals(k, GarminWorkoutMapper.fromGarmin(dto)!!.kind)
            assertEquals(w.signature(), GarminWorkoutMapper.signatureOf(dto)); assertEquals(w.nodes, GarminWorkoutMapper.fromGarmin(dto)!!.nodes)
            assertEquals(own, w.kind, "v Pulse4 zůstává, čím je")
        }
    }

    @Test fun `every kind has its own Garmin sport and comes back as the same kind`() {
        val ids = WorkoutKind.entries.map { k ->
            val dto = GarminWorkoutMapper.toGarmin(Workout("k", "K", k.sport, listOf(WorkoutNode.Step(StepType.REST, DurationSpec.Time(20))), "me", k.style), "m")
            assertEquals(k, GarminWorkoutMapper.fromGarmin(dto)!!.kind)
            val end = dto.steps()[0].jsonObject.key("endCondition", "conditionTypeKey")
            assertEquals(if (k == WorkoutKind.SWIM) "fixed.rest" else "time", end)
            assertEquals(k == WorkoutKind.SWIM, "poolLength" in dto)
            dto.id("sportType", "sportTypeId")
        }
        assertEquals(listOf(1, 2, 5, 6, 9, 4, 7, 8, 11, 3), ids)
    }
}
