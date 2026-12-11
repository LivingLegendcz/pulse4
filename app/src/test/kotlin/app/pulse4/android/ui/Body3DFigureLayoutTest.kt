package app.pulse4.android.ui

import androidx.compose.ui.unit.IntOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

/** Pomocné výpočty 3D postavy, které se po bodu 7 čtou v draw / layout fázi místo v kompozici. */
class Body3DFigureLayoutTest {

    @Test
    fun `yaw degrees wrap into 0 to 359`() {
        assertEquals(0, yawDegrees(0f))
        assertEquals(90, yawDegrees((PI / 2).toFloat()))
        assertEquals(180, yawDegrees(PI.toFloat()))
        assertEquals(270, yawDegrees((-PI / 2).toFloat()))
        assertEquals(0, yawDegrees((2 * PI).toFloat()))
        assertEquals(10, yawDegrees(0.18f))
    }

    @Test
    fun `preset proximity uses the shortest angle and wraps around`() {
        assertTrue(isNearYaw(0.2f, 0f))
        assertFalse(isNearYaw(0.3f, 0f))
        assertTrue(isNearYaw((2 * PI - 0.1).toFloat(), 0f))
        assertTrue(isNearYaw((-PI + 0.1).toFloat(), PI.toFloat()))
    }

    private fun layout(isLeft: Boolean, centerY: Float) =
        CalloutBadgeLayout(segmentId = 2, anchorX = 100f, anchorY = centerY, isLeft = isLeft, pillCenterY = centerY)

    @Test
    fun `left and right pills dock to their margins`() {
        val left = calloutPillOffset(layout(true, 200f), 400f, 500f, 108f, 46f, 8f)
        val right = calloutPillOffset(layout(false, 200f), 400f, 500f, 108f, 46f, 8f)
        assertEquals(IntOffset(8, 177), left)
        assertEquals(IntOffset(400 - 8 - 108, 177), right)
    }

    @Test
    fun `pills are clamped below the HUD and above the bottom edge`() {
        assertEquals(34, calloutPillOffset(layout(true, 0f), 400f, 500f, 108f, 46f, 8f).y)
        assertEquals(500 - 46 - 8, calloutPillOffset(layout(true, 1000f), 400f, 500f, 108f, 46f, 8f).y)
    }

    @Test
    fun `tiny viewport does not throw and missing layout moves the pill off screen`() {
        calloutPillOffset(layout(true, 10f), 120f, 40f, 108f, 46f, 8f)
        val hidden = calloutPillOffset(null, 400f, 500f, 108f, 46f, 8f)
        assertTrue(hidden.x < 0 && hidden.y < 0)
    }
}
