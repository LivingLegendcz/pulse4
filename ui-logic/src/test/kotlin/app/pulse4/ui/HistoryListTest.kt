package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HistoryListTest {
    private data class Row(val kg: Double, val counted: Boolean = true)

    private fun delta(rows: List<Row>, index: Int) =
        HistoryList.deltaToPreviousCounted(rows, index, { it.counted }, { it.kg })

    @Test fun `delta skips a weighing that is not counted`() {
        // nejnovější první: moje 80,4 · dítě 31,0 (čeká na rozhodnutí) · moje 80,0
        val rows = listOf(Row(80.4), Row(31.0, counted = false), Row(80.0))

        assertEquals(0.4, delta(rows, 0)!!, 1e-9)
        assertNull(delta(rows, 1), "a row that is not counted has no delta of its own")
        assertNull(delta(rows, 2), "the oldest row has nothing to compare with")
    }

    @Test fun `delta is empty when no older counted row is loaded`() {
        val rows = listOf(Row(80.4), Row(31.0, counted = false))

        assertNull(delta(rows, 0))
        assertNull(delta(rows, 5))
    }
}
