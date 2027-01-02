package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignalRadarTest {
    private val radar = SignalRadar()
    private var now = 0L

    private fun hear(vararg dbm: Int): SignalReading = dbm.map { radar.add(it, now).also { now += 500 } }.last()!!

    @Test fun `walking to the watch and away changes the zone and the trend`() {
        assertEquals(SignalZone.FAR, hear(-90, -90, -90, -90, -90, -90, -90).zone)
        val coming = hear(-80, -76, -72, -70, -66, -62)
        assertEquals(SignalTrend.CLOSER, coming.trend)
        assertTrue(coming.zone < SignalZone.FAR)
        val there = hear(*IntArray(20) { -45 })
        assertEquals(SignalReading(there.closeness, SignalZone.AT_HAND, SignalTrend.STEADY, -45), there)
        assertTrue(there.closeness > 0.9f)
        assertEquals(SignalTrend.AWAY, hear(-60, -66, -70, -74, -78).trend)
    }

    @Test fun `single dropouts, wobble at an edge and invalid values do not move it`() {
        val calm = hear(-60, -60, -60, -60, -60, -60, -60, -60)
        assertEquals(calm, hear(-95))
        assertNull(radar.add(127, now))
        hear(*IntArray(10) { -63 })
        assertEquals(setOf(SignalZone.NEAR), List(12) { hear(if (it % 2 == 0) -65 else -63).zone }.toSet())
    }

    @Test fun `after a lost link the old strength is not compared with the new one`() {
        hear(*IntArray(10) { -45 })
        radar.reset()
        val back = hear(-88)
        assertEquals(SignalZone.FAR, back.zone)
        assertEquals(SignalTrend.STEADY, back.trend)
    }

    @Test fun `the track keeps one bar a second, the gap after a lost link and the best strength of the whole search`() {
        assertNull(radar.track)
        hear(*IntArray(10) { -50 })
        val near = radar.track!!
        assertEquals(60, near.bars.size)
        assertEquals(List(5) { near.best }, near.bars.filterNotNull())
        now += 2_000 // telefon odpověděl pozdě, spojení ale drží
        hear(-50)
        assertEquals(8, radar.track!!.bars.takeLastWhile { it != null }.size)
        radar.reset()
        now += 4_000
        val back = hear(-90)
        assertEquals(listOf(near.best, null, null, null, back.closeness), radar.track!!.bars.takeLast(5))
        hear(*IntArray(130) { -90 })
        assertEquals(SignalTrack(List(60) { back.closeness }, near.best, -50), radar.track)
    }
}
