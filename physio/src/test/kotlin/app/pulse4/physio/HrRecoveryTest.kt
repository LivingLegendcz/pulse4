package app.pulse4.physio

import app.pulse4.domain.Quality
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HrRecoveryTest {
    /** Klid 80, zátěž do [stopS] s vrcholem kolem 160, potom pokles; za minutu 160 → 110, za dvě minuty → 91. */
    private fun bpm(s: Double, stopS: Double, peak: Int = 160): Int = when {
        s < 10 -> 80.0
        s < stopS -> peak - (peak - 80) * exp(-(s - 10) / 12)
        else -> 80 + (peak - 80) * exp(-(s - stopS) / 61.0)
    }.roundToInt()

    private class Run(val session: HrRecoverySession = HrRecoverySession()) {
        init {
            session.start(0)
            session.signal.onConnected(0)
        }

        fun feed(fromS: Int, toS: Int, hr: (Double) -> Int) = apply {
            for (ms in fromS * 1000L until toS * 1000L step 500) {
                session.tick(ms)
                // Jednotlivé údery kolem skutečného tepu kolísají.
                if (ms % 1000 == 0L) session.onMeasurement(HeartRateMeasurement(hr(ms / 1000.0) + (if (ms % 2000 == 0L) 2 else -2), SensorContact.NOT_SUPPORTED, null, emptyList()), ms)
            }
        }

        val accepted get() = assertIs<HrRecoveryOutcome.Accepted>(session.snapshot(0).outcome).recovery
        val rejected get() = assertIs<HrRecoveryOutcome.Rejected>(session.snapshot(0).outcome).reason
    }

    @Test
    fun `end of effort is found by itself and the drop counts from it, not from the moment it was noticed`() {
        val r = Run().feed(0, 260) { bpm(it, stopS = 90.0) }.accepted
        assertEquals(90_000.0, r.atMs.toDouble(), 5_000.0)
        assertEquals(160.0, r.startBpm.toDouble(), 3.0)
        assertEquals(50.0, r.drop.toDouble(), 4.0)
        assertEquals(69.0, assertNotNull(r.drop120).toDouble(), 4.0)
        assertEquals(29, r.curve.size)
        assertEquals(Quality.OK, r.quality)
    }

    @Test
    fun `button sets the end exactly`() {
        val run = Run().feed(0, 90) { bpm(it, stopS = 90.0) }
        assertTrue(run.session.snapshot(90_000).canMarkStop)
        run.session.markStop(90_000)
        assertEquals(HrRecoveryPhase.RECOVERING, run.session.snapshot(90_000).phase)
        run.feed(90, 220) { bpm(it, stopS = 90.0) }
        assertEquals(90_000, run.accepted.atMs)
    }

    @Test
    fun `going on after a short pause waits for the real end`() {
        val run = Run().feed(0, 115) { bpm(it, stopS = 90.0) }
        assertEquals(HrRecoveryPhase.RECOVERING, run.session.snapshot(115_000).phase)
        run.feed(115, 150) { minOf(165.0, 133 + (it - 115) * 2).roundToInt() }
        assertEquals(HrRecoveryPhase.EFFORT, run.session.snapshot(150_000).phase)
        assertTrue(run.session.snapshot(150_000).resumed)
        run.feed(150, 300) { bpm(it, stopS = 150.0, peak = 165) }
        assertEquals(150_000.0, run.accepted.atMs.toDouble(), 5_000.0)
    }

    @Test
    fun `one minute is enough, less is not`() {
        fun lost(afterS: Int) = Run().feed(0, 90 + afterS) { bpm(it, stopS = 90.0) }.also { it.session.onDisconnected((90L + afterS) * 1000) }
        assertEquals(HrRecoveryRejectReason.DISCONNECTED, lost(50).rejected)
        assertNull(lost(75).accepted.drop120)
        // Kdo se po minutě zase rozejde, má platný pokles za minutu.
        val moved = Run().feed(0, 160) { bpm(it, stopS = 90.0) }.feed(160, 180) { 105 + ((it - 160) * 2).roundToInt() }.accepted
        assertNull(moved.drop120)
        assertEquals(50.0, moved.drop.toDouble(), 4.0)
    }

    @Test
    fun `measurement without a usable effort ends with a reason`() {
        // Připojeno až po zátěži: tep už jen klesá a konec zátěže vidět není.
        val late = Run().feed(0, 60) { bpm(it + 95, stopS = 90.0) }
        assertEquals(HrRecoveryPhase.EFFORT, late.session.snapshot(60_000).phase)
        val easy = Run().feed(0, 30) { 85 }
        easy.session.markStop(30_000)
        assertEquals(HrRecoveryRejectReason.TOO_EASY, easy.feed(30, 160) { 80 }.rejected)
        assertEquals(HrRecoveryRejectReason.NO_SIGNAL, Run().apply { session.tick(91_000) }.rejected)
        assertEquals(HrRecoveryRejectReason.NO_EFFORT, Run().feed(0, 25 * 60 + 1) { 80 }.rejected)
        val flat = Run().feed(0, 30) { 130 }
        flat.session.markStop(30_000)
        assertEquals(HrRecoveryRejectReason.NO_DROP, flat.feed(30, 160) { 137 }.rejected)
    }

    @Test
    fun `stored measurement reads back the same`() {
        val r = HrRecovery(5_000, RecoverySource.TEST, 158, 34, 52, curve = listOf(150, null, 140), quality = Quality.ESTIMATED)
        val row = HrRecoveryRecord.observation(r, "HRM;Pro=1", "Europe/Prague", "2027-01-01")
        assertEquals(r, HrRecoveryRecord.parse(row))
        assertEquals(34.0, row.value)
        assertNull(HrRecoveryRecord.parse(row.copy(deleted = true)))
        assertNull(HrRecoveryRecord.parse(row.copy(origin = null)))
    }

    // --- uložené aktivity

    private fun track(vararg parts: Triple<Int, Double, Int>): List<TrackPoint> = buildList {
        var t = 0
        for ((seconds, speed, hr) in parts) repeat(seconds) { i ->
            // Ve stání tep klesá o půl tepu za sekundu.
            add(TrackPoint(t++ * 1000L, heartRate = if (speed > 0) hr else hr - i / 2, speedMps = speed))
        }
    }

    @Test
    fun `activity gives the drop after the hardest stop`() {
        val t = track(Triple(300, 3.0, 140), Triple(90, 0.0, 140), Triple(300, 3.5, 170), Triple(80, 0.0, 170), Triple(60, 3.0, 130))
        val r = assertNotNull(ActivityRecovery.ofTrack("a", Sport.RUNNING, t))
        assertEquals(170, r.startBpm)
        assertEquals(29, r.drop)
        assertEquals("a", r.activityId)
        assertEquals(RecoverySource.STOP, r.source)
    }

    @Test
    fun `activity without a real stop, or with a pause in the recording, gives nothing`() {
        fun of(t: List<TrackPoint>, sport: Sport = Sport.RUNNING) = ActivityRecovery.ofTrack("a", sport, t)
        assertNull(of(track(Triple(600, 3.0, 160))))
        assertNull(of(track(Triple(600, 3.0, 160), Triple(40, 0.0, 160))), "krátké zastavení")
        val stop = track(Triple(600, 3.0, 160), Triple(90, 0.0, 160))
        assertNotNull(of(stop))
        assertNull(of(stop, Sport.STRENGTH))
        assertNull(of(stop.filter { it.tMs !in 610_000..640_000 }), "pozastavený záznam")
        assertNull(of(stop.map { it.copy(speedMps = null) }), "bez rychlosti se nepozná stání")
        assertNotNull(of(stop.runningFold(TrackPoint(-1000, distanceM = 0.0)) { d, p -> p.copy(speedMps = null, distanceM = d.distanceM!! + p.speedMps!!) }), "rychlost ze vzdálenosti")
    }

    @Test
    fun `value measured by the watch is a heart rate two minutes after the end`() {
        val end = List(30) { it * 1000L to 160 }
        val r = assertNotNull(ActivityRecovery.ofWatch("a", end, 29_000 + 120_000, 112))
        assertEquals(listOf(160, 48), listOf(r.startBpm, r.drop))
        assertNull(ActivityRecovery.ofWatch("a", end, 29_000 + 120_000, 48), "číslo je nejspíš rovnou pokles")
        assertNull(ActivityRecovery.ofWatch("a", end, 29_000 + 20_000, 150))
        assertNull(ActivityRecovery.ofWatch("a", end, 29_000 + 900_000, 110))
    }

    // --- hodnocení

    private val day = 86_400_000L
    private fun past(daysAgo: Int, drop: Int, start: Int = 155, source: RecoverySource = RecoverySource.TEST) = HrRecovery((500L - daysAgo) * day, source, start, drop)

    @Test
    fun `result is compared only with similar own measurements`() {
        val others = listOf(past(20, 10, start = 120), past(21, 70, source = RecoverySource.STOP), past(450, 5))
        val three = others + listOf(past(30, 30), past(25, 32), past(22, 34))
        assertEquals(HrRecoveryTrend.Evaluation(HrRecoveryTrend.Status.COLLECTING, 3), HrRecoveryTrend.evaluate(past(0, 32), three))
        val all = three + past(10, 32)
        fun status(drop: Int) = HrRecoveryTrend.evaluate(past(0, drop), all + past(0, drop))
        assertEquals(HrRecoveryTrend.Evaluation(HrRecoveryTrend.Status.USUAL, 4, 26..38), status(38))
        assertEquals(HrRecoveryTrend.Status.FASTER, status(39).status)
        assertEquals(HrRecoveryTrend.Status.SLOWER, status(25).status)
        // Obvyklá křivka klesá z tepu tohoto měření; kde srovnání chybí, chybí i ona.
        val withCurve = all.map { it.copy(curve = listOf(it.startBpm, it.startBpm - it.drop, null)) }
        assertEquals(listOf(160, 128, null), HrRecoveryTrend.usualCurve(past(0, 30, start = 160).copy(curve = listOf(160, 130, 120)), withCurve))
    }

    @Test
    fun `trend needs several measurements in both periods`() {
        val before = listOf(past(100, 28), past(90, 30), past(80, 26), past(70, 28))
        val recent = listOf(past(20, 34), past(10, 36), past(1, 33))
        fun trend(all: List<HrRecovery>) = HrRecoveryTrend.trend(all, RecoverySource.TEST, 500 * day)
        assertEquals(HrRecoveryTrend.Trend(HrRecoveryTrend.Direction.RISING, 34, 28), trend(before + recent))
        assertNull(trend(before.drop(1) + recent))
        assertNull(trend(before + recent.drop(1)))
        // Jiná náročnost není změna kondice.
        assertNull(trend(before.map { it.copy(startBpm = 120) } + recent))
        assertEquals(HrRecoveryTrend.Direction.STEADY, trend(before + recent.map { it.copy(drop = 30) })?.direction)
    }

    @Test
    fun `low drop matters only when repeated after hard effort`() {
        val low = listOf(past(3, 10, 170), past(2, 12, 168), past(1, 9, 172))
        assertTrue(HrRecoveryTrend.repeatedlyLow(low, hrMax = 185))
        assertFalse(HrRecoveryTrend.repeatedlyLow(low, hrMax = null))
        assertFalse(HrRecoveryTrend.repeatedlyLow(low.drop(1), 185))
        assertFalse(HrRecoveryTrend.repeatedlyLow(low + past(0, 25, 170), 185))
        assertFalse(HrRecoveryTrend.repeatedlyLow(low.map { it.copy(startBpm = 130) }, 185))
    }
}
