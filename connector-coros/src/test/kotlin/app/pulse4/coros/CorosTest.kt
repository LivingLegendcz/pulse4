@file:Suppress("StringShouldBeRawString", "ThrowsCount") // napodobené odpovědi serveru

package app.pulse4.coros

import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSource
import app.pulse4.brand.BrandWatchData
import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class CorosTest {
    private val zone = ZoneId.of("Europe/Prague")
    private fun ms(utc: String) = Instant.parse(utc).toEpochMilli()
    private fun day(text: String) = LocalDate.parse(text)
    private fun JsonObject.text(key: String) = (this[key] as JsonPrimitive).content

    // ---------- přihlášení a volání ----------

    @Test fun `prihlaseni pres prohlizec a navrat na telefon`() = runBlocking {
        val coros = FakeCoros()
        CorosCallback().use { callback ->
            val login = coros.auth.start(callback.redirectUri)
            assertTrue("code_challenge_method=S256" in login.authorizeUrl && "offline_access" in login.authorizeUrl)
            val back = coros.browse(login.authorizeUrl)
            val answer = async(Dispatchers.IO) { callback.await(login, "<p>Hotovo</p>") }
            fun get(url: String) = (URI(url).toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection)
            assertEquals(404, get(back.replace("state=", "state=cizi")).responseCode, "cizí dotaz přihlášení neukončí")
            assertEquals("<p>Hotovo</p>", get(back).inputStream.readBytes().decodeToString())
            val session = coros.auth.finish(login, answer.await())
            assertEquals("pristup1", session.accessToken)
            assertEquals("CorosSession", session.toString(), "klíče se nesmí dostat do výpisu")
            assertFailsWith<CorosRefusedException> { coros.auth.finish(login, back.replace("state=", "state=cizi")) }
            assertFailsWith<CorosRefusedException> { coros.auth.finish(login, "${callback.redirectUri}?error=access_denied&state=${login.state}") }
        }
        Unit
    }

    @Test fun `klic se obnovi jednou a nikdy neopusti adresy corosu`() {
        val coros = FakeCoros().signIn()
        coros.answers["queryDevices"] = { "1. Moje\n   Model name: PACE 3" }
        assertEquals("PACE 3", CorosText.device(coros.client.call(CorosTool.DEVICES)))
        assertEquals("https://mcpeu.coros.com/mcp", coros.session!!.mcpUrl, "server oblasti se zapamatuje")
        coros.revokeAccess()
        coros.events = true
        coros.client.call(CorosTool.DEVICES)
        assertEquals("obnova2", coros.session!!.refreshToken, "nový obnovovací klíč nahradil starý")
        coros.nowMs = coros.session!!.expiresAtMs
        coros.client.call(CorosTool.DEVICES)
        assertEquals("pristup3", coros.session!!.accessToken, "prošlý klíč se obnoví předem")

        coros.region = "https://mcpeu.coros.com.example.org"
        assertFailsWith<CorosFormatException> { coros.auth.start("http://127.0.0.1:1/callback") }
        assertTrue(coros.requests.all { CorosWire.isOwn(it.url) })
        listOf("http://mcp.coros.com/", "https://coros.com.evil.cz/", "https://a@mcp.coros.com/", "https://evilcoros.com/", "nic").forEach { assertTrue(!CorosWire.isOwn(it), it) }

        coros.revokeAll()
        assertFailsWith<CorosSignedOutException> { coros.client.call(CorosTool.DEVICES) }
    }

    @Test fun `odpojeni zneplatni pristup na serveru`() {
        val coros = FakeCoros().signIn()
        coros.auth.revoke(coros.session!!)
        assertFailsWith<CorosSignedOutException> { coros.client.call(CorosTool.DEVICES) }
    }

    // ---------- texty ----------

    @Test fun `denni souhrn bere jen udaje dne`() {
        val days = CorosText.days(
            """
            Daily Health Data — Last 3 days | Resting HR (current): 49 bpm | HRV Baseline: 34 ms
            Note: sleep entries are dated by their wake-up day.

            --- 20270102 ---
            Steps: No data
            Average Stress: No data
            --- 20270101 ---
            Steps: 9,404 | Calories: 664 kcal | Exercise: 51 min
            Average Stress: 16
            Relaxed: 7h 45m (89%)
            Heart Rate: Avg 65 bpm | Min 44 bpm | Max 162 bpm
            Test RHR: 52 bpm
            Sleep Summary:
              Total: 5h 57min | Deep: 51 min | Light: 3h 4min | REM: 1h 32min | Awake: 30 min
              Sleep HR: Avg 50 bpm | Min 44 bpm | Max 76 bpm
            """.trimIndent(),
        )
        assertEquals(listOf(CorosDay(day("2027-01-01"), 9404, 664, 52, 16)), days)
    }

    @Test fun `tep po minutach drzi cas i pri vice merenich`() {
        val text = """
            Heart rate 2027-01-01 (UTC+01:00), 1-minute samples, 5 points; "-" = no sample
            00:00 55 - 58/60+30 56
            08:00 61+5 nesmysl 70
            23:00 50
        """.trimIndent()
        assertEquals(
            listOf("2026-12-31T23:00:00Z" to 55.0, "2026-12-31T23:02:00Z" to 58.0, "2026-12-31T23:02:30Z" to 60.0, "2026-12-31T23:03:00Z" to 56.0, "2027-01-01T22:00:00Z" to 50.0)
                .map { (t, v) -> CorosSample(ms(t), v) },
            CorosText.heartRate(text),
        )
        assertEquals(emptyList(), CorosText.heartRate("Heart rate 2027-01-01 (UTC+01:00)\n00:00 " + List(61) { 50 }.joinToString(" ")))
    }

    @Test fun `spanek pres pulnoc a zdrimnuti`() {
        val sleeps = CorosText.sleeps(NIGHT)
        assertEquals(listOf(false, true), sleeps.map { it.nap })
        val night = sleeps.first()
        assertEquals(day("2027-01-01"), night.wakeDay)
        assertEquals(ms("2026-12-31T21:46:00Z") to ms("2027-01-01T04:58:00Z"), night.startMs to night.endMs)
        assertEquals(listOf(CorosStage.AWAKE, CorosStage.LIGHT, CorosStage.DEEP, CorosStage.REM), night.stages.map { it.stage })
        assertEquals(ms("2026-12-31T22:53:00Z") to ms("2026-12-31T23:19:00Z"), night.stages[2].let { it.startMs to it.endMs })
        assertEquals(night.endMs, night.stages.last().endMs)
        assertEquals("20270103:20270105", CorosText.nextCursor(NIGHT))
        assertEquals(mapOf(day("2026-10-15") to 91), CorosText.sleepScores("Sleep Overview\n\n2026-10-15\nSleep Score: 91\nDaily Sleep: 7h 57min (incl. naps)"))
        assertEquals(
            mapOf(day("2026-11-02") to 43.0),
            CorosText.sleepHrv("Sleep HRV\n2026-11-02:\n  HRV Avg: 43 ms — Normal\n  Baseline: 41 ms\n\nSleep HRV Time Series\n2026-11-02:\n  timestamp=1793228990, timezone=4, hrv=99 ms, status=4"),
        )
    }

    @Test fun `aktivita bez jednoznacnych udaju se nebere`() {
        fun record(n: Int, more: String) = "$n. Ranní běh — 2027-01-01\n   Duration: 1:02:03 | Distance: 12.03 km\n   Avg HR: 141 bpm | Calories: 800 kcal\n   $more\n"
        val text = "Sport Records — x (4 records)\n\n" + record(1, "LabelId: 11 | SportType: 100\n   startTimestamp=1798786800, endTimestamp=1798790523") +
            record(2, "LabelId: 12 | SportType: 100 | LabelId: 13\n startTimestamp=1798786800, endTimestamp=1798790523") +
            record(3, "LabelId: 14 | SportType: 100\n startTimestamp=1798786800") + record(4, "LabelId: 15 | SportType: 100 | In progress\n startTimestamp=1798786800, endTimestamp=1798790523")
        assertEquals(listOf(CorosRecord("11", 100, 1_798_786_800_000, 1_798_790_523_000, "Ranní běh", 3723, 12_030.0, 141, 800)), CorosText.records(text))
        assertEquals(4, CorosText.recordCount(text))
        assertEquals("https://s3eu.coros.com/fit/1/a.fit?x=1", CorosText.fileUrl("1. a.fit\n   https://s3eu.coros.com/fit/1/a.fit?x=1"))
        assertNull(CorosText.fileUrl("https://evil.example/a.fit"))
    }

    // ---------- čtení ----------

    /** Server, který má za každý dotázaný den kroky, tep a noc. */
    private fun withDays(coros: FakeCoros, records: Int = 0): FakeCoros {
        val base = coros.nowMs / 1000 - 7200
        fun each(a: JsonObject, f: (LocalDate) -> String) =
            generateSequence(CorosText.date(a.text("startDate"))) { it.plusDays(1) }.takeWhile { it <= CorosText.date(a.text("endDate"))!! }.joinToString("\n") { f(it) }
        coros.answers["queryDailyHealthData"] = { a -> each(a) { "--- ${it.format(DateTimeFormatter.BASIC_ISO_DATE)} ---\n" + if (a.text("metrics") == "all") "Steps: 1,000" else "Test RHR: 50 bpm" } }
        coros.answers["querySleepStages"] = { NIGHT.lines().filterNot { it.startsWith("Next") }.joinToString("\n") }
        coros.answers["queryHeartRateTimeSeries"] = { a ->
            val at = CorosText.date((a["cursor"] as? JsonPrimitive)?.content ?: a.text("startDate"))!!
            "Heart rate $at (UTC+01:00), 1-minute samples\n10:00 60" + if (at < day("2027-01-02")) "\nNext cursor: ${at.plusDays(1)}" else ""
        }
        coros.answers["queryHealthCheckTimeSeries"] = { "2027-01-01:\n  SpO2 List: [1798786800=97%, 1798786860=12%]\n  Respiration Rate List: [1798786800=14/min]" }
        coros.answers["querySportRecords"] = { a ->
            val from = CorosText.date(a.text("startDate"))!!
            val to = CorosText.date(a.text("endDate"))!!
            val rows = (0 until records).map { it to base - it * 43_200L }.filter { (_, s) -> Instant.ofEpochSecond(s).atZone(zone).toLocalDate() in from..to }.take(50)
            "Sport Records (${rows.size} records)\n" + rows.withIndex().joinToString("") { (i, r) -> "\n${i + 1}. Run — 2027-01-01\n LabelId: ${r.first} | SportType: 100\n startTimestamp=${r.second}, endTimestamp=${r.second + 600}" }
        }
        coros.answers["queryActivityFitFileDownloadUrls"] = { "1. a.fit\n   https://s3eu.coros.com/fit/${it.text("labelId")}.fit" }
        return coros
    }

    private class Read(val data: CorosData, val activities: List<CorosActivity>, val progress: CorosProgress, val trace: List<String>, val partial: Boolean, val outage: Exception?)

    private fun FakeCoros.read(start: CorosProgress = CorosProgress(), known: Set<String> = emptySet()): Read {
        var data = CorosData()
        var progress = start
        val activities = ArrayList<CorosActivity>()
        val sink = object : CorosSink {
            override fun known(label: String) = label in known
            override suspend fun store(data: CorosData) = Unit.also { _ -> set(data) }
            fun set(read: CorosData) { data = read }
            override suspend fun store(activity: CorosActivity) { activities += activity }
            override fun save(progress: CorosProgress) { keep(progress) }
            fun keep(next: CorosProgress) { progress = next }
            override fun files(done: Int, total: Int) = assertTrue(done < total)
        }
        val reading = runBlocking { CorosReader(client) { nowMs }.read(start, zone, sink) }
        return Read(data, activities, progress, reading.trace, reading.partial, reading.outage)
    }

    @Test fun `prvni cteni vezme mesic a dalsi jen nove dny`() {
        val coros = withDays(FakeCoros().signIn())
        val first = coros.read()
        assertEquals(30, first.data.days.size)
        assertTrue(first.data.days.all { it.steps == 1000 && it.restingHeartRate == 50 }, "klidový tep se dočte zvlášť")
        assertEquals(14, first.data.heartRate.size)
        assertEquals(listOf(97.0) to listOf(14.0), first.data.spo2.map { it.value } to first.data.respiration.map { it.value })
        assertTrue(!first.partial, first.trace.toString())
        assertEquals("2027-01-02", first.progress.lastDay)
        coros.calls.clear()
        coros.nowMs += 3_600_000
        assertEquals(listOf("2027-01-01", "2027-01-02"), coros.read(first.progress).data.days.map { it.date.toString() })
        assertTrue(coros.calls.size <= 12, "běžné čtení má být šetrné: ${coros.calls.map { it.first }}")
    }

    @Test fun `soubory aktivit postupne a nikdy pres denni pocet`() {
        val coros = withDays(FakeCoros().signIn(), records = 70)
        val stored = setOf("0")
        val first = coros.read(known = stored)
        assertEquals((1..20).map { "$it" }, first.activities.map { it.record.label }, "nejnovější první, uložené se neberou")
        val second = coros.read(first.progress, stored)
        assertEquals(20, second.activities.size)
        assertEquals(0, coros.read(second.progress, stored).activities.size, "denní počet je vyčerpaný")
        coros.nowMs += 24 * 3_600_000L
        val later = coros.read(second.progress, stored)
        assertEquals((41..60).map { "$it" }, later.activities.map { it.record.label })
        assertTrue(coros.requests.filter { "/fit/" in it.url }.all { it.headers.isEmpty() }, "k souboru se přístupový klíč neposílá")
    }

    @Test fun `aktivita bez souboru prijde ze souhrnu a vycerpany pocet pocka`() {
        val coros = withDays(FakeCoros().signIn(), records = 2)
        coros.answers["queryActivityFitFileDownloadUrls"] = { if (it.text("labelId") == "0") "The server did not return a FIT file URL" else throw FakeCoros.Refusal("file not ready") }
        var reading = coros.read()
        assertEquals(listOf("0"), reading.activities.map { it.record.label })
        assertNull(reading.activities.single().file)
        reading = coros.read(reading.progress)
        assertEquals(1, reading.progress.waiting.single().attempts + reading.activities.size - 1)
        reading = coros.read(reading.progress)
        assertEquals(listOf("1"), reading.activities.map { it.record.label }, "po třech pokusech aspoň souhrn")

        coros.answers["queryActivityFitFileDownloadUrls"] = { throw FakeCoros.Refusal("Daily download limit reached") }
        val limited = coros.read()
        assertEquals(listOf(0, 0), limited.progress.waiting.map { it.attempts })
        assertTrue(limited.partial)
        assertEquals(1, coros.calls.takeLastWhile { it.first == "queryActivityFitFileDownloadUrls" }.size, "po odmítnutí se dál neptá")
    }

    @Test fun `vypadek uprostred zachova prectene a dny se ctou znovu`() {
        val coros = withDays(FakeCoros().signIn())
        coros.answers["querySleepStages"] = { throw FakeCoros.Offline() }
        val reading = coros.read()
        assertEquals(30, reading.data.days.size)
        assertTrue(reading.partial && reading.data.heartRate.isEmpty())
        assertNull(reading.progress.lastDay)
        coros.answers["queryDevices"] = { throw FakeCoros.Offline() }
        assertTrue(coros.read().let { it.outage is FakeCoros.Offline && it.data == CorosData() })
    }

    @Test fun `neznamy tvar odpovedi se neulozi a diagnostika nenese hodnoty`() {
        val coros = withDays(FakeCoros().signIn())
        coros.answers["querySleepOverview"] = { "Night report\nQuality index: 91\nLocation: Praha 7" }
        val reading = coros.read()
        assertTrue(reading.partial && reading.data.sleepScores.isEmpty())
        val line = reading.trace.first { "unread" in it }
        assertEquals("querySleepOverview unread(Quality index)", line)
        assertEquals("2027-01-02", reading.progress.lastDay, "jeden nesrozumitelný nástroj nezdrží ostatní")
    }

    // ---------- ovladač ----------

    private class Memory : BrandMemory {
        val saved = HashMap<String, ByteArray>()
        override fun get(name: String) = saved[name]
        override fun put(name: String, value: ByteArray?) { if (value == null) saved.remove(name) else saved[name] = value }
    }

    /** Prohlížeč, ve kterém uživatel přístup povolí, nebo odmítne. */
    private fun driver(coros: FakeCoros, allow: () -> Boolean = { true }) = CorosDriver(coros, open = { url ->
        val back = coros.browse(url).let { if (allow()) it else it.replace("code=kod", "error=access_denied") }
        kotlin.concurrent.thread { (URI(back).toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).responseCode }
    }, page = { "ok" }, now = { coros.nowMs })

    private suspend fun CorosDriver.read(source: BrandSource, memory: Memory): List<BrandWatchData> = ArrayList<BrandWatchData>().also { out ->
        val today = day("2027-01-02")
        read(source, BrandRead(false, zone.id, today, today, memory, { false }, {}, { out += it }))
    }

    @Test fun `ucet se pripoji, cte a po odpojeni uz necte`() = runBlocking {
        val coros = withDays(FakeCoros(), records = 2)
        coros.answers["queryDevices"] = { "1. Moje\n Model name: PACE 3" }
        coros.answers["querySleepHrv"] = { "2027-01-01:\n HRV Avg: 46 ms" }
        var allow = false
        val driver = driver(coros) { allow }
        val memory = Memory()
        assertNull(driver.connect(BrandConnect(memory) { null }), "odmítnutí na stránce Corosu není chyba")
        allow = true
        val source = driver.connect(BrandConnect(memory) { null })!!
        assertEquals("Coros PACE 3", source.name)

        val parts = driver.read(source, memory)
        val night = parts.first().nights.first { it.hrvMs != null }
        assertEquals(listOf(50.0, 46.0), listOf(night.restingHeartRate, night.hrvMs))
        assertEquals(listOf("0", "1"), parts.drop(1).map { it.activities.single().activity.externalId }, "každá aktivita se uloží hned")
        assertEquals(Sport.RUNNING to 600.0, parts[1].activities.single().activity.let { it.sport to it.totalTimeS })
        assertTrue(driver.read(source, memory).flatMap { it.activities }.isEmpty())

        assertEquals(source.id, driver.connect(BrandConnect(memory) { null })!!.id)
        assertTrue("progress" in memory.saved, "tentýž účet pokračuje")
        coros.account = "2"
        assertNotEquals(source.id, driver.connect(BrandConnect(memory) { null })!!.id)
        assertTrue("progress" !in memory.saved, "jiný účet začíná od začátku")

        driver.disconnect(source, memory)
        assertEquals(BrandProblem.SIGN_IN, assertFailsWith<BrandException> { driver.read(source, memory) }.problem)
        coros.answers["queryDevices"] = { throw FakeCoros.Offline() }
        driver.connect(BrandConnect(memory) { null })
        assertEquals(BrandProblem.FAILED, assertFailsWith<BrandException> { driver.read(source, memory) }.problem)
    }

    // ---------- tréninky ----------

    private val workout = Workout(
        "w", "4× 1 km", Sport.RUNNING,
        listOf(
            WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600), TargetSpec.HeartRate(110, 135)),
            WorkoutNode.Repeat(4, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(1000), TargetSpec.Pace(270, 285)), WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(90)))),
            WorkoutNode.Step(StepType.COOLDOWN, DurationSpec.LapButton),
        ),
        "já",
    )

    @Test fun `trenink jako trenink v kalendari corosu`() {
        assertEquals(
            """{"sportType":1,"courseName":"P4: 4× 1 km","courseDescription":"Pulse4","sections":[""" +
                """{"sectionType":1,"targetType":2,"targetValue":600,"intensityType":1,"intensityValueStart":110,"intensityValueEnd":135},""" +
                """{"intervalGroup":true,"repeats":4,"sets":[{"sectionType":2,"targetType":1,"targetValue":1000,"intensityType":2,"intensityValueStart":270,"intensityValueEnd":285},""" +
                """{"sectionType":3,"targetType":2,"targetValue":90}]},{"sectionType":4,"targetType":4}]}""",
            CorosWorkouts.course(workout).toString(),
        )
        assertEquals(listOf(listOf(20), listOf(11, 10), listOf(20, 20, 20, 20, 19)), listOf(20, 21, 99).map(CorosWorkouts::repeats))
        val today = day("2027-01-02")
        assertEquals(emptySet(), CorosWorkouts.issues(workout, today.plusDays(90), today))
        assertEquals(setOf(CorosWorkoutIssue.DATE), CorosWorkouts.issues(workout, today.plusDays(91), today))
        assertEquals(setOf(CorosWorkoutIssue.SPORT, CorosWorkoutIssue.TARGET), CorosWorkouts.issues(workout.copy(sport = Sport.STRENGTH), today, today))
    }

    @Test fun `trenink se neposle dvakrat ani po prerusenem spojeni`() {
        val coros = FakeCoros().signIn()
        val date = day("2027-01-03")
        var calendar = ""
        coros.answers["queryTrainingSchedule"] = { calendar.ifEmpty { "No workouts" } }
        coros.answers["createScheduledWorkout"] = { calendar += "2027-01-03\n1. ${(it["course"] as JsonObject).text("courseName")}\n"; "Saved" }
        assertEquals(CorosSent.ADDED, CorosWorkouts.send(coros.client, workout, date))
        assertEquals(CorosSent.ALREADY_THERE, CorosWorkouts.send(coros.client, workout, date))
        assertEquals(1, coros.calls.count { it.first == "createScheduledWorkout" })

        coros.answers["createScheduledWorkout"] = { calendar += "1. P4: jiný\n"; throw FakeCoros.Offline() }
        assertEquals(CorosSent.ADDED, CorosWorkouts.send(coros.client, workout.copy(name = "jiný"), date), "došel, jen se ztratila odpověď")
        coros.answers["createScheduledWorkout"] = { throw FakeCoros.Offline() }
        assertEquals(CorosSent.UNKNOWN, CorosWorkouts.send(coros.client, workout.copy(name = "třetí"), date))
        coros.answers["createScheduledWorkout"] = { throw FakeCoros.Refusal("date out of range") }
        assertFailsWith<CorosRefusedException> { CorosWorkouts.send(coros.client, workout.copy(name = "čtvrtý"), date) }
        assertNotEquals("", calendar)
    }

    private companion object {
        val NIGHT = """
            Sleep stages, wake-up day 2027-01-01
            Main sleep 2026-12-31 22:46:00 – 2027-01-01 05:58:00 (+01:00, 7h12m)
              22:46:00–22:47:00 awake 1m
              22:47:00–23:53:00 light 66m
              23:53:00–00:19:00 deep 26m
              00:19:00–00:19:00 awake 0s
              00:19:00–05:58:00 rem 5h39m (manual)
            Nap 2027-01-01 13:10:00 – 2027-01-01 13:40:00 (+01:00, 30m)
              13:10:00–13:40:00 light 30m

            Sleep detail is not available for wake-up day 2027-01-02.
            Next cursor: 20270103:20270105
        """.trimIndent()
    }
}
