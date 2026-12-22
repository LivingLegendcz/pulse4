package app.pulse4.physio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** F-06 / H1-15: náhradní zóny z osobního maxima tepu, nikdy z maxima samotné aktivity. */
class HrZonesTest {
    @Test
    fun `the user's value wins over the age estimate`() {
        assertEquals(HrMaxReference(192, HrMaxSource.USER), HrMax.reference(userBpm = 192, ageYears = 40))
        assertEquals(HrMaxReference(180, HrMaxSource.AGE_ESTIMATE), HrMax.reference(userBpm = null, ageYears = 40))
        assertNull(HrMax.reference(userBpm = null, ageYears = null), "without a value and an age no zones are estimated")
    }

    @Test
    fun `input is validated before it is stored`() {
        assertEquals(HrMax.Input.Valid(186), HrMax.parse(" 186 "))
        assertEquals(HrMax.Input.OutOfRange, HrMax.parse("1860"))
        assertEquals(HrMax.Input.OutOfRange, HrMax.parse("60"))
        assertEquals(HrMax.Input.NotANumber, HrMax.parse("abc"))
        assertEquals(HrMax.Input.Cleared, HrMax.parse("  "))
        assertNull(HrMax.reference(userBpm = 999, ageYears = null), "a stored value outside the range is ignored")
    }

    @Test
    fun `Tanaka estimate`() {
        assertEquals(187, HrMax.ageEstimate(30))
        assertNull(HrMax.ageEstimate(5))
    }

    @Test
    fun `one short spike does not turn an easy hour into a race`() {
        // Hodina kolem 140 tepů/min a 20 s sprintu na 172 (scénář z ověření F-06). HRmax uživatele 195.
        // Ze samotné aktivity (maximum 172) by byla celá hodina v Z4 a sprint v Z5.
        val samples = (0 until 3600).map { s -> s * 1000L to if (s in 1800 until 1820) 172.0 else 140.0 + (s % 7) }
        val zones = HrZones.timeInZones(samples, HrZones.lowerBoundsBpm(195))

        assertEquals(5, zones.size)
        assertTrue(zones[2] > 3500.0, "almost all of the hour is Z3 (70-80 % of 195): $zones")
        assertEquals(20.0, zones[3], "only the spike is above 80 %: $zones")
        assertEquals(0.0, zones[4], "no Z5 time from a 20 s spike to 172 bpm")
    }

    @Test
    fun `time below Z1 and gaps are not counted`() {
        val bounds = HrZones.lowerBoundsBpm(200)
        // 60 s pod 50 % (100 tepů/min), pak pauza 5 minut, pak 60 s v Z2.
        val samples = (0..60).map { it * 1000L to 90.0 } + (0..60).map { 360_000L + it * 1000L to 125.0 }
        val zones = HrZones.timeInZones(samples, bounds)

        assertEquals(listOf(0.0, 60.0, 0.0, 0.0, 0.0), zones)
        assertNull(HrZones.zoneIndex(99.0, bounds))
        assertEquals(4, HrZones.zoneIndex(185.0, bounds))
    }
}
