package app.pulse4.physio

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RrContinuityTrackerTest {
    /**
     * Pás, který každou sekundu pošle údery dokončené od minulé zprávy. [lostBeats] jsou pořadová čísla úderů,
     * které se do zprávy nedostanou; [mergedBeats] pás sám nezachytí a pošle jeden dvojnásobný interval.
     * Vrací hlášené počty chybějících úderů (jen nenulové).
     */
    private fun run(
        tracker: RrContinuityTracker,
        beats: Int,
        rrOf: (Int) -> Double,
        phoneClockFactor: Double = 1.0,
        lostBeats: Set<Int> = emptySet(),
        mergedBeats: Set<Int> = emptySet(),
        firstNotificationMs: Double = 1000.0,
    ): List<Int> {
        val reported = ArrayList<Int>()
        var beatTime = 0.0
        var notification = firstNotificationMs
        var k = 0
        var carried = 0.0
        while (k < beats) {
            val delivered = ArrayList<Double>()
            while (k < beats && beatTime + rrOf(k) <= notification) {
                val rr = rrOf(k)
                beatTime += rr
                when (k) {
                    in lostBeats -> Unit
                    in mergedBeats -> carried += rr
                    else -> { delivered += rr + carried; carried = 0.0 }
                }
                k++
            }
            val missing = tracker.onIntervals((notification * phoneClockFactor).toLong(), delivered)
            if (missing > 0) reported += missing
            notification += 1000.0
        }
        return reported
    }

    private fun breathing(k: Int): Double = 1100.0 + 90.0 * sin(2.0 * PI * k / 6.0)

    @Test fun `steady stream reports no gap`() {
        assertEquals(emptyList(), run(RrContinuityTracker(), 300, ::breathing))
        assertEquals(emptyList(), run(RrContinuityTracker(), 300, { 640.0 + (it % 3) * 15.0 }))
        assertEquals(emptyList(), run(RrContinuityTracker(), 300, { 1010.0 }), "tep těsně pod frekvencí zpráv")
    }

    @Test fun `lost beats are reported with their count`() {
        assertEquals(listOf(3), run(RrContinuityTracker(), 300, { 1000.0 + (it % 2) * 30.0 }, lostBeats = setOf(100, 101, 102)))
        assertEquals(listOf(2, 5), run(RrContinuityTracker(), 300, ::breathing, lostBeats = setOf(50, 51) + (200..204)))
    }

    @Test fun `beat missed by the strap itself arrives as a doubled interval and is no gap`() {
        // Čas je v dvojnásobném intervalu započítaný; poznat ho je práce filtru artefaktů.
        assertEquals(emptyList(), run(RrContinuityTracker(), 300, ::breathing, mergedBeats = setOf(80, 150)))
    }

    @Test fun `clock drift between strap and phone is not a gap`() {
        // Hodiny telefonu o 0,5 % rychlejší i pomalejší než hodiny pásu: za 5 minut 1,5 s rozdílu.
        assertEquals(emptyList(), run(RrContinuityTracker(), 280, ::breathing, phoneClockFactor = 1.005))
        assertEquals(emptyList(), run(RrContinuityTracker(), 280, ::breathing, phoneClockFactor = 0.995))
    }

    @Test fun `single lost beat is found in most phases and the estimate is off by one beat at most`() {
        var found = 0
        var exact = 0
        for (phase in 0 until 20) {
            val reported = run(RrContinuityTracker(), 200, ::breathing, lostBeats = setOf(120), firstNotificationMs = 1000.0 + phase * 50.0)
            assertTrue(reported.size <= 1 && reported.all { it in 1..2 }, "fáze $phase: $reported")
            found += reported.size
            exact += reported.count { it == 1 }
        }
        assertTrue(found >= 12, "nalezeno $found z 20")
        assertTrue(exact >= found - 2, "přesně $exact z $found")
    }

    @Test fun `intervals without time do not look like a gap later`() {
        // Zdvojené hodnoty bez odpovídajícího času (součet RR předběhne hodiny) nesmí později vyrobit mezeru.
        val tracker = RrContinuityTracker()
        var now = 0L
        repeat(120) {
            now += 1000
            val rr = if (it % 10 == 5) listOf(2000.0) else listOf(1000.0)
            assertEquals(0, tracker.onIntervals(now, rr))
        }
        assertEquals(0, tracker.onIntervals(now + 1000, emptyList()))
    }
}
