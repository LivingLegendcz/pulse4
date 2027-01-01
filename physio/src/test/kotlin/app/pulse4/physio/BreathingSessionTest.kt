package app.pulse4.physio

import app.pulse4.domain.MetricType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dechové cvičení nad simulovaným srdcem, které s dechem zrychluje a zpomaluje nejvíc kolem jednoho tempa. */
class BreathingSessionTest {
    /**
     * [resonance] = tempo s největší vlnou; [breathes] = čím člověk opravdu dýchá (jinak podle vedení);
     * [drop] = údery, které hodinky vynechají, [exactLoss] = jestli to zdroj řekne.
     */
    private class Heart(
        val session: BreathingSession,
        val resonance: Double = 5.5,
        val peak: Double = 14.0,
        val noise: Double = 1.0,
        val breathes: Double? = null,
        val exactLoss: Boolean = true,
        val drop: (Int) -> Boolean = { false },
    ) {
        private val random = Random(7)
        private var phase = 0.0
        private var lost = 0
        private var beat = 0
        var nowMs = 0.0

        fun runFor(ms: Long) {
            val end = nowMs + ms
            while (nowMs < end && !session.finished) {
                val snap = session.snapshot(nowMs.toLong())
                val guided = if (snap.phase == BreathingPhase.BREATHING) snap.stages[BreathPace.at(snap.stages, snap.phaseElapsedMs).stage].rate else 15.0
                val rate = breathes ?: guided
                val swing = if (rate > 10) 2.0 else peak * exp(-((rate - resonance) / 0.9).let { it * it })
                val bpm = 62 + swing / 2 * sin(phase) + random.nextDouble(-noise, noise)
                val rr = 60_000 / bpm
                phase += 2 * PI * rate * rr / 60_000
                nowMs += rr
                if (drop(beat++)) {
                    lost++
                } else {
                    val m = HeartRateMeasurement(bpm.roundToInt(), SensorContact.NOT_SUPPORTED, null, listOf(rr), nowMs.toLong() + 400, if (exactLoss) lost else null)
                    lost = 0
                    session.onMeasurement(m, nowMs.toLong() + 400)
                }
                session.tick(nowMs.toLong() + 400)
            }
        }
    }

    private fun session(config: BreathingConfig) = BreathingSession(config).also { it.start(0); it.signal.onConnected(0) }
    private fun BreathingSession.done() = assertIs<BreathingOutcome.Done>(snapshot(0).outcome, "${snapshot(0).outcome}").result
    private fun BreathingSession.failure() = assertIs<BreathingOutcome.Failed>(snapshot(0).outcome, "${snapshot(0).outcome}").reason

    @Test fun `guide breathes in for two fifths of the breath and never ends in the middle of one`() {
        val stages = listOf(BreathStage(6.0, 120_000), BreathStage(5.0, 120_000))
        assertEquals(BreathMoment(0, true, 0.0, 4_000), BreathPace.at(stages, 0))
        assertEquals(BreathMoment(0, false, 1.0, 6_000), BreathPace.at(stages, 4_000))
        assertEquals(0.5, BreathPace.at(stages, 7_000).level, 1e-9)
        assertEquals(BreathMoment(1, true, 0.0, 4_800), BreathPace.at(stages, 120_000))
        assertEquals(300_000, BreathPace.wholeBreaths(300_000, 6.0))
        assertEquals(305_454, BreathPace.wholeBreaths(300_000, 5.5))
    }

    @Test fun `finds the pace with the biggest response`() {
        for (resonance in listOf(6.0, 5.5, 5.0)) {
            val s = session(BreathingConfig.find())
            Heart(s, resonance).runFor(800_000)
            val r = s.done()
            assertEquals(resonance, r.rate, "resonance $resonance: ${r.stages}")
            assertEquals(14.0, r.swingBpm, 1.5)
            assertTrue(r.follow > 0.8, "follow ${r.follow}")
            assertEquals(5, r.stages.size)
            assertTrue(r.close.isEmpty(), "${r.close}")
        }
    }

    @Test fun `beats left out by the watch do not change the found pace`() {
        for (exact in listOf(true, false)) {
            val s = session(BreathingConfig.find())
            // Čtyři údery za sebou každých 45 úderů a k tomu jednotlivé: horší, než co hodinky vynechaly ve skutečnosti.
            Heart(s, 5.5, exactLoss = exact, drop = { it % 45 in 20..23 || it % 31 == 7 }).runFor(800_000)
            val r = s.done()
            assertEquals(5.5, r.rate, "exact $exact: ${r.stages}")
            assertEquals(14.0, r.swingBpm, 3.0, "exact $exact")
            assertTrue(r.during.artifactRatio > 0.05)
        }
    }

    @Test fun `tries one more pace when the best one was at the edge`() {
        val slow = session(BreathingConfig.find()).also { Heart(it, 4.0).runFor(900_000) }.done()
        assertEquals(listOf(6.5, 6.0, 5.5, 5.0, 4.5, 4.0), slow.stages.map { it.rate })
        assertEquals(4.0, slow.rate)
        val fast = session(BreathingConfig.find()).also { Heart(it, 7.0).runFor(900_000) }.done()
        assertEquals(7.0, fast.rate)
    }

    @Test fun `almost equal paces are reported together`() {
        val r = session(BreathingConfig.find()).also { Heart(it, 5.75).runFor(900_000) }.done()
        assertEquals(setOf(5.5, 6.0), (r.close + r.rate).toSet())
    }

    @Test fun `breathing at another pace than the guide gives no recommendation`() {
        val s = session(BreathingConfig.find())
        Heart(s, resonance = 9.0, breathes = 9.0).runFor(900_000)
        assertEquals(BreathingFailure.NOT_FOLLOWED, s.failure())
    }

    @Test fun `heart that does not react gives no recommendation`() {
        val s = session(BreathingConfig.find())
        Heart(s, peak = 0.0, noise = 3.0).runFor(900_000)
        assertEquals(BreathingFailure.NOT_FOLLOWED, s.failure())
    }

    @Test fun `exercise compares calm before with breathing and shows live response`() {
        val s = session(BreathingConfig.train(5.5, 300_000))
        val heart = Heart(s, 5.5)
        heart.runFor(40_000)
        assertEquals(BreathingPhase.REST, s.snapshot(heart.nowMs.toLong()).phase)
        assertNull(s.snapshot(heart.nowMs.toLong()).live)
        heart.runFor(100_000)
        val mid = s.snapshot(heart.nowMs.toLong())
        assertEquals(BreathingPhase.BREATHING, mid.phase)
        val live = assertNotNull(mid.live)
        assertEquals(14.0, live.swingBpm, 2.0)
        assertTrue(live.follow > 0.8)
        assertTrue(mid.curve.size in 30..50, "${mid.curve.size}")
        heart.runFor(400_000)
        val r = s.done()
        assertFalse(r.findsRate)
        assertEquals(305_454, r.endMs - r.startMs)
        assertTrue(r.during.rmssdMs > assertNotNull(r.before).rmssdMs * 1.5, "${r.before} ${r.during}")
        assertEquals(14.0, r.swingBpm, 1.5)
    }

    @Test fun `lost beats do not stop the exercise but stop the search`() {
        val train = session(BreathingConfig.train(6.0, 300_000))
        Heart(train).runFor(200_000)
        train.onDisconnected(200_500)
        train.tick(300_000)
        val later = train.snapshot(300_000)
        assertEquals(BreathingPhase.BREATHING, later.phase)
        assertTrue(later.silent)
        assertNull(later.live)
        train.tick(400_000)
        assertEquals(6.0, train.done().rate)

        val find = session(BreathingConfig.find())
        Heart(find).runFor(200_000)
        find.onDisconnected(200_500)
        assertEquals(BreathingFailure.DISCONNECTED, find.failure())
        // Tři hotová tempa už k doporučení stačí.
        val three = session(BreathingConfig.find())
        Heart(three).runFor(440_000)
        three.onDisconnected(440_500)
        assertEquals(3, three.done().stages.size)
    }

    @Test fun `no beats, no intervals and early stop end with a reason`() {
        val silent = session(BreathingConfig.train(6.0, 180_000)).also { it.tick(90_000) }
        assertEquals(BreathingFailure.NO_SIGNAL, silent.failure())
        val noRr = session(BreathingConfig.train(6.0, 180_000))
        for (t in 0L..25_000L step 1000) { noRr.onMeasurement(HeartRateMeasurement(70, SensorContact.DETECTED, null, emptyList()), t); noRr.tick(t) }
        assertEquals(BreathingFailure.NO_RR_INTERVALS, noRr.failure())
        val early = session(BreathingConfig.train(6.0, 180_000))
        Heart(early).runFor(80_000)
        early.finishEarly(80_500)
        assertEquals(BreathingFailure.TOO_FEW_BEATS, early.failure())
    }

    @Test fun `rest can be skipped and the result then has nothing to compare with`() {
        val s = session(BreathingConfig.train(6.0, 180_000))
        val heart = Heart(s)
        heart.runFor(10_000)
        s.skipRest(heart.nowMs.toLong())
        assertEquals(BreathingPhase.BREATHING, s.snapshot(heart.nowMs.toLong()).phase)
        heart.runFor(200_000)
        assertNull(s.done().before)
    }

    @Test fun `saved row keeps the numbers and stays apart from morning HRV`() {
        val r = session(BreathingConfig.find()).also { Heart(it, 5.5).runFor(800_000) }.done()
        val row = BreathingRecord.observation(r, 1_000_000, "fenix; 7=x", "Europe/Prague") { "2027-01-02" }
        assertEquals(MetricType.BREATHING_HRV, row.type)
        assertEquals(r.startMs + 1_000_000, row.startUtcMs)
        assertNull(MorningHrvRecord.parseOrigin(row.origin))
        val d = assertNotNull(BreathingRecord.parse(row))
        assertTrue(d.findsRate)
        assertEquals(5.5, d.rate)
        assertEquals(600, d.durationS)
        assertTrue(abs(d.swingBpm - r.swingBpm) < 0.06 && abs(d.follow!! - r.follow) < 0.01)
        assertNull(BreathingRecord.parse(row.copy(origin = "breathing;mode=train")))
        assertNull(BreathingRecord.parse(row.copy(origin = null)))
    }
}
