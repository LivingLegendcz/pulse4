package app.pulse4.android.brand

import app.pulse4.android.di.ActivityEditing
import app.pulse4.android.di.DeletedActivities
import app.pulse4.android.di.RoomActivityStore
import app.pulse4.android.di.WithingsTestEnv
import app.pulse4.android.data.toRow
import app.pulse4.brand.BrandActivity
import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandDay
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandLink
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSource
import app.pulse4.brand.BrandWatchData
import app.pulse4.brand.SourceBrand
import app.pulse4.coros.CorosDriver
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TimeRules
import app.pulse4.domain.TrackPoint
import app.pulse4.fit.FitImporter
import app.pulse4.fit.FitResult
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import app.pulse4.withings.HcSleep
import com.garmin.fit.BufferEncoder
import com.garmin.fit.DateTime
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout

/** Společná část dalších značek nad skutečnou databází a s vymyšleným ovladačem. */
class BrandSourceServiceTest {
    private val env = WithingsTestEnv()
    private val db = env.db
    private val zone = env.sl.settings.zoneId
    private val now = System.currentTimeMillis()
    private val today: LocalDate = TimeRules.localDate(now, zone)
    private val watch = BrandSource("w1", "Hodinky")
    private val driver = FakeDriver()
    private val phone = FakePhone()
    private val service = BrandSourceService(env.sl.context, env.sl, driver, Mutex(), phone)
    private val activities = RoomActivityStore(db)

    @AfterTest
    fun tearDown() = env.close()

    @Test
    fun `Coros takes only the workouts it can hold and says why not`() = runBlocking {
        val coros = BrandSourceService(env.sl.context, env.sl, CorosDriver({ error("síť") }, open = {}, page = { "" }), Mutex(), phone)
        val run = Workout("w", "Běh", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), "já")
        assertFalse(coros.signedIn)
        val (_, strength) = coros.sendWorkout(run.copy(sport = Sport.STRENGTH), today, today)
        val (sent, signIn) = coros.sendWorkout(run, today, today)
        assertFalse(sent)
        assertTrue("kolo" in strength!! && "Přihlášení" in signIn!!, "$strength / $signIn")
    }

    private inner class FakeDriver(override val brand: SourceBrand = SourceBrand.POLAR) : BrandDriver {
        override val link = BrandLink.BLUETOOTH
        var nearby = listOf(watch)
        var reading: suspend (BrandRead) -> Unit = {}
        val reads = ArrayList<BrandRead>()
        var disconnected = false
        override suspend fun connect(how: BrandConnect) = how.choose(nearby)
        override suspend fun read(source: BrandSource, how: BrandRead) {
            reads += how
            reading(how)
        }
        override suspend fun disconnect(source: BrandSource, memory: BrandMemory) {
            disconnected = true
        }
    }

    private class FakePhone : BrandPhone {
        var scheduled: Boolean? = null
        override fun mayRead() = true
        override fun schedule(enabled: Boolean) {
            scheduled = enabled
        }
        override suspend fun foreground(work: suspend () -> Unit) = work()
    }

    private fun at(hour: Int, minute: Int = 0, day: LocalDate = today.minusDays(1)) = day.atTime(hour, minute).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
    private fun workout(id: String, startMs: Long = at(18), seconds: Double = 3_600.0) = Activity("", Provider.MANUAL, "", id, Sport.RUNNING, startMs, zone, seconds)
    private fun garmin(startMs: Long = at(18, 2)) = workout("77", startMs).copy(id = "garmin-77", provider = Provider.GARMIN_PERSONAL, accountId = "g")
    private fun data(vararg a: Activity) = BrandWatchData(activities = a.map { BrandActivity(it, listOf(TrackPoint(it.startUtcMs, 50.0, 14.0))) })
    private fun rows(type: MetricType, day: LocalDate = today) = db.observations().ofProvider(Provider.POLAR_DIRECT.name, listOf(type.name), day.toString(), day.toString())
    private fun added(reading: suspend (BrandRead) -> Unit = {}) = runBlocking {
        driver.reading = reading
        service.connect().join()
    }

    @Test
    fun `adding reads from the first day and the next reading only from the last one`() = runBlocking {
        added { it.store(BrandWatchData(days = listOf(BrandDay(today, steps = 1_200)), batteryPercent = 80)) }
        val s = service.state()
        assertEquals(watch to 80, s.source to s.batteryPercent)
        assertNull(s.problem)
        assertNotNull(s.lastReadMs)
        assertEquals(true, phone.scheduled)
        assertEquals(today.minusDays(13), driver.reads.single().fromDay)
        assertEquals(1_200.0, rows(MetricType.STEPS).single().value)
        service.syncScheduled()
        assertEquals(1, driver.reads.size, "odstup od posledního čtení")
        service.syncScheduled(now + 3_600_000L)
        assertEquals(today.minusDays(1) to false, driver.reads.last().let { it.fromDay to it.interactive })
    }

    @Test
    fun `the user picks from several watches and may cancel`() = runBlocking {
        driver.nearby = listOf(watch, BrandSource("w2", "Cizí"))
        var job = service.connect()
        assertEquals(2, service.now.first { it.choices.isNotEmpty() }.choices.size)
        service.answer(null)
        job.join()
        assertNull(service.state().source)
        job = service.connect()
        service.now.first { it.choices.isNotEmpty() }
        service.answer(driver.nearby[1])
        job.join()
        assertEquals("w2", service.state().source?.id)
    }

    @Test
    fun `parts stored before a failure stay and the next reading goes back to the same day`() = runBlocking {
        added {
            it.store(data(workout("a")))
            throw BrandException(BrandProblem.NOT_FOUND, "gone")
        }
        assertEquals(BrandProblem.NOT_FOUND, service.state().problem)
        assertNull(service.state().lastReadMs)
        assertNotNull(activities.get("polar-a"))
        assertTrue(activities.hasTrack("polar-a"))
        driver.reading = { }
        service.readNow().join()
        assertEquals(today.minusDays(13), driver.reads.last().fromDay)
        assertTrue(driver.reads.last().known("a"))
        assertFalse(driver.reads.last().known("b"))
        // Na pozadí: mimo dosah se nehlásí, neplatné přihlášení ano, a pak se už samo nezkouší.
        driver.reading = { throw BrandException(BrandProblem.NOT_FOUND, "away") }
        service.syncScheduled(now + 3_600_000L)
        assertNull(service.state().problem)
        driver.reading = { throw BrandException(BrandProblem.SIGN_IN, "expired") }
        service.syncScheduled(now + 7_200_000L)
        assertEquals(BrandProblem.SIGN_IN, service.state().problem)
        val reads = driver.reads.size
        service.syncScheduled(now + 14_400_000L)
        assertEquals(reads, driver.reads.size)
    }

    @Test
    fun `removing during a reading ends it, keeps the data and nothing comes back`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        driver.reading = {
            it.memory.put("token", byteArrayOf(1, 2))
            it.store(BrandWatchData(days = listOf(BrandDay(today, steps = 500))))
            started.complete(Unit)
            awaitCancellation()
        }
        val job = service.connect()
        withTimeout(10_000) { started.await() }
        service.remove()
        job.join()
        assertEquals(BrandState(), service.state())
        assertTrue(driver.disconnected)
        assertEquals(false, phone.scheduled)
        assertEquals(500.0, rows(MetricType.STEPS).single().value)
        assertFalse(java.io.File(env.sl.context.noBackupFilesDir, BrandSources.DIR + "/polar").exists())
        assertFalse(service.now.value.running)
    }

    @Test
    fun `the better source wins in both orders and the copy is not read again`() = runBlocking {
        added { it.store(data(workout("first"))) }
        ActivityEditing.put(activities, garmin())
        assertEquals(listOf("garmin-77"), activities.allIds())
        driver.reading = { it.store(data(workout("first"), workout("other", at(8)))) }
        service.readNow().join()
        assertEquals(setOf("garmin-77", "polar-other"), activities.allIds().toSet())
        driver.reading = {}
        service.readNow().join()
        assertTrue(driver.reads.last().known("first"))
        // Slabší kopie (Health Connect) ustoupí hodinkám.
        ActivityEditing.put(activities, workout("hc", at(6)).copy(id = "hc-x", provider = Provider.HEALTH_CONNECT))
        driver.reading = { it.store(data(workout("morning", at(6, 1)))) }
        service.readNow().join()
        assertEquals(setOf("garmin-77", "polar-other", "polar-morning"), activities.allIds().toSet())
    }

    private fun fitFile() = BufferEncoder(Fit.ProtocolVersion.V2_0).apply {
        write(FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY })
        for (i in 0..5) write(RecordMesg().apply { timestamp = DateTime(Date(at(7, i))); heartRate = 140 })
        write(SessionMesg().apply { timestamp = DateTime(Date(at(8))); startTime = DateTime(Date(at(7))); totalTimerTime = 3_000f; totalElapsedTime = 3_600f; sport = com.garmin.fit.Sport.RUNNING })
    }.close()

    @Test
    fun `a FIT file is imported under the number of the brand and a broken one leaves the summary`() = runBlocking {
        val fit = fitFile()
        val session = (FitImporter.parse(fit) as FitResult.Ok).sessions.first()
        added { how ->
            how.store(BrandWatchData(activities = listOf(
                BrandActivity(workout("f", session.startMs, session.totalTimeS), fit = fit), BrandActivity(workout("broken"), fit = byteArrayOf(1, 2, 3)),
            )))
        }
        assertEquals(setOf("polar-f", "polar-broken"), activities.allIds().toSet())
        assertEquals(session.points.isNotEmpty(), activities.hasTrack("polar-f"))
        assertEquals(Provider.POLAR_DIRECT, ActivityEditing.activity(activities.get("polar-f")!!.json)!!.provider)
    }

    @Test
    fun `a workout the user deleted stays deleted`() = runBlocking {
        added { it.store(data(workout("x"))) }
        assertTrue(DeletedActivities.delete(activities, "polar-x", inGarmin = false, nowMs = now))
        ActivityEditing.put(activities, garmin())
        driver.reading = { it.store(data(workout("x"), workout("y", at(18, 1)))) }
        service.readNow().join()
        assertEquals(emptyList(), activities.allIds())
        driver.reading = {}
        service.readNow().join()
        assertTrue(listOf("x", "y").all(driver.reads.last().known))
    }

    @Test
    fun `a night read again replaces its older form and hides the one from Health Connect`() = runBlocking {
        val hc = MetricObservation(
            "hc1", Provider.HEALTH_CONNECT, "app", "e", MetricType.STEPS, at(0, day = today), at(0, day = today), 10.0, zone, today.toString(),
        )
        db.observations().upsert(listOf(hc.toRow()))
        fun sleep(from: Int, to: Int) = HcSleep("", at(from, day = today), at(to, day = today), null)
        added { it.store(BrandWatchData(sleep = listOf(sleep(0, 4)), days = listOf(BrandDay(today, steps = 9)))) }
        driver.reading = { it.store(BrandWatchData(sleep = listOf(sleep(1, 6)))) }
        service.readNow().join()
        assertEquals(5 * 3_600.0, rows(MetricType.SLEEP_DURATION).single().value)
        assertEquals(9.0, rows(MetricType.STEPS).single().value)
        assertTrue(db.observations().ofProvider(Provider.HEALTH_CONNECT.name, listOf("STEPS"), today.toString(), today.toString()).single().deleted)
    }

    @Test
    fun `a lost watch is told from others and nothing is searched without one`() = runBlocking {
        assertTrue(SourceBrand.POLAR.isWatch(BrandSource("A1B2C3D4", "Polar Vantage V3"), "any", "Polar Vantage V3 a1b2c3d4"))
        assertFalse(SourceBrand.POLAR.isWatch(BrandSource("A1B2C3D4", "Polar Vantage V3"), "any", "Polar Vantage V3 A1B2C3D5"))
        assertTrue(SourceBrand.SUUNTO.isWatch(BrandSource("aa:bb", "Suunto Race"), "AA:BB", null))
        assertFalse(SourceBrand.SUUNTO.isWatch(BrandSource("aa:bb", "Suunto Race"), "AA:CC", "Suunto Race"))
        assertTrue(SourceBrand.COROS.isWatch(BrandSource("coros-1", "Coros"), "any", "COROS PACE 3 7A8F48"))
        assertFalse(SourceBrand.COROS.isWatch(BrandSource("coros-1", "Coros"), "any", null))
        service.finder.run()
        assertEquals(listOf(false, true, true), service.finder.state.value.let { listOf(it.searching, it.quiet, it.problem != null) })
    }

    @Test
    fun `driver memory survives and can be dropped`() {
        val dir = java.io.File(env.sl.context.noBackupFilesDir, "m")
        val memory = SealedMemory(dir, { it.reversedArray() }, { it.reversedArray() })
        memory.put("token", byteArrayOf(1, 2, 3))
        memory.put("token", byteArrayOf(4, 5))
        assertContentEquals(byteArrayOf(4, 5), memory.get("token"))
        memory.put("token", null)
        assertNull(memory.get("token"))
    }
}
