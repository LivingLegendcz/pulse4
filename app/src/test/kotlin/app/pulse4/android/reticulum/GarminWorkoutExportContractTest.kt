package app.pulse4.android.reticulum

import app.pulse4.android.R
import app.pulse4.android.ui.PlanMessage
import app.pulse4.android.ui.PlanMessages
import app.pulse4.domain.TrimWindow
import app.pulse4.domain.Sport
import app.pulse4.provider.ProviderError
import app.pulse4.training.DurationSpec
import app.pulse4.training.ExportLevel
import app.pulse4.training.ExportOutcome
import app.pulse4.training.ExportRecord
import app.pulse4.training.ExportRunner
import app.pulse4.training.ExportStep
import app.pulse4.training.StepState
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Export tréninku do Garmin Connect přes produkční [ExtendedGarminApi] proti místní náhradě workout-service.
 *
 * Náhrada se chová jako služba Garminu podle klienta python-garminconnect (`garminconnect/api/workouts.py`,
 * `garminconnect/workout.py`, `test_data/sample_workout.json`), ne podle našeho adaptéru:
 *  - vytvoření je `POST /workout-service/workout` a tělo musí být DTO Garminu (jinak 400),
 *  - nahrazení je `PUT /workout-service/workout/{id}`; `POST` na tuto cestu vrací 405,
 *  - odpovědi nesou pole, která doplňuje server (`stepId`, `displayOrder`, `ownerId`, prázdné hodnoty),
 *  - kalendář se čte přes `GET /workout-service/schedule/workoutScheduleByPeriod`, plánuje přes
 *    `POST /workout-service/schedule/{workoutId}` s `{"date": "YYYY-MM-DD"}`.
 */
/** Kalendář do hodinek: posílá se celý, opakování nic nezdvojí. */
private const val SEND = "PUT /workout-service/schedule/sendtodevices"

class GarminWorkoutExportContractTest {

    private data class Seen(val method: String, val path: String, val body: String)

    private class StandIn(val api: ExtendedGarminApi, val seen: List<Seen>, val workouts: MutableMap<Long, JsonObject>, val schedule: MutableList<JsonObject>) {
        /** Chování náhrady, které test přepíná: odpověď na vytvoření bez těla (trénink přesto vznikne). */
        @Volatile var createAnswersWithoutBody = false
        @Volatile var failReadsWith: Int? = null
        fun mutations() = seen.filter { it.method != "GET" }
    }

    private val workout = Workout(
        id = "w1",
        name = "Intervaly 5x1 km",
        sport = Sport.RUNNING,
        nodes = listOf(
            WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600)),
            WorkoutNode.Repeat(
                5,
                listOf(
                    WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(1000), TargetSpec.Pace(240, 270)),
                    WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(120)),
                ),
            ),
            WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.Time(600)),
        ),
        ownerId = "me",
    )

    private fun record() = ExportRecord("e1234567", "plan", 1, "sw1", "2026-12-20")

    /** Doplní to, co do uloženého tréninku přidává server Garminu. */
    private fun asStoredByGarmin(posted: JsonObject, id: Long): JsonObject {
        val stepIds = AtomicLong(id * 100)
        fun type(o: JsonElement?): JsonElement = (o as? JsonObject)?.let { JsonObject(it + ("displayOrder" to JsonPrimitive(1))) } ?: JsonNull
        fun step(s: JsonObject): JsonObject = JsonObject(
            s + buildMap {
                put("stepId", JsonPrimitive(stepIds.incrementAndGet()))
                put("description", JsonNull)
                put("stepType", type(s["stepType"]))
                s["endCondition"]?.let { put("endCondition", type(it)) }
                s["targetType"]?.let { put("targetType", type(it)) }
                (s["workoutSteps"] as? JsonArray)?.let { put("workoutSteps", JsonArray(it.map { c -> step(c.jsonObject) })) }
            },
        )
        return JsonObject(
            posted + buildMap {
                put("workoutId", JsonPrimitive(id))
                put("ownerId", JsonPrimitive(10788552))
                put("createdDate", JsonPrimitive("2026-12-16T08:00:00.0"))
                put("sportType", type(posted["sportType"]))
                put(
                    "workoutSegments",
                    JsonArray(
                        posted.getValue("workoutSegments").jsonArray.map { seg ->
                            JsonObject(
                                seg.jsonObject + mapOf(
                                    "sportType" to type(seg.jsonObject["sportType"]),
                                    "workoutSteps" to JsonArray(seg.jsonObject.getValue("workoutSteps").jsonArray.map { step(it.jsonObject) }),
                                ),
                            )
                        },
                    ),
                )
            },
        )
    }

    private fun isGarminWorkoutDto(body: JsonObject?): Boolean =
        body != null && body["workoutName"] is JsonPrimitive && body["sportType"] is JsonObject &&
            (body["workoutSegments"] as? JsonArray)?.isNotEmpty() == true

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun withGarminStandIn(block: (StandIn) -> Unit) {
        val seen = CopyOnWriteArrayList<Seen>()
        val workouts: MutableMap<Long, JsonObject> = ConcurrentHashMap()
        val schedule = CopyOnWriteArrayList<JsonObject>()
        val nextWorkoutId = AtomicLong(4241)
        val nextScheduleId = AtomicLong(776)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        lateinit var standIn: StandIn
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.query.orEmpty().split('&').filter { it.isNotEmpty() }.associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val method = ex.requestMethod
            seen += Seen(method, path + (ex.requestURI.query?.let { "?$it" } ?: ""), body)
            val parsed = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val idInPath = path.substringAfterLast('/').toLongOrNull()
            val failRead = standIn.failReadsWith?.takeIf { method == "GET" }
            val (code, answer) = when {
                failRead != null -> failRead to "{}"
                path.startsWith("/workout-service/workout/FIT/") && method == "GET" -> 200 to "fit $idInPath"
                path == "/workout-service/workout" && method == "POST" ->
                    if (!isGarminWorkoutDto(parsed)) 400 to """{"message":"Invalid workout"}""" else {
                        val id = nextWorkoutId.incrementAndGet()
                        workouts[id] = asStoredByGarmin(parsed!!, id)
                        if (standIn.createAnswersWithoutBody) 200 to "" else 200 to workouts.getValue(id).toString()
                    }
                path.startsWith("/workout-service/workout/") && idInPath != null -> when (method) {
                    "GET" -> workouts[idInPath]?.let { 200 to it.toString() } ?: (404 to "{}")
                    "PUT" -> when {
                        idInPath !in workouts -> 404 to "{}"
                        !isGarminWorkoutDto(parsed) || parsed!!["workoutId"]?.jsonPrimitive?.content != idInPath.toString() -> 400 to "{}"
                        else -> {
                            workouts[idInPath] = asStoredByGarmin(parsed, idInPath)
                            204 to ""
                        }
                    }
                    "DELETE" -> if (workouts.remove(idInPath) != null) 204 to "" else 404 to "{}"
                    else -> 405 to "{}"
                }
                path == "/workout-service/schedule/sendtodevices" && method == "PUT" -> 204 to ""
                path == "/workout-service/workouts" && method == "GET" -> {
                    val start = query["start"]?.toIntOrNull() ?: 0
                    val limit = query["limit"]?.toIntOrNull() ?: 20
                    val page = workouts.entries.sortedBy { it.key }.drop(start).take(limit)
                    // Položky seznamu nesou jen hlavičku tréninku, kroky ne.
                    200 to buildJsonArray {
                        page.forEach { (id, w) -> add(buildJsonObject { put("workoutId", id); put("workoutName", w.getValue("workoutName")) }) }
                    }.toString()
                }
                path == "/workout-service/schedule/workoutScheduleByPeriod" && method == "GET" -> {
                    val from = query.getValue("startDate")
                    val to = query.getValue("endDate")
                    200 to JsonArray(schedule.filter { it.getValue("calendarDate").jsonPrimitive.content in from..to }).toString()
                }
                path.startsWith("/workout-service/schedule/") && method == "POST" && idInPath != null -> {
                    val date = parsed?.get("date")?.jsonPrimitive?.content
                    if (idInPath !in workouts || date == null) 400 to "{}" else {
                        val entry = buildJsonObject {
                            put("workoutScheduleId", nextScheduleId.incrementAndGet())
                            put("workout", workouts.getValue(idInPath))
                            put("calendarDate", date)
                            put("createdDate", date)
                            put("ownerId", 10788552)
                        }
                        schedule += entry
                        200 to entry.toString()
                    }
                }
                path.endsWith("/reconstruct") -> {
                    ex.responseHeaders.add("Location", "https://elsewhere.example/proxy/activity-service/activity/status/1")
                    ex.responseHeaders.add("Location-In-Milliseconds", "100")
                    202 to ""
                }
                path == "/activity-service/activity/status/1" -> (if (seen.count { it.path == path } < 2) 202 else 201) to ""
                path.startsWith("/activity-service/activity/") && method in setOf("PUT", "DELETE") -> 204 to ""
                else -> 404 to "{}"
            }
            val bytes = answer.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            if (code == 204) ex.sendResponseHeaders(code, -1) else ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { if (code != 204) it.write(bytes) }
        }
        server.start()
        try {
            val store = ConcurrentHashMap<String, String>()
            store["garmin.ext.tokens"] =
                """{"accessToken":"acc","refreshToken":"ref","expiresAtMs":${System.currentTimeMillis() + 3_600_000L}}"""
            val storage = object : GarminSecretStorage {
                override fun getString(key: String): String? = store[key]
                override fun putString(key: String, value: String) { store[key] = value }
                override fun delete(key: String) { store.remove(key) }
            }
            val base = "http://127.0.0.1:${server.address.port}"
            val api = ExtendedGarminApi(secretStorage = storage, ssoBaseUrl = "$base/sso", diTokenUrl = "$base/oauth/token", connectApiBaseUrl = base)
            standIn = StandIn(api, seen, workouts, schedule)
            block(standIn)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `activity edit is a partial PUT of the same activity`() = withGarminStandIn { g ->
        g.api.updateActivity("20123456789", buildJsonObject { put("activityName", "Kopce") })

        val put = g.seen.single()
        assertEquals("PUT" to "/activity-service/activity/20123456789", put.method to put.path)
        assertEquals("""{"activityName":"Kopce","activityId":20123456789}""", put.body)
    }

    @Test
    fun `deleting an activity is a DELETE of exactly that activity`() = withGarminStandIn { g ->
        g.api.deleteActivity("20123456789")
        assertEquals(listOf(Seen("DELETE", "/activity-service/activity/20123456789", "")), g.seen)
    }

    @Test
    fun `trim and its undo go to the same activity and wait for Garmin to finish`() = withGarminStandIn { g ->
        g.api.trimActivity("20123456789", TrimWindow(1_000L, 61_000L))
        val status = Seen("GET", "/activity-service/activity/status/1", "")
        val put = Seen("PUT", "/activity-service/activity/20123456789/reconstruct", """{"timeRanges":[{"startTime":1000,"endTime":61000}]}""")
        assertEquals(listOf(put, status, status), g.seen)

        g.api.trimActivity("20123456789", null)
        assertEquals(put.copy(body = "{}"), g.seen[3])
    }

    @Test
    fun `create sends the Garmin workout DTO with the recovery marker in the name`() = withGarminStandIn { g ->
        val id = g.api.upsertWorkout(workout, "[p4-abc123]", null)

        assertEquals("4242", id)
        val create = g.seen.single { it.method == "POST" && it.path == "/workout-service/workout" }
        val dto = Json.parseToJsonElement(create.body).jsonObject
        assertEquals("P4: Intervaly 5x1 km", dto.getValue("workoutName").jsonPrimitive.content)
        assertEquals(1, dto.getValue("sportType").jsonObject.getValue("sportTypeId").jsonPrimitive.int)
        assertEquals("running", dto.getValue("sportType").jsonObject.getValue("sportTypeKey").jsonPrimitive.content)
        val steps = dto.getValue("workoutSegments").jsonArray.single().jsonObject.getValue("workoutSteps").jsonArray.map { it.jsonObject }
        assertEquals(listOf("ExecutableStepDTO", "RepeatGroupDTO", "ExecutableStepDTO"), steps.map { it.getValue("type").jsonPrimitive.content })
        assertEquals(5, steps[1].getValue("numberOfIterations").jsonPrimitive.int)
        val work = steps[1].getValue("workoutSteps").jsonArray.first().jsonObject
        assertEquals("distance", work.getValue("endCondition").jsonObject.getValue("conditionTypeKey").jsonPrimitive.content)
        assertEquals(1000.0, work.getValue("endConditionValue").jsonPrimitive.double)
        assertEquals("pace.zone", work.getValue("targetType").jsonObject.getValue("workoutTargetTypeKey").jsonPrimitive.content)
        // Tempo 4:00–4:30 /km je v Garminu rychlost v m/s: pomalejší mez první.
        assertEquals(1000.0 / 270, work.getValue("targetValueOne").jsonPrimitive.double, 1e-6)
        assertEquals(1000.0 / 240, work.getValue("targetValueTwo").jsonPrimitive.double, 1e-6)
    }

    @Test
    fun `update of an existing workout is a PUT with the workout id in the body`() = withGarminStandIn { g ->
        val id = g.api.upsertWorkout(workout, "[p4-abc123]", null)
        val shorter = workout.copy(nodes = workout.nodes.take(2))

        assertEquals(id, g.api.upsertWorkout(shorter, "[p4-abc123]", id))

        val update = g.seen.single { it.path == "/workout-service/workout/$id" && it.method != "GET" }
        assertEquals("PUT", update.method)
        assertEquals(id, Json.parseToJsonElement(update.body).jsonObject.getValue("workoutId").jsonPrimitive.content)
        assertEquals(1, g.seen.count { it.method == "POST" && it.path == "/workout-service/workout" }, "update must not create a second workout")
        assertEquals(shorter.signature(), g.api.getWorkout(id)?.signature)
    }

    @Test
    fun `deleting a workout twice is fine`() = withGarminStandIn { g ->
        val id = g.api.upsertWorkout(workout, "[p4-abc123]", null)
        repeat(2) { g.api.deleteWorkout(id) }
        assertNull(g.api.getWorkout(id))
    }

    @Test
    fun `stored workout read back from Garmin has the signature of the exported workout`() = withGarminStandIn { g ->
        val id = g.api.upsertWorkout(workout, "[p4-abc123]", null)

        val remote = g.api.getWorkout(id)

        assertEquals(workout.signature(), remote?.signature, "server-added fields (stepId, displayOrder, nulls) must not change the signature")
        assertEquals("Pulse4 [p4-abc123]", remote?.note)
        assertEquals(listOf("P4: ${workout.name}"), g.api.listWorkouts().map { it.name }, "značka v názvu není vidět")
    }

    @Test
    fun `export through the production adapter ends scheduled and is reported as finished`() = withGarminStandIn { g ->
        val saved = ArrayList<ExportRecord>()

        val out = ExportRunner(g.api, save = { saved += it }).run(record(), workout)

        assertIs<ExportOutcome.Finished>(out, "steps ${out.record.steps}, message '${out.record.message}'")
        val r = out.record
        assertEquals(ExportLevel.DEVICE_REQUESTED, r.level)
        assertEquals("4242", r.garminWorkoutId)
        assertEquals("777", r.garminCalendarId)
        assertEquals(StepState.DONE, r.steps[ExportStep.VERIFY_STORED])
        assertEquals(null, r.message)
        assertEquals(PlanMessage(R.string.plans_export_finished), PlanMessages.exported(out))
        assertEquals(listOf("POST /workout-service/workout", "POST /workout-service/schedule/4242", SEND), g.mutations().map { "${it.method} ${it.path}" })
        assertTrue(
            g.seen.any { it.method == "GET" && it.path == "/workout-service/schedule/workoutScheduleByPeriod?startDate=2026-12-20&endDate=2026-12-20" },
            "calendar must be read through workoutScheduleByPeriod; seen ${g.seen.map { it.method + " " + it.path }}",
        )
        assertEquals(r, saved.last())
        assertTrue(saved.first().garminWorkoutId == null && saved.first().steps[ExportStep.UPSERT] == StepState.PENDING)
    }

    @Test
    fun `second export of an unchanged workout changes nothing in Garmin Connect`() = withGarminStandIn { g ->
        val first = ExportRunner(g.api).run(record(), workout).record
        val before = g.mutations().size

        val again = ExportRunner(g.api).run(first, workout)

        assertIs<ExportOutcome.Finished>(again)
        assertEquals(listOf(SEND), g.mutations().drop(before).map { "${it.method} ${it.path}" }, "no create, update or schedule on the second run")
        assertEquals(1, g.workouts.size)
        assertEquals(1, g.schedule.size)
    }

    @Test
    fun `edited workout is replaced in place and stays scheduled once`() = withGarminStandIn { g ->
        val first = ExportRunner(g.api).run(record(), workout).record
        val edited = workout.copy(nodes = workout.nodes + WorkoutNode.Step(StepType.REST, DurationSpec.Time(60)))

        val out = ExportRunner(g.api).run(first, edited)

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(listOf("POST", "POST", "PUT", "PUT", "PUT"), g.mutations().map { it.method })
        assertEquals(1, g.workouts.size)
        assertEquals(1, g.schedule.size)
        assertEquals(edited.signature(), g.api.getWorkout("4242")?.signature)
    }

    @Test
    fun `create answered without a workout id is found by the marker instead of created twice`() = withGarminStandIn { g ->
        g.createAnswersWithoutBody = true

        val out = ExportRunner(g.api).run(record(), workout)

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals("4242", out.record.garminWorkoutId)
        assertEquals(1, g.workouts.size)
        assertEquals(1, g.seen.count { it.method == "POST" && it.path == "/workout-service/workout" })
    }

    @Test
    fun `calendar entry that already exists for the workout is adopted and not scheduled again`() = withGarminStandIn { g ->
        val id = g.api.upsertWorkout(workout, record().marker, null)
        val calendarId = g.api.schedule(id, "2026-12-20")
        g.api.schedule(id, "2026-12-21")

        assertEquals(listOf(calendarId), g.api.listCalendar("2026-12-20").map { it.calendarId })
        assertEquals(listOf("2026-12-20", "2026-12-21"), g.api.listCalendar("2026-12-20", "2026-12-26").map { it.date })
        assertEquals("fit $id", String(g.api.downloadWorkoutFit(id)))
        val out = ExportRunner(g.api).run(record().copy(garminWorkoutId = id, createAttempted = true), workout)

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(calendarId, out.record.garminCalendarId)
        assertEquals(2, g.schedule.size, "no further calendar entry")
    }

    @Test
    fun `moved workout is scheduled on its new day and the old entry is left for the user to delete`() = withGarminStandIn { g ->
        val first = ExportRunner(g.api).run(record(), workout).record

        val out = ExportRunner(g.api).run(first.movedTo("2026-12-22"), workout)

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(listOf("2026-12-20", "2026-12-22"), g.schedule.map { it.getValue("calendarDate").jsonPrimitive.content })
        assertEquals("778", out.record.garminCalendarId)
        assertEquals(ExportLevel.DEVICE_REQUESTED, out.record.level)
        // Neoficiální konektor položky kalendáře neodebírá (rozhodnutí I-05: konektory beze změny); den zůstane v záznamu.
        assertEquals(listOf("2026-12-20"), out.record.staleDates)
        assertEquals(listOf("POST", "POST", "POST"), g.mutations().map { it.method }.filter { it == "POST" })
    }

    @Test
    fun `calendar entry removed in Garmin Connect is scheduled again on the next export`() = withGarminStandIn { g ->
        val first = ExportRunner(g.api).run(record(), workout).record
        g.schedule.clear()

        val out = ExportRunner(g.api).run(first, workout)

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(1, g.schedule.size)
        assertEquals("778", out.record.garminCalendarId)
    }

    @Test
    fun `workout deleted in Garmin Connect reads as missing while server errors stay errors`() = withGarminStandIn { g ->
        assertNull(g.api.getWorkout("999"))

        g.failReadsWith = 500
        assertFailsWith<ProviderError.Server> { g.api.getWorkout("999") }
        assertFailsWith<ProviderError.Server> { g.api.listCalendar("2026-12-20") }
    }

    @Test
    fun `sport without a Garmin workout type is refused before anything is sent`() = withGarminStandIn { g ->
        val out = ExportRunner(g.api).run(record(), workout.copy(sport = Sport.WALKING))

        assertIs<ExportOutcome.Failed>(out)
        assertEquals(StepState.FAILED, out.record.steps[ExportStep.VALIDATE])
        assertTrue(g.seen.isEmpty(), "nothing may be sent; seen ${g.seen.map { it.method + " " + it.path }}")
    }
}
