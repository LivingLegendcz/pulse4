package app.pulse4.physio

import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HrvTest {
    @Test fun `rmssd of a known series`() {
        val rr = listOf(800.0, 810.0, 790.0, 820.0, 800.0)
        // Rozdíly: 10, -20, 30, -20 → RMSSD = sqrt((100+400+900+400)/4) = sqrt(450).
        val m = HrvCalculator.compute(rr)!!
        assertEquals(sqrt(450.0), m.rmssdMs, 1e-9)
        assertEquals(ln(sqrt(450.0)), m.lnRmssd, 1e-9)
        assertEquals(804.0, m.meanRrMs, 1e-9)
        assertEquals(60_000.0 / 804.0, m.meanHrBpm, 1e-9)
        assertEquals(4, m.pairCount)
        assertEquals(0.0, m.pnn50, 1e-12)
        assertEquals(0.0, m.artifactRatio, 1e-12)
        val mean = rr.average()
        assertEquals(sqrt(rr.sumOf { (it - mean) * (it - mean) } / 4), m.sdnnMs, 1e-9)
    }

    @Test fun `pnn50 counts differences strictly above 50 ms`() {
        // Rozdíly: 60, -50, 70, -80 → nad 50 ms jsou 3 ze 4.
        val m = HrvCalculator.compute(listOf(1000.0, 1060.0, 1010.0, 1080.0, 1000.0))!!
        assertEquals(0.75, m.pnn50, 1e-12)
    }

    @Test fun `out of range intervals are rejected`() {
        val ok = RrArtifactFilter().classify(listOf(250.0, 800.0, 2100.0, 805.0, Double.NaN))
        assertContentEquals(booleanArrayOf(false, true, false, true, false), ok)
    }

    @Test fun `missed beat and extra beat are flagged relative to neighbours`() {
        val rr = MutableList(20) { 1000.0 + (it % 3) * 10 }
        rr[8] = 2010.0 // vynechaný úder (dvojnásobný interval)
        rr[14] = 480.0 // falešně detekovaný úder rozdělí interval na dva
        rr[15] = 530.0
        val ok = RrArtifactFilter().classify(rr)
        assertEquals(listOf(8, 14, 15), ok.indices.filter { !ok[it] })
    }

    @Test fun `rmssd skips differences across a removed beat`() {
        val clean = listOf(1000.0, 1010.0, 1000.0, 1010.0, 1000.0, 1010.0, 1000.0, 1010.0, 1000.0, 1010.0)
        val withArtifact = clean.toMutableList().apply { add(5, 1600.0) }
        val a = HrvCalculator.compute(clean)!!
        val b = HrvCalculator.compute(withArtifact)!!
        assertEquals(10.0, a.rmssdMs, 1e-9)
        assertEquals(10.0, b.rmssdMs, 1e-9)
        assertEquals(clean.size - 1 - 1, b.pairCount)
        assertEquals(1.0 / withArtifact.size, b.artifactRatio, 1e-9)
    }

    @Test fun `too short series yields null`() {
        assertNull(HrvCalculator.compute(listOf(800.0, 810.0)))
        assertNull(HrvCalculator.compute(listOf(800.0, 100.0, 810.0, 50.0)))
        assertNotNull(HrvCalculator.compute(listOf(800.0, 810.0, 805.0)))
    }

    @Test fun `gradual trend is not treated as artifact`() {
        // Pomalé zpomalování tepu během ustálení nesmí být vyřazeno.
        val rr = List(60) { 800.0 + it * 4.0 }
        val m = HrvCalculator.compute(rr)!!
        assertEquals(0.0, m.artifactRatio)
        assertTrue(m.rmssdMs in 3.9..4.1)
    }
}
