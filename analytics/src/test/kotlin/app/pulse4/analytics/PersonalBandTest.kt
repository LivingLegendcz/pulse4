package app.pulse4.analytics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PersonalBandTest {
    @Test
    fun `band is median plus minus two robust standard deviations`() {
        // 1..21: medián 11, MAD 5 (·1,4826 = 7,41), IQR 10 (/1,349 = 7,41).
        val band = assertNotNull(PersonalBand.of((1..21).map { it.toDouble() }))
        assertEquals(11.0, band.median)
        assertEquals(11.0 - 2 * 7.413, band.low, 0.01)
        assertEquals(11.0 + 2 * 7.413, band.high, 0.01)
        assertEquals(21, band.count)
        assertEquals(PersonalBand.Position.WITHIN, band.position(20.0))
        assertEquals(PersonalBand.Position.ABOVE, band.position(26.0))
        assertEquals(PersonalBand.Position.BELOW, band.position(-4.0))
    }

    @Test
    fun `single outliers do not widen the band and too few values give none`() {
        val steady = List(20) { 50.0 + it % 3 }
        val clean = assertNotNull(PersonalBand.of(steady))
        val withOutlier = assertNotNull(PersonalBand.of(steady + 120.0))
        assertTrue(withOutlier.high - clean.high < 1.0, "${clean.high} -> ${withOutlier.high}")
        assertNull(PersonalBand.of(List(9) { 50.0 }))
        assertNull(PersonalBand.of(List(9) { 50.0 } + Double.NaN))
    }

    @Test
    fun `constant and nearly constant series keep a non-zero band`() {
        val constant = assertNotNull(PersonalBand.of(List(30) { 2.0 }))
        assertEquals(1.96, constant.low, 1e-9)
        assertEquals(2.04, constant.high, 1e-9)
        // Většina hodnot shodná (MAD i IQR nulové): použije se klasická SD.
        val mostlySame = assertNotNull(PersonalBand.of(List(26) { 40.0 } + listOf(41.0, 41.0, 39.0, 42.0)))
        assertTrue(mostlySame.high > 40.8 && mostlySame.high < 42.0, "${mostlySame.high}")
    }

    @Test
    fun `log scale gives a band symmetric in ratio`() {
        val values = List(30) { if (it % 2 == 0) 50.0 else 72.0 }
        val band = assertNotNull(PersonalBand.of(values, logScale = true))
        assertEquals(60.0, band.median, 1e-6)
        assertEquals(band.median / band.low, band.high / band.median, 1e-9)
        assertNull(PersonalBand.of(List(30) { 0.0 }, logScale = true))
    }
}
