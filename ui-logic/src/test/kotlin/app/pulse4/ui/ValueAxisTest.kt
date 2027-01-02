package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ValueAxisTest {
    @Test fun `osa ma kulaty krok a obsahuje vsechny hodnoty`() {
        assertEquals(ValueAxis(10, 40, 10), ValueAxis.of(listOf(16.0, 40.0)))
        assertEquals(ValueAxis(0, 40, 10), ValueAxis.of(listOf(23.0, 37.0), fromZero = true))
        assertEquals(ValueAxis(94, 100, 2), ValueAxis.of(listOf(95.0, 100.0), limit = 100))
        for (min in 0..120 step 7) for (spread in 0..180 step 11) {
            val axis = ValueAxis.of(listOf(min + 0.4, min + spread + 0.6))
            assertTrue(axis.part(min + 0.4) in 0f..1f && axis.part(min + spread + 0.6) in 0f..1f, "$axis")
            assertTrue(axis.lines.count() in 2..5 && axis.lines.last == axis.high, "$axis")
        }
    }

    @Test fun `stejne hodnoty maji kolem sebe misto a osa neprekroci limit`() {
        assertEquals(ValueAxis(59, 61, 1), ValueAxis.of(listOf(60.0, 60.0)))
        assertEquals(ValueAxis(99, 100, 1), ValueAxis.of(listOf(100.0, 100.0), limit = 100))
        assertEquals(ValueAxis(0, 1, 1), ValueAxis.of(listOf(0.0), fromZero = true))
    }
}
