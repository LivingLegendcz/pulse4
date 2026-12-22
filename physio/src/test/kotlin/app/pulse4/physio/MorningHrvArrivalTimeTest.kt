package app.pulse4.physio

import app.pulse4.domain.Quality
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Chybějící údery se hledají podle času příchodu zprávy z Bluetooth, ne podle času zpracování (F-02). Aplikace
 * zpracovává zprávy z vyrovnávací paměti: po zdržení (zaseknuté vlákno) přijde dávka najednou a plná paměť nejstarší
 * zprávy zahodí. Podle času zpracování by dávka vypadala jako výpadek a zahozené údery by se v ní ztratily.
 */
class MorningHrvArrivalTimeTest {
    private val config = MorningHrvConfig(measureMs = 180_000)

    /** Ranní dýchání: RR 1000 ± 60 ms, 4,5 úderu na dech, v průměru přesně sekunda na zprávu. */
    private fun beat(k: Int) = 1000.0 + 60.0 * sin(2.0 * PI * k / 4.5)

    private fun message(rr: Double, arrivalMs: Long) =
        HeartRateMeasurement(60, SensorContact.DETECTED, null, listOf(rr), receivedAtMs = arrivalMs)

    /** Ustálení zprávami po sekundě; vrací čas příchodu první zprávy měření. */
    private fun settle(s: MorningHrvSession): Long {
        s.start(0)
        var now = 1_000L
        while (s.currentPhase != MorningHrvPhase.MEASURING) {
            s.onMeasurement(message(1000.0, now), now)
            now += 1_000
        }
        return now
    }

    /**
     * Pás posílá zprávu s jedním úderem každou sekundu. Zprávy s indexem v [stalled] aplikace zpracuje až se
     * zprávou, která za nimi přijde; zprávy v [dropped] se do aplikace nedostanou vůbec.
     */
    private fun record(stalled: IntRange, dropped: IntRange = IntRange.EMPTY): MorningHrvOutcome.Accepted {
        val s = MorningHrvSession(config)
        var arrival = settle(s)
        val backlog = ArrayList<HeartRateMeasurement>()
        var k = 0
        while (s.currentPhase == MorningHrvPhase.MEASURING) {
            val m = message(beat(k), arrival)
            when (k) {
                in dropped -> Unit
                in stalled -> backlog += m
                else -> {
                    backlog.forEach { s.onMeasurement(it, arrival) }
                    backlog.clear()
                    s.onMeasurement(m, arrival)
                }
            }
            k++
            arrival += 1_000
        }
        return assertIs<MorningHrvOutcome.Accepted>(s.result)
    }

    @Test
    fun aBatchProcessedLateAfterAStallIsNotAGapInTheBeats() {
        val out = record(stalled = 60..64)
        assertEquals(0, out.metrics.missingBeats)
        assertEquals(out.metrics.totalBeats - 1, out.metrics.pairCount, "every neighbour pair is used")
        assertEquals(Quality.OK, out.quality)
    }

    @Test
    fun messagesDroppedFromAFullBufferAreFoundByTheirArrivalTime() {
        val out = record(stalled = 63..64, dropped = 60..62)
        assertEquals(3, out.metrics.missingBeats)
        assertEquals(out.metrics.totalBeats - 2, out.metrics.pairCount, "no difference across the lost beats")
    }

    @Test
    fun withoutAnArrivalTimeTheProcessingTimeStillCounts() {
        val s = MorningHrvSession(config)
        s.start(0)
        var now = 1_000L
        var k = 0
        while (s.currentPhase != MorningHrvPhase.FINISHED) {
            if (k !in 100..102) s.onMeasurement(HeartRateMeasurement(60, SensorContact.DETECTED, null, listOf(beat(k))), now) else s.tick(now)
            k++
            now += 1_000
        }
        assertEquals(3, assertIs<MorningHrvOutcome.Accepted>(s.result).metrics.missingBeats)
    }
}
