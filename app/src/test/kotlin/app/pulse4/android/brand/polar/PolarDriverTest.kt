package app.pulse4.android.brand.polar

import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandProgress
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSource
import app.pulse4.brand.BrandWatchData
import app.pulse4.domain.Sport
import app.pulse4.withings.HcStage
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.model.PolarSpo2TestData
import com.polar.sdk.api.model.Spo2TestStatus
import com.polar.sdk.api.model.activity.AutomaticSampleTriggerType
import com.polar.sdk.api.model.activity.Polar247HrSamples
import com.polar.sdk.api.model.activity.Polar247HrSamplesData
import com.polar.sdk.api.model.activity.PolarDailySummaryData
import com.polar.sdk.api.model.activity.PolarStepsData
import com.polar.sdk.api.model.sleep.PolarNightlyRechargeData
import com.polar.sdk.api.model.sleep.PolarSleepAnalysisResult
import com.polar.sdk.api.model.sleep.PolarSleepFetchResult
import com.polar.sdk.api.model.sleep.SleepSkinTemperatureResult
import com.polar.sdk.api.model.sleep.SleepWakePhase
import com.polar.sdk.api.model.sleep.SleepWakeState
import com.polar.sdk.api.model.trainingsession.PolarExercise
import com.polar.sdk.api.model.trainingsession.PolarTrainingSession
import com.polar.sdk.api.model.trainingsession.PolarTrainingSessionReference
import fi.polar.remote.representation.protobuf.ExerciseRouteSamples
import fi.polar.remote.representation.protobuf.ExerciseRouteSamples2
import fi.polar.remote.representation.protobuf.ExerciseSamples
import fi.polar.remote.representation.protobuf.ExerciseSamples2
import fi.polar.remote.representation.protobuf.Structures
import fi.polar.remote.representation.protobuf.Training
import fi.polar.remote.representation.protobuf.TrainingSession
import fi.polar.remote.representation.protobuf.Types
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Ovladač Polaru proti napodobeným hodinkám s typy skutečné knihovny. Skutečné hodinky tenhle test nenahradí. */
class PolarDriverTest {
    private val zone = "Europe/Prague"
    private val day = LocalDate.of(2026, 12, 20)
    private val source = BrandSource("1234ABCD", "Polar Vantage V3 1234ABCD")
    private val watch = FakeWatch()
    private val stored = ArrayList<BrandWatchData>()
    private val progress = ArrayList<BrandProgress>()
    private val known = HashSet<String>()
    private val memory = object : BrandMemory {
        val items = HashMap<String, ByteArray>()
        override fun get(name: String) = items[name]
        override fun put(name: String, value: ByteArray?) {
            if (value == null) items.remove(name) else items[name] = value
        }
    }
    private var nearby = listOf(source)
    private val driver = PolarDriver(object : PolarLink {
        override suspend fun nearby() = nearby
        override suspend fun opened(source: BrandSource, interactive: Boolean, block: suspend (PolarWatch) -> Unit) = block(watch)
    })

    private inner class FakeWatch : PolarWatch {
        override var features = PolarFeature.entries.toSet()
        override val batteryPercent = 64
        var free = true
        var ended = 0
        var failing: Exception? = null
        var failingTraining: Exception? = null
        val sessions = LinkedHashMap<String, PolarTrainingSession>()
        override suspend fun startSync() = free
        override suspend fun endSync() {
            ended++
        }
        override suspend fun summaries(from: LocalDate, to: LocalDate) =
            listOf(PolarDailySummaryData(day, activityCalories = 300, trainingCalories = 450, bmrCalories = 1_700, steps = 8_000, activityDistance = 6_100f))
        override suspend fun steps(from: LocalDate, to: LocalDate) = listOf(PolarStepsData(day.minusDays(1), 0), PolarStepsData(day, 8_200))
        override suspend fun heartRate(day: LocalDate) = if (day != this@PolarDriverTest.day) emptyList() else listOf(
            Polar247HrSamplesData(
                day,
                listOf(
                    Polar247HrSamples(LocalTime.of(10, 0), listOf(60), AutomaticSampleTriggerType.TRIGGER_TYPE_TIMED),
                    Polar247HrSamples(LocalTime.of(10, 5), List(120) { 150 }, AutomaticSampleTriggerType.TRIGGER_TYPE_HIGH_ACTIVITY),
                ),
            ),
        )
        override suspend fun sleep(from: LocalDate, to: LocalDate) = listOf(PolarSleepFetchResult.NotFound(day.minusDays(1)), PolarSleepFetchResult.Available(day, night()))
        override suspend fun recharge(from: LocalDate, to: LocalDate): List<PolarNightlyRechargeData> {
            failing?.let { throw it }
            return listOf(recharge())
        }
        override suspend fun spo2(from: LocalDate, to: LocalDate) = listOf(
            PolarSpo2TestData(testTime = "2026-12-20 08:30:00", timeZoneOffsetMinutes = 60, testStatus = Spo2TestStatus.PASSED, bloodOxygenPercent = 97),
            PolarSpo2TestData(testTime = "2026-12-20 08:40:00", timeZoneOffsetMinutes = 60, testStatus = Spo2TestStatus.INCONCLUSIVE_TOO_LOW_OVERALL_QUALITY, bloodOxygenPercent = 80),
        )
        override suspend fun trainings(from: LocalDate, to: LocalDate) = sessions.values.map { it.reference }
        override suspend fun training(reference: PolarTrainingSessionReference): PolarTrainingSession {
            failingTraining?.let { throw it }
            return sessions.getValue(reference.path)
        }
    }

    private fun night() = PolarSleepAnalysisResult(
        sleepStartTime = day.minusDays(1).atTime(23, 0).atZone(ZoneId.of(zone)), sleepEndTime = day.atTime(7, 0).atZone(ZoneId.of(zone)), lastModified = null, sleepGoalMinutes = 480,
        sleepWakePhases = listOf(
            SleepWakePhase(0, SleepWakeState.NONREM12), SleepWakePhase(3_600, SleepWakeState.NONREM3), SleepWakePhase(7_200, SleepWakeState.REM), SleepWakePhase(10_800, SleepWakeState.WAKE),
        ),
        snoozeTime = null, alarmTime = null, sleepStartOffsetSeconds = 0, sleepEndOffsetSeconds = 0, userSleepRating = null, deviceId = null, batteryRanOut = false, sleepCycles = null,
        sleepResultDate = day, originalSleepRange = null, sleepSkinTemperatureResult = SleepSkinTemperatureResult(day, 34.5f, 0.1f),
    )

    private fun recharge() = PolarNightlyRechargeData(
        LocalDateTime.of(day, LocalTime.of(7, 5)), null, null, null, null, null, null, meanNightlyRecoveryRRI = 1_200, meanNightlyRecoveryRMSSD = 55, meanNightlyRecoveryRespirationInterval = 4_000,
        null, null, null, null, null, null, null, null, null, sleepResultDate = day,
    )

    private fun duration(seconds: Int): Types.PbDuration = Types.PbDuration.newBuilder().setHours(seconds / 3_600).setMinutes(seconds / 60 % 60).setSeconds(seconds % 60).build()
    private fun date(): Types.PbDate = Types.PbDate.newBuilder().setYear(2026).setMonth(12).setDay(20).build()
    private fun time(h: Int, m: Int = 0, s: Int = 0): Types.PbTime = Types.PbTime.newBuilder().setHour(h).setMinute(m).setSeconds(s).build()
    private fun local(h: Int, m: Int = 0): Types.PbLocalDateTime = Types.PbLocalDateTime.newBuilder().setDate(date()).setTime(time(h, m)).setOBSOLETETrusted(true).setTimeZoneOffset(60).build()
    private fun base(seconds: Int, sport: Long = 1): Training.PbExerciseBase =
        Training.PbExerciseBase.newBuilder().setStart(local(18)).setDuration(duration(seconds)).setSport(Structures.PbSportIdentifier.newBuilder().setValue(sport)).setAscent(12f).build()

    private fun add(clock: String, exercises: List<PolarExercise>, summary: TrainingSession.PbTrainingSession.Builder.() -> Unit = {}) {
        val path = "/U/0/20261220/E/$clock/TSESS.BPB"
        val s = TrainingSession.PbTrainingSession.newBuilder().setStart(local(18)).setExerciseCount(exercises.size).apply(summary).build()
        watch.sessions[path] = PolarTrainingSession(PolarTrainingSessionReference(day, path, emptyList(), exercises), s, exercises)
    }

    private fun read() = runBlocking { driver.read(source, BrandRead(true, zone, day, day.minusDays(1), memory, { it in known }, progress::add) { stored += it }) }
    private fun workout() = stored.flatMap { it.activities }.single()
    private fun utc(text: String) = Instant.parse(text).toEpochMilli()

    @Test
    fun `a day and a night are read and the connection is closed properly`() {
        read()
        val first = stored.first()
        val d = first.days.single { it.date == day }
        assertEquals(listOf<Number?>(8_200, 750.0, 2_450.0), listOf(d.steps, d.activeKcal, d.totalKcal))
        assertNull(first.days.single { it.date != day }.steps)
        val night = first.sleep.single()
        assertEquals(listOf(HcStage.LIGHT, HcStage.DEEP, HcStage.REM, HcStage.AWAKE), night.stages.map { it.stage })
        assertEquals(night.endMs, night.stages.last().endMs)
        assertEquals(listOf(50.0, 55.0, 15.0), first.nights.single().let { listOf(it.restingHeartRate, it.hrvMs, it.respirationPerMin) })
        assertEquals(utc("2026-12-20T07:30:00Z") to 97.0, first.spo2.single().let { it.atMs to it.value })
        assertEquals(34.5, first.temperature.single().value)
        assertEquals(64, first.batteryPercent)
        // Pět minut klidu a dvě minuty sportu: každá minuta váží stejně.
        assertEquals(List(5) { 60.0 } + List(2) { 150.0 }, stored.flatMap { it.heartRate }.map { it.value })
        assertEquals(utc("2026-12-20T09:05:00Z"), stored.flatMap { it.heartRate }[5].atMs)
        assertEquals(1, watch.ended)
    }

    @Test
    fun `a run with a pause keeps real times and the route`() {
        val samples = ExerciseSamples.PbExerciseSamples.newBuilder().setRecordingInterval(duration(1)).addAllHeartRateSamples(listOf(120, 121, 0, 123)).addAllSpeedSamples(listOf(10.8f, 10.8f, 10.8f, 10.8f))
            .addHeartRateOffline(Types.PbSensorOffline.newBuilder().setStartIndex(2).setStopIndex(2))
            .addPauseTimes(Structures.PbPauseTime.newBuilder().setStartTime(duration(1)).setDuration(duration(60))).build()
        val route = ExerciseRouteSamples.PbExerciseRouteSamples.newBuilder().addAllDuration(listOf(0, 3_000)).addAllLatitude(listOf(50.0, 50.001)).addAllLongitude(listOf(14.0, 14.001)).addAllGpsAltitude(listOf(200, 201)).build()
        add("180000", listOf(PolarExercise(0, "", exerciseSummary = base(4), samples = samples, route = route))) {
            setDuration(duration(4)).setDistance(12f).setCalories(3).setHeartRate(TrainingSession.PbSessionHeartRateStatistics.newBuilder().setAverage(121).setMaximum(123))
        }
        read()
        val a = workout().activity
        assertEquals("20261220180000", a.externalId)
        assertEquals(Sport.RUNNING, a.sport)
        assertEquals(utc("2026-12-20T17:00:00Z"), a.startUtcMs)
        assertEquals(listOf<Number?>(64.0, 4.0, 12.0, 12.0, 121, 3.0), listOf(a.totalTimeS, a.movingTimeS, a.distanceM, a.ascentM, a.avgHeartRate, a.caloriesKcal))
        val track = workout().track
        assertEquals(listOf(0L, 1L, 62L, 63L), track.map { (it.tMs - a.startUtcMs) / 1_000 })
        assertEquals(listOf(120, 121, null, 123), track.map { it.heartRate })
        assertEquals(3.0, track[0].speedMps!!, 1e-6)
        assertEquals(50.001 to 201.0, track[3].lat to track[3].elevationM)
        assertEquals(listOf(BrandProgress(1, 1)), progress)
    }

    @Test
    fun `the compressed form with reference points gives the same values`() {
        fun list(type: Types.PbSampleType) = ExerciseSamples2.PbExerciseIntervalledSample2List.newBuilder().setSampleType(type).setRecordingIntervalMs(1_000)
        fun sync(index: Int) = ExerciseSamples2.PbExerciseSamplesSyncPoint.newBuilder().setIndex(index)
        val samples = ExerciseSamples2.PbExerciseSamples2.newBuilder()
            .addExerciseIntervalledSample2List(list(Types.PbSampleType.SAMPLE_TYPE_HEART_RATE).addSyncPoint(sync(0).setHeartRateSample(100)).addSyncPoint(sync(2).setHeartRateSample(130)).addAllHeartRateSamples(listOf(0, 5, 9, -2)))
            .addExerciseIntervalledSample2List(list(Types.PbSampleType.SAMPLE_TYPE_SPEED).addSyncPoint(sync(0).setSpeedSample(7.2f)).addAllSpeedSamples(listOf(0, 3_600, 0, -3_600)))
            .addExerciseIntervalledSample2List(list(Types.PbSampleType.SAMPLE_TYPE_DISTANCE).addSyncPoint(sync(0).setDistanceSample(0f)).addAllDistanceSamples(listOf(0, 25, 30, 20))).build()
        val gps = Types.PbSystemDateTime.newBuilder().setDate(date()).setTime(time(17)).setTrusted(true)
        val route = ExerciseRouteSamples2.PbExerciseRouteSamples2.newBuilder()
            .addSyncPoint(ExerciseRouteSamples2.PbExerciseRouteSyncPoint.newBuilder().setIndex(0).setLocation(ExerciseRouteSamples2.PbLocationSyncPoint.newBuilder().setLatitude(50.0).setLongitude(14.0)).setGpsDateTime(gps).setAltitude(20_000))
            .addAllLatitude(listOf(0L, 100L)).addAllLongitude(listOf(0L, -100L)).addAllTimestamp(listOf(0, 3)).addAllAltitude(listOf(0L, 2L)).build()
        add("180000", listOf(PolarExercise(0, "", exerciseSummary = base(4, sport = 2), samplesAdvanced = samples, routeAdvanced = route)))
        read()
        val track = workout().track
        assertEquals(Sport.CYCLING, workout().activity.sport)
        assertEquals(listOf(100, 105, 130, 128), track.map { it.heartRate })
        assertEquals(listOf(2.0, 3.0, 3.0, 2.0), track.map { Math.round(it.speedMps!! * 1_000) / 1_000.0 })
        assertEquals(listOf(0.0, 2.5, 5.5, 7.5), track.map { it.distanceM })
        assertEquals(50.00001, track[3].lat!!, 1e-9)
        assertEquals(13.99999, track[3].lon!!, 1e-9)
        assertEquals(listOf(200.0, 202.0), listOf(track[0].elevationM, track[3].elevationM))
    }

    @Test
    fun `an unknown sport keeps its name and known workouts are not read again`() {
        add("180000", listOf(PolarExercise(0, "", exerciseSummary = base(600, sport = 999)))) { setSessionName(Structures.PbOneLineText.newBuilder().setText("Padel")) }
        add("190000", emptyList())
        known += "20261220190000"
        read()
        assertEquals(Sport.OTHER to "Padel", workout().activity.let { it.sport to it.title })
        assertTrue(workout().track.isEmpty())
    }

    @Test
    fun `one unreadable part does not stop the others and is given up after three attempts`() {
        add("180000", listOf(PolarExercise(0, "", exerciseSummary = base(600))))
        watch.failing = IOException("bad file")
        watch.failingTraining = IOException("bad workout")
        repeat(2) { assertEquals(BrandProblem.FAILED, assertFailsWith<BrandException> { read() }.problem) }
        assertTrue(stored.any { it.days.isNotEmpty() && it.nights.isEmpty() })
        read()
        progress.clear()
        read()
        assertTrue(progress.isEmpty(), "vadný trénink se dál nezkouší")
        watch.failing = PolarOperationNotSupported()
        read()
        watch.failing = null
        read()
        assertEquals(1, stored.last { it.days.isNotEmpty() }.nights.size)
    }

    @Test
    fun `a lost connection ends the reading and a busy or live only watch says so`() {
        watch.failing = PolarDeviceDisconnected()
        assertFailsWith<PolarDeviceDisconnected> { read() }
        assertEquals(1, watch.ended)
        watch.free = false
        assertEquals(BrandProblem.BUSY, assertFailsWith<BrandException> { read() }.problem)
        watch.features = emptySet()
        assertEquals(BrandProblem.UNSUPPORTED, assertFailsWith<BrandException> { read() }.problem)
    }

    @Test
    fun `adding offers what is nearby`() = runBlocking {
        assertEquals(source, driver.connect(BrandConnect(memory) { it.first() }))
        nearby = emptyList()
        assertEquals(BrandProblem.NOT_FOUND, assertFailsWith<BrandException> { driver.connect(BrandConnect(memory) { null }) }.problem)
    }
}
