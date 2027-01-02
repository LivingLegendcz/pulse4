package app.pulse4.suunto.ble

import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandProgress
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandWatchData
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.durationS
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SuuntoReaderTest {
    private val zone = ZoneId.of("Europe/Prague")
    private fun ms(text: String) = Instant.parse(text).toEpochMilli()
    private val now = ms("2026-12-20T12:00:00Z")
    private val midnight = ms("2026-12-18T23:00:00Z")
    private val run = ms("2026-12-20T07:00:00Z")

    private class Kept : SuuntoSink {
        val blocks = ArrayList<SuuntoBlock>()
        val resources = ArrayList<SuuntoResources>()
        val sleep = ArrayList<SuuntoSleep>()
        val workouts = ArrayList<SuuntoWorkout>()
        val progress = ArrayList<Triple<Long, Int, Int>>()
        override suspend fun blocks(blocks: List<SuuntoBlock>) { this.blocks += blocks }
        override suspend fun resources(resources: List<SuuntoResources>) { this.resources += resources }
        override suspend fun sleep(sleep: List<SuuntoSleep>) { this.sleep += sleep }
        override suspend fun workout(workout: SuuntoWorkout) { workouts += workout }
        override fun starting(id: Long, index: Int, count: Int) { progress += Triple(id, index, count) }
    }

    private val watch = FakeSuuntoWatch()
    private val kept = Kept()

    private suspend fun read(maxWorkouts: Int = 99, skip: (Long) -> Boolean = { false }): SuuntoReport {
        val reader = SuuntoReader(watch, Provider.GARMIN_DIRECT, zone) { now }
        watch.deliver = reader::onNotify
        return reader.read(midnight, kept, maxWorkouts, skip)
    }

    /** Běh 100 s: oprava výšky po 20 s, pauza od 40. do 60. s, pak dalších 40 s. */
    private fun recording(startMs: Long, offsetMin: Int): ByteArray = WatchData.file("SBEM0103", buildList {
        add(WatchData.position(startMs, offsetMin, 50.0, 14.0))
        for (s in 1..100) {
            add(WatchData.sensors(0, 120 + s / 10, 80, if (s < 20) 250 else 200))
            if (s == 20) add(WatchData.altitudeFix(0, -50.0))
            if (s == 40) add(WatchData.pause(0, true))
            if (s == 60) add(WatchData.pause(0, false))
            add(WatchData.moved(1000, 100, -100))
        }
    })

    private fun store(startMs: Long, sport: Int = 3, offsetMin: Int = 60) {
        watch.workouts[startMs / 1000] = FakeSuuntoWatch.Stored(
            WatchData.DESCRIPTORS,
            WatchData.summary(startMs, offsetMin, durationS = 100, pauseS = 20, distanceM = 1500, steps = 210, kcal = 25.0, sport = sport, lapS = 50),
            WatchData.pack(recording(startMs, offsetMin)),
        )
    }

    @Test
    fun framesMatchRecordedOnes() {
        val path = "/Logbook/Entries"
        val get = Frame(FrameType.GET, 0x04AF, bytes(1, 0x80, 0, path.length) + path.toByteArray()).encode()
        assertEquals("7ea50a1400af04018000102f4c6f67626f6f6b2f456e7472696573eecbb1ed7e", get.joinToString("") { "%02x".format(it) })
        // Každá hodnota bajtu včetně značek projde i po malých kusech, poškozený rámec zmizí.
        val body = ByteArray(256) { it.toByte() }
        val wire = Frame(FrameType.BULK, 0x7E7D, body).encode()
        val decoder = FrameDecoder()
        val frames = wire.toList().chunked(7).flatMap { decoder.feed(it.toByteArray()) }
        assertContentEquals(body, frames.single().body)
        wire[9] = (wire[9].toInt() xor 1).toByte()
        assertTrue(decoder.feed(wire).isEmpty())
    }

    @Test
    fun unpacksLiteralsAndRepeats() {
        // „ab“ a pak pět bajtů ze vzdálenosti 2: 1 01100001 1 01100010 0 0000001 00100
        assertEquals("abababa", String(unpack(bytes(0b10110000, 0b11011000, 0b10000000, 0b01001000))))
        assertEquals(0.2 to -1000.0, linear("x/5-1000")?.let { Math.round(it.first * 1e9) / 1e9 to it.second })
        assertEquals(Math.PI / 1.8e9, linear("PI*x/(10^7*180)")!!.first, 1e-18)
        assertNull(linear("x*x"))
        assertNull(linear("sin(x)"))
    }

    @Test
    fun workoutHasTrackPausesAltitudeAndSummary() = runTest {
        store(run)
        val report = read()
        assertEquals(emptyList(), report.problems.filterNot { it.startsWith("spánek") })
        val (activity, track) = kept.workouts.single().let { it.activity to it.track }
        assertEquals(Sport.RUNNING, activity.sport)
        assertEquals((run / 1000).toString(), activity.externalId)
        assertEquals(run, activity.startUtcMs)
        assertEquals("Europe/Prague", activity.zoneId)
        assertEquals(80.0, activity.durationS)
        assertEquals(1500.0, activity.distanceM)
        assertEquals(210, activity.steps)
        assertEquals(25.0, activity.caloriesKcal!!, 0.01)
        assertEquals(150 to 180, activity.avgHeartRate to activity.maxHeartRate)
        assertEquals(listOf(50.0 to 144), activity.laps.map { it.durationS to it.avgHeartRate })
        assertNull(activity.laps.single().maxHeartRate)
        assertEquals(50.0, track.first().lat!!, 1e-7)
        assertEquals(50.001, track.last().lat!!, 1e-6)
        assertEquals(13.999, track.last().lon!!, 1e-6)
        assertTrue(track.none { it.tMs in run + 40_000 until run + 59_000 }, "V pauze žádný bod")
        assertEquals(setOf(200.0), track.map { Math.round(it.elevationM!!).toDouble() }.toSet(), "Oprava výšky nesmí udělat schod")
        assertEquals(160, track.last().cadence)
        assertEquals(Triple(run / 1000, 1, 1), kept.progress.single())
    }

    @Test
    fun workoutInAnotherZoneKeepsItsLocalTime() = runTest {
        store(run, sport = 999, offsetMin = -210)
        read()
        val activity = kept.workouts.single().activity
        assertEquals("-03:30", activity.zoneId)
        assertEquals(run, activity.startUtcMs)
        assertEquals("other", activity.garminType)
    }

    @Test
    fun newestFirstSkipsKnownAndClosesWhatItOpened() = runTest {
        val starts = (0 until 7).map { run - it * 86_400_000L }.reversed()
        starts.forEach { store(it) }
        val report = read(maxWorkouts = 4) { it == starts.last() / 1000 }
        assertEquals(starts.dropLast(1).takeLast(4).reversed(), kept.workouts.map { it.activity.startUtcMs })
        assertEquals(4, report.storedWorkouts)
        assertTrue(watch.openHandles.values.count { it.startsWith("/Logbook/byId") } <= 1)
    }

    @Test
    fun brokenTransferIsNotStoredAndOthersContinue() = runTest {
        store(run)
        store(run - 86_400_000L)
        watch.workouts[run / 1000] = watch.workouts.getValue(run / 1000).let { FakeSuuntoWatch.Stored(it.descriptors, it.summary, it.packed.copyOf(700), it.size) }
        val report = read()
        assertEquals(1, report.storedWorkouts)
        assertEquals(listOf(run - 86_400_000L), kept.workouts.map { it.activity.startUtcMs })
        assertTrue(report.problems.none { (run / 1000).toString() in it }, "Čas tréninku nepatří do diagnostiky")
    }

    @Test
    fun differentListedSizeIsAcceptedWhenDataReachTheEnd() = runTest {
        store(run)
        watch.workouts[run / 1000] = watch.workouts.getValue(run / 1000).let { FakeSuuntoWatch.Stored(it.descriptors, it.summary, it.packed, it.size + 40) }
        assertEquals(1, read().storedWorkouts)
    }

    @Test
    fun dayBlocksGoThroughAllPagesFromMidnight() = runTest {
        for (i in -3 until 60) {
            watch.blocks += WatchData.block(midnight + i * 600_000L + 430, steps = 10 + i, kcal = 2.0, bpm = if (i % 2 == 0) 60 else null)
            if (i % 3 == 0) watch.resources += le((midnight + i * 600_000L) / 1000, 4) + bytes(70, 1, 0, 0)
        }
        read()
        assertEquals((0 until 60).map { midnight + it * 600_000L }, kept.blocks.map { it.timeMs })
        assertEquals((0 until 60).sumOf { 10 + it }, kept.blocks.sumOf { it.steps })
        assertEquals(120.0, kept.blocks.sumOf { it.activeKcal }, 0.01)
        assertEquals(listOf(60, null), kept.blocks.take(2).map { it.heartRate }, "Bez měření zůstává v datech stará hodnota")
        assertEquals(20, kept.resources.size)
        assertEquals(70, kept.resources.first().percent)
    }

    @Test
    fun sleepWithStagesAndTheFileIsDeleted() = runTest {
        val start = ms("2026-12-19T22:00:00Z")
        val stages = listOf(Triple(2, start, 3600), Triple(3, start + 3_600_000, 3600), Triple(0, start + 7_200_000, 600), Triple(1, start + 7_800_000, 3000))
        watch.sleep = WatchData.file("SBEM0102", WatchData.night(start, 10_800, hrv = 42, quality = 81, stages))
        read()
        val night = kept.sleep.single()
        assertEquals(start to start + 10_800_000, night.startMs to night.endMs)
        assertEquals(10_200, night.asleepS)
        assertEquals(listOf(SuuntoStage.LIGHT, SuuntoStage.DEEP, SuuntoStage.AWAKE, SuuntoStage.REM), night.stages.map { it.stage })
        assertEquals(42, night.hrvMs)
        assertEquals(81, night.qualityPercent)
        assertEquals(48 to 54, night.minHeartRate to night.avgHeartRate)
        assertEquals(listOf("/Dev/FileSystem/FileDelete" to "mdsSlp.sbm"), watch.written)
        assertEquals(false, watch.sleepFileExists)
    }

    @Test
    fun olderWatchSleepsInSegmentsWithoutInventedValues() = runTest {
        val first = ms("2026-12-19T21:10:00Z")
        val second = ms("2026-12-20T01:25:00Z")
        val old = ms("2026-11-01T21:00:00Z")
        watch.sleep = WatchData.file("SBEM0102", WatchData.segment(old, 400) + WatchData.segment(first, 240) + WatchData.segment(second, 180))
        read()
        assertEquals(listOf(first, second), kept.sleep.map { it.startMs })
        val night = kept.sleep.first()
        assertEquals(first + 240 * 60_000L - 400, night.endMs)
        assertEquals(900, night.deepS)
        assertTrue(night.stages.isEmpty())
        for (missing in listOf(night.lightS, night.remS, night.qualityPercent, night.minHeartRate, night.avgHeartRate, night.hrvMs)) assertNull(missing)
    }

    @Test
    fun watchWithoutSleepStillGivesTheRest() = runTest {
        store(run)
        val report = read()
        assertEquals(1, report.storedWorkouts)
        assertNotNull(report.problems.singleOrNull { it.startsWith("spánek") })
        assertTrue(watch.written.isEmpty())
    }

    @Test
    fun oneSilentPartIsSkippedButTwoMeanLostConnection() = runTest {
        store(run)
        watch.silentPaths = setOf("/Activity/TrendData")
        assertEquals(1, read().storedWorkouts)
        watch.sleep = WatchData.file("SBEM0102", emptyList())
        watch.silentPaths = setOf("/Activity/TrendData", "/Daily/Sleep/Timeline/Data")
        assertFailsWith<SuuntoSilentException> { read() }
    }

    private class Memory : BrandMemory {
        val files = HashMap<String, ByteArray>()
        override fun get(name: String) = files[name]
        override fun put(name: String, value: ByteArray?) { if (value == null) files -= name else files[name] = value }
    }

    private val memory = Memory()
    private val parts = ArrayList<BrandWatchData>()
    private val steps = ArrayList<BrandProgress>()

    private suspend fun brandRead(interactive: Boolean = true, today: String = "2026-12-20", from: String = "2026-12-19", known: Set<String> = emptySet()) {
        parts.clear()
        val how = BrandRead(interactive, zone.id, LocalDate.parse(today), LocalDate.parse(from), memory, known::contains, { steps += it }, { parts += it })
        SuuntoBrandRead(how) { now }.read(watch) { watch.deliver = it }
    }

    @Test
    fun brandReadHandsOverDaysNightsEnergyAndWorkouts() = runTest {
        store(run)
        store(run - 86_400_000L)
        for (i in 0 until 200) watch.blocks += WatchData.block(midnight + i * 600_000L, steps = 1, kcal = 2.0, bpm = 60)
        watch.resources += le(midnight / 1000, 4) + bytes(70, 1, 0, 0)
        watch.resources += le(midnight / 1000 + 1800, 4) + bytes(72, 1, 0, 0)
        // Noc rozdělená probuzením začala ještě před prvním čteným dnem, musí přijít celá.
        watch.sleep = WatchData.file("SBEM0102", WatchData.segment(ms("2026-12-18T02:00:00Z"), 100) + WatchData.segment(midnight - 3 * 3_600_000L, 170) + WatchData.segment(midnight, 300))
        brandRead(known = setOf((run / 1000 - 86_400).toString()))
        val days = parts.flatMap { it.days }
        assertEquals(listOf("2026-12-19" to 144, "2026-12-20" to 56), days.map { it.date.toString() to it.steps })
        assertEquals(288.0, days.first().activeKcal!!, 0.01)
        assertEquals(200, parts.sumOf { it.heartRate.size })
        assertEquals(listOf(70.0, 72.0), parts.flatMap { it.energy }.map { it.value })
        assertEquals(listOf(midnight - 3 * 3_600_000L, midnight), parts.flatMap { it.sleep }.map { it.startMs })
        assertEquals(listOf((run / 1000).toString()), parts.flatMap { it.activities }.map { it.activity.externalId })
        assertEquals(listOf(BrandProgress(1, 1)), steps)
        assertTrue(memory.files.isEmpty())
    }

    @Test
    fun brandReadLeavesOutTheCutOldestDay() = runTest {
        for (i in 30 until 300) watch.blocks += WatchData.block(midnight + i * 600_000L, steps = 1, kcal = 2.0, bpm = null)
        brandRead(today = "2026-12-26")
        assertEquals("2026-12-20", parts.flatMap { it.days }.first().date.toString(), "Neúplný součet by přepsal dřívější úplný")
        brandRead()
        assertEquals("2026-12-19", parts.flatMap { it.days }.first().date.toString(), "Hodinky zapnuté až během dne")
    }

    @Test
    fun brokenWorkoutIsTriedThreeTimesAndThenOnlyOnRequest() = runTest {
        store(run)
        watch.sleep = WatchData.file("SBEM0102", emptyList())
        val good = watch.workouts.getValue(run / 1000)
        watch.workouts[run / 1000] = FakeSuuntoWatch.Stored(good.descriptors, good.summary, good.packed.copyOf(700), good.size)
        repeat(5) { brandRead(interactive = false) }
        assertEquals(3, steps.size)
        watch.workouts[run / 1000] = good
        brandRead()
        assertEquals(1, parts.sumOf { it.activities.size })
        assertTrue(memory.files.isEmpty())
    }

    @Test
    fun missedDaysAreReadAgainAndSilenceHasAReason() = runTest {
        watch.sleep = WatchData.file("SBEM0102", emptyList())
        for (i in 0 until 200) watch.blocks += WatchData.block(midnight + i * 600_000L, steps = 1, kcal = 2.0, bpm = null)
        watch.silentPaths = setOf("/Activity/TrendData")
        brandRead()
        watch.silentPaths = emptySet()
        brandRead(from = "2026-12-20")
        assertEquals("2026-12-19", parts.flatMap { it.days }.first().date.toString())
        brandRead(from = "2026-12-20")
        assertEquals("2026-12-20", parts.flatMap { it.days }.first().date.toString())
        val mute = SuuntoTransport { }
        suspend fun problem(interactive: Boolean) = assertFailsWith<BrandException> {
            SuuntoBrandRead(BrandRead(interactive, zone.id, LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-20"), memory, { false }, {}, {})) { now }.read(mute) { }
        }.problem
        assertEquals(BrandProblem.SIGN_IN to BrandProblem.NOT_FOUND, problem(true) to problem(false))
    }

    @Test
    fun namesAndKinds() {
        assertEquals("Suunto 9 PeakPro", SuuntoGatt.modelName("Suunto 9 PeakPro 223412345678"))
        assertEquals("Suunto Race", SuuntoGatt.modelName("Suunto Race 2412A0001234"))
        assertEquals("Suunto 9", SuuntoGatt.modelName("Suunto 9"))
        assertNull(SuuntoGatt.modelName("Polar Loop"))
        // Každé číslo sportu musí mít druh, který Pulse4 zná.
        assertTrue((0..120).all { ActivityKinds.of(SuuntoSports.kind(it)) != null })
        assertEquals(Sport.HIKING, SuuntoSports.sport(96))
    }
}
