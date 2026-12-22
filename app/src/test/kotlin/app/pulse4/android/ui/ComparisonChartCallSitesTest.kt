package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** H1-V05: srovnání téhož kanálu a segmentů těla začíná na společné ose (logika osy je v ComparisonScaleTest). */
class ComparisonChartCallSitesTest {
    /** H1-V05: the activity compare and the segmental chart ask for one shared axis (same channel / same unit). */
    @Test
    fun sameUnitComparisonChartsStartOnASharedAxis() {
        val src = listOf(File("src/main/kotlin/app/pulse4/android/ui/PersonalScreens.kt"), File("app/src/main/kotlin/app/pulse4/android/ui/PersonalScreens.kt"))
            .first { it.isFile }.readText()
        val at = src.indexOf("infoKey = ChartKey.ACTIVITY_COMPARE_CHANNEL")
        assertTrue(at > 0)
        val call = src.substring(src.lastIndexOf("MultiSeriesLineChart(", at), at + 300)
        assertTrue("defaultIndependentScale = false" in call, call)
        val segmental = src.indexOf("Porovnání svalů v částech těla")
        assertTrue(segmental > 0)
        assertTrue("defaultIndependentScale = false" in src.substring(segmental, segmental + 300))
    }
}
