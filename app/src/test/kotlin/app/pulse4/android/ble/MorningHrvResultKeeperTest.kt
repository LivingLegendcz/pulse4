package app.pulse4.android.ble

import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.physio.HeartRateMeasurement
import app.pulse4.physio.MorningHrvConfig
import app.pulse4.physio.MorningHrvOutcome
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.physio.MorningHrvSession
import app.pulse4.physio.MorningHrvSnapshot
import app.pulse4.physio.SensorContact
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Ranní HRV (H2-V02): přijatý výsledek se uloží sám hned po vyhodnocení, jde smazat a znovu uložit; nový běh nebo
 * zrušení stav vynuluje. Snímky dává skutečný stavový automat [MorningHrvSession].
 */
class MorningHrvResultKeeperTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val cfg = MorningHrvConfig(settleMs = 30_000, measureMs = 120_000, minPairs = 60, minMeasureMs = 60_000)
    private val t0 = 1_773_900_000_000L

    /** Pás, který každou sekundu pošle tep a RR intervaly odpovídající uplynulému času. */
    private class Strap(val session: MorningHrvSession, var nowMs: Long) {
        private val rr = listOf(1000.0, 1040.0, 980.0, 1020.0)
        private var beat = 0
        private var carry = 0.0

        fun runFor(ms: Long) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs += 1000
                carry += 1000.0
                val out = ArrayList<Double>()
                while (carry >= rr[beat % rr.size]) {
                    carry -= rr[beat % rr.size]
                    out += rr[beat % rr.size]
                    beat++
                }
                session.onMeasurement(HeartRateMeasurement(60, SensorContact.DETECTED, null, out), nowMs)
            }
        }
    }

    /** Snímky jednoho celého měření: čekání, ustálení, měření a přijatý výsledek. */
    private fun measuredSnapshots(): List<MorningHrvSnapshot> {
        val s = MorningHrvSession(cfg)
        s.start(t0)
        val out = mutableListOf(s.snapshot(t0))
        val strap = Strap(s, t0 + 5_000)
        strap.runFor(1_000)
        out += s.snapshot(strap.nowMs)
        strap.runFor(30_000)
        out += s.snapshot(strap.nowMs)
        strap.runFor(121_000)
        out += s.snapshot(strap.nowMs)
        return out
    }

    private fun record(a: MorningHrvOutcome.Accepted): MetricObservation =
        MorningHrvRecord.observation(a, "Polar H10", zone.id, Instant.ofEpochMilli(a.startUtcMs).atZone(zone).toLocalDate().toString())

    @Test
    fun anAcceptedResultIsSavedOnceAutomaticallyAndCanBeDeletedAndSavedAgain() = runBlocking {
        val saved = mutableListOf<MetricObservation>()
        val deleted = mutableListOf<String>()
        val keeper = MorningHrvResultKeeper(::record, save = { saved += it }, delete = { deleted += it })
        val snaps = measuredSnapshots()
        val finished = snaps.last()
        assertEquals(MorningHrvPhase.FINISHED, finished.phase)
        val accepted = assertIs<MorningHrvOutcome.Accepted>(finished.outcome)

        snaps.dropLast(1).forEach { keeper.onSnapshot(it) }
        assertEquals(MorningHrvResultKeeper.State(), keeper.state.value, "nothing is saved while measuring")
        keeper.onSnapshot(finished)
        assertEquals(listOf(record(accepted)), saved, "saved without tapping Uložit")
        assertEquals(MorningHrvResultKeeper.State(MorningHrvResultKeeper.Status.SAVED, record(accepted).id), keeper.state.value)

        keeper.onSnapshot(finished.copy())
        assertEquals(1, saved.size, "the same result is not saved twice")

        keeper.deleteSaved()
        assertEquals(listOf(record(accepted).id), deleted)
        assertEquals(MorningHrvResultKeeper.Status.DELETED, keeper.state.value.status)
        keeper.onSnapshot(finished.copy())
        assertEquals(1, saved.size, "a deleted result does not come back by itself")

        keeper.saveAgain()
        assertEquals(2, saved.size)
        assertEquals(MorningHrvResultKeeper.Status.SAVED, keeper.state.value.status)

        keeper.onSnapshot(null) // „Hotovo“ / reset controlleru
        assertEquals(MorningHrvResultKeeper.State(), keeper.state.value)
    }

    @Test
    fun aCancelledOrNewMeasurementIsNeverSavedAndAFailedWriteCanBeRetried() = runBlocking {
        var fail = true
        val saved = mutableListOf<MetricObservation>()
        val keeper = MorningHrvResultKeeper(::record, save = { if (fail) error("disk full") else saved += it }, delete = {})

        val s = MorningHrvSession(cfg)
        s.start(t0)
        Strap(s, t0 + 5_000).runFor(10_000)
        s.cancel(t0 + 20_000)
        val cancelled = s.snapshot(t0 + 20_000)
        assertIs<MorningHrvOutcome.Rejected>(cancelled.outcome)
        keeper.onSnapshot(cancelled)
        assertEquals(MorningHrvResultKeeper.State(), keeper.state.value)

        keeper.onSnapshot(measuredSnapshots().last())
        assertEquals(MorningHrvResultKeeper.Status.FAILED, keeper.state.value.status)
        assertTrue(saved.isEmpty())
        fail = false
        keeper.saveAgain()
        assertEquals(MorningHrvResultKeeper.Status.SAVED, keeper.state.value.status)
        assertEquals(1, saved.size)

        // A new run resets the state before its own result arrives.
        keeper.onSnapshot(measuredSnapshots().first())
        assertEquals(MorningHrvResultKeeper.State(), keeper.state.value)
    }

    /**
     * Review: the result is saved from the scope of the screen's ViewModel. Leaving the screen at the moment the
     * measurement finishes cancelled that scope while the write was still waiting, and the measurement was gone.
     */
    @Test
    fun leavingTheScreenWhileTheResultIsBeingSavedDoesNotLoseIt() = runBlocking {
        val writeMayFinish = CompletableDeferred<Unit>()
        val writeStarted = CompletableDeferred<Unit>()
        val saved = mutableListOf<MetricObservation>()
        val keeper = MorningHrvResultKeeper(
            ::record,
            save = {
                writeStarted.complete(Unit)
                writeMayFinish.await() // the database is busy
                saved += it
            },
            delete = {},
        )
        val finished = measuredSnapshots().last()
        val screen = CoroutineScope(Dispatchers.Default + Job())
        val collecting = screen.launch { keeper.onSnapshot(finished) }
        writeStarted.await()
        screen.cancel() // back, a tab tap, the ViewModel is cleared
        writeMayFinish.complete(Unit)
        collecting.join()

        assertEquals(1, saved.size, "the measurement was thrown away with the screen")
        assertEquals(MorningHrvResultKeeper.Status.SAVED, keeper.state.value.status)
    }

    @Test
    fun theSavedMeasurementShowsInHistoryAndDisappearsWhenDeleted() = withJdbcRoomDb { db ->
        runBlocking {
            // The same writes the ViewModel does (upsert, markDeleted), against Room.
            val keeper = MorningHrvResultKeeper(
                ::record,
                save = { db.observations().upsert(listOf(it.toRow())) },
                delete = { db.observations().markDeleted(listOf(it)) },
            )
            val finished = measuredSnapshots().last()
            keeper.onSnapshot(finished)
            val day = Instant.ofEpochMilli(t0).atZone(zone).toLocalDate().toString()
            fun history() = db.observations().forTypeInRange(MetricType.HRV_MORNING.name, day, day).map { it.toDomain() }
            assertEquals(1, history().size)
            assertEquals("Polar H10", MorningHrvRecord.parseOrigin(history().single().origin)?.device)
            keeper.deleteSaved()
            assertTrue(history().isEmpty())
            keeper.saveAgain()
            assertEquals(1, history().size)
        }
    }

    @Test
    fun theScreenAsksBeforeLeavingARunningMeasurementAndKeepsTheResultStateInTheViewModel() {
        val screen = listOf("MorningHrvScreen.kt", "MeasurementParts.kt").joinToString("\n") { name ->
            val rel = "src/main/kotlin/app/pulse4/android/ui/$name"
            listOf(File(rel), File("app/$rel")).first { it.isFile }.readText()
        }
        assertTrue("BackHandler(enabled = running) { confirmLeave = true }" in screen)
        // The question says "nothing will be saved". Once the measurement has finished under it (the result is then
        // saved on its own), or the screen comes back without a measurement, it closes itself.
        assertTrue("LaunchedEffect(running) { if (!running) confirmLeave = false }" in screen)
        assertTrue("if (confirmLeave && running) {" in screen)
        assertTrue("val leave = rememberLeaveAction(running, onCancelMeasurement = controller::cancel, onBack = onBack)" in screen)
        assertTrue("onBack = leave" in screen)
        assertTrue("val resultState by vm.result.state.collectAsStateWithLifecycle()" in screen)
        assertTrue("vm.start(d, MorningHrvConfig(measureMs = durationMs))" in screen)
        assertFalse("var savedId by remember" in screen)
        assertFalse("LocalDate.now(zone)" in screen, "one today for the whole app (rememberToday)")
    }
}
