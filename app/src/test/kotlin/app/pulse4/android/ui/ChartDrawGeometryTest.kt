package app.pulse4.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Geometrie [MultiSeriesLineChart] po rozdělení na cachovanou vrstvu řad a vrstvu kurzoru (bod 10). */
class ChartDrawGeometryTest {

    private val span = ChartIndexSpan(0, 6)

    @Test
    fun `finger position maps to the same index as the drawn point`() {
        val width = 412f
        val values = listOf(70.0, 70.5, 71.0, 70.8, 70.2, 69.9, 70.1)
        val pts = chartSeriesPoints(values, ChartYScale(69.0, 3.0), width, 195f, span)
        assertEquals(7, pts.size)
        pts.forEachIndexed { i, p -> assertEquals(i, chartIndexForX(p.x, width, span)) }
    }

    @Test
    fun `touches outside the plot clamp to first and last index`() {
        assertEquals(0, chartIndexForX(-50f, 300f, span))
        assertEquals(6, chartIndexForX(10_000f, 300f, span))
    }

    @Test
    fun `points skip missing and non-finite values but keep their x position`() {
        val values = listOf(1.0, null, Double.NaN, 4.0, Double.POSITIVE_INFINITY, 6.0, 7.0)
        val pts = chartSeriesPoints(values, ChartYScale(0.0, 10.0), 200f, 100f, span)
        assertEquals(4, pts.size)
        val chartW = 200f - CHART_PAD_X * 2
        assertEquals(CHART_PAD_X + chartW * span.fraction(3), pts[1].x, 1e-4f)
    }

    @Test
    fun `y maps scale bottom and top to the plot edges`() {
        val scale = ChartYScale(lo = 50.0, span = 20.0)
        val chartH = 175f
        assertEquals(CHART_PAD_Y + chartH, chartYPx(50.0, scale, CHART_PAD_Y, chartH), 1e-4f)
        assertEquals(CHART_PAD_Y, chartYPx(70.0, scale, CHART_PAD_Y, chartH), 1e-4f)
        assertTrue(chartYPx(60.0, scale, CHART_PAD_Y, chartH) in CHART_PAD_Y..(CHART_PAD_Y + chartH))
    }

    @Test
    fun `cursor y matches the drawn point y`() {
        val values = listOf(3.0, 5.0, 4.0, 8.0, 2.0, 6.0, 7.0)
        val scale = ChartYScale(0.0, 10.0)
        val w = 320f
        val h = 195f
        val pts = chartSeriesPoints(values, scale, w, h, span)
        val chartH = h - CHART_PAD_Y * 2
        values.forEachIndexed { i, v -> assertEquals(pts[i].y, chartYPx(v, scale, CHART_PAD_Y, chartH), 1e-4f) }
    }
}
