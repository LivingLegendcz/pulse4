package app.pulse4.android.ui

import androidx.compose.runtime.snapshots.Snapshot
import app.pulse4.ui.Fmt
import app.pulse4.ui.UnitSystem
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Dny a jednotky na obrazovkách (H1-12, H1-13, H1-14 a zbytek „activeFmtFlow při změně jednotek“). */
class DatesAndUnitsAppTest {
    private fun source(name: String): String =
        listOf(File("src/main/kotlin/app/pulse4/android/ui/$name"), File("app/src/main/kotlin/app/pulse4/android/ui/$name"))
            .first { it.isFile }.readText()

    /** H1-12 (port of VerifyUiDataH1Test.activitiesSevenDayFilterCoversSevenCalendarDays) against the real filter. */
    @Test
    fun activitiesSevenDayFilterCoversSevenCalendarDays() {
        val today = LocalDate.of(2026, 3, 18)
        val days = (0..60).map { today.minusDays(it.toLong()) }
        val activities7 = days.count { activityDateMatches(ActivityDateFilter.LAST_7D, it.toString(), today, null) }
        val activities30 = days.count { activityDateMatches(ActivityDateFilter.LAST_30D, it.toString(), today, null) }
        val metrics7 = days.count { isDateInMetricsWindow(it.toString(), today, 7) }
        val metrics30 = days.count { isDateInMetricsWindow(it.toString(), today, 30) }
        assertEquals(
            listOf(metrics7, metrics30),
            listOf(activities7, activities30),
            """calendar days covered by "7 dní" / "30 dní": Metrics = [$metrics7, $metrics30], Activities = [$activities7, $activities30]""",
        )
        assertEquals(listOf(7, 30), listOf(activities7, activities30))
        // The other filters keep their meaning.
        assertTrue(activityDateMatches(ActivityDateFilter.THIS_MONTH, "2026-03-01", today, null))
        assertFalse(activityDateMatches(ActivityDateFilter.THIS_MONTH, "2026-02-28", today, null))
        assertTrue(activityDateMatches(ActivityDateFilter.CUSTOM_DATE, "2026-03-02", today, LocalDate.of(2026, 3, 2)))
        assertFalse(activityDateMatches(ActivityDateFilter.LAST_7D, "garbage", today, null))
    }

    /**
     * Review of H1-12: the shared window helper also cut off days after today. An activity carries the day of the
     * zone it was recorded in, so one from a zone that is already in tomorrow (a contact abroad, the user's own
     * from a trip) is the newest row; "7 dní" must not hide it until the viewer's midnight.
     */
    @Test
    fun activityFromAZoneAlreadyInTomorrowStaysInTheLastDaysFilters() {
        val today = LocalDate.of(2026, 3, 18)
        val tomorrow = today.plusDays(1).toString()
        assertTrue(activityDateMatches(ActivityDateFilter.ALL, tomorrow, today, null))
        assertTrue(activityDateMatches(ActivityDateFilter.LAST_7D, tomorrow, today, null), "the 7-day filter hid it although the unfiltered list shows it first")
        assertTrue(activityDateMatches(ActivityDateFilter.LAST_30D, tomorrow, today, null))
        // The lower edge is unchanged: seven calendar days including today.
        assertTrue(activityDateMatches(ActivityDateFilter.LAST_7D, today.minusDays(6).toString(), today, null))
        assertFalse(activityDateMatches(ActivityDateFilter.LAST_7D, today.minusDays(7).toString(), today, null))
        assertFalse(activityDateMatches(ActivityDateFilter.LAST_30D, today.minusDays(30).toString(), today, null))
        // Charts on Metrics still end today.
        assertFalse(isDateInMetricsWindow(tomorrow, today, 7))
    }

    /** H1-13: one "today" for all personal screens; the Activities filter follows it over midnight. */
    @Test
    fun personalScreensUseTheSharedTodayHelper() {
        val personal = source("PersonalScreens.kt")
        assertFalse("LocalDate.now(" in personal, "PersonalScreens computes \"today\" ad hoc again instead of rememberToday(sl)")
        assertTrue("val today by rememberToday(sl)" in personal)
        assertTrue("remember(unifiedList, sportsFilter, sourcesFilter, dateFilter, customDate, today)" in personal)
        val groups = source("GroupsScreen.kt")
        assertTrue("val groupToday by rememberToday(sl)" in groups)
        val currentDate = source("CurrentDate.kt")
        assertTrue("repeatOnLifecycle(Lifecycle.State.RESUMED)" in currentDate, "today must be re-checked when the screen resumes")
    }

    /**
     * Follow-up of H1-13: the screens outside PersonalScreens that still took "today" from the phone's clock on
     * their own (pending consents in Sharing, the grant editor in Settings, the personal band, the disclosure
     * sentence) use the shared helper too, so they agree with the rest of the app and move over midnight.
     */
    @Test
    fun otherScreensTakeTodayFromTheSharedHelperToo() {
        val overview = source("SharingOverviewScreen.kt")
        assertFalse("LocalDate.now(" in overview, "the pending requests tab computes \"today\" ad hoc")
        assertEquals(2, Regex("""HistoryDisclosure\.revealed\(grant\.scope, awaitingIds, today\)""").findAll(overview).count())
        assertFalse("LocalDate.now(" in source("SharingDisclosureUi.kt"), "the disclosure sentence asks the clock again")
        assertTrue("if (history.untilYesterday)" in source("SharingDisclosureUi.kt"))
        val chip = source("MetricStatusChip.kt")
        assertFalse("LocalDate.now(" in chip)
        assertTrue("produceState<PersonalBand.Band?>(null, type, refreshKey, today)" in chip, "the band is recomputed after midnight")
        val settings = source("SettingsHubScreen.kt")
        assertFalse("remember(sl.settings.zoneId) { LocalDate.now(" in settings, "a remembered \"today\" stays yesterday after midnight")
        assertTrue("val today by rememberToday(sl)" in settings)
    }

    /** Leftover: a unit change anywhere (Settings writes `activeFmt` directly) reaches the flow and the composition. */
    @Test
    fun activeFormatterChangeReachesTheFlowAndRecomposition() {
        val before = activeFmt
        try {
            val imperial = Fmt(ZoneId.of("Europe/Prague"), units = UnitSystem.IMPERIAL)
            activeFmt = imperial
            assertSame(imperial, activeFmtFlow.value)
            assertSame(imperial, fmt)
            // `fmt` is snapshot state: a composable that reads it is invalidated when the formatter changes.
            val reads = mutableListOf<Any>()
            val snapshot = Snapshot.takeSnapshot(readObserver = { reads += it })
            try {
                snapshot.enter { fmt }
            } finally {
                snapshot.dispose()
            }
            assertTrue(reads.isNotEmpty(), "reading fmt is not observed by Compose, screens would keep the old units")
        } finally {
            activeFmt = before
        }
    }

    /** H1-14: no hand-built km/h or m/s speed labels are left on the activity screens. */
    @Test
    fun activityScreensFormatSpeedThroughTheFormatter() {
        val personal = source("PersonalScreens.kt")
        assertFalse("km/h\"" in personal, "hard-coded km/h label in PersonalScreens")
        assertFalse("* 3.6" in personal, "hand-made m/s -> km/h conversion in PersonalScreens")
        assertTrue("private fun Channel.unitLabel(): String = app.pulse4.ui.ActivityChannelUnits.unit(this, fmt)" in personal)
        val telemetry = source("GarminRunningTelemetry.kt")
        assertFalse("s/km\".format" in telemetry)
        assertFalse("\"+%.0f m\"" in telemetry)
    }

    /**
     * Review of H1-14: the chart values were converted to the user's units inside the call of the chart, so every
     * move of the cursor (a recomposition per frame) built a new list for every stacked chart. The conversion is
     * remembered per channel, chart data and unit system.
     */
    @Test
    fun chartUnitConversionIsNotRepeatedOnEveryRecomposition() {
        val personal = source("PersonalScreens.kt")
        assertFalse(
            Regex("""LineChart\(\s*(values = )?app\.pulse4\.ui\.ActivityChannelUnits\.convert\(""").containsMatchIn(personal),
            "a chart converts its values on every recomposition",
        )
        val remembered = Regex("""remember\((ch|channel), (chChart|chart), (chUnits|chartUnits)\) \{ app\.pulse4\.ui\.ActivityChannelUnits\.convert\(""")
        assertEquals(2, remembered.findAll(personal).count())
    }

    /** Review of H1-14: the GAP card takes the difference from the two paces it shows, not from the raw values. */
    @Test
    fun gapDifferenceComesFromTheShownPaces() {
        val telemetry = source("GarminRunningTelemetry.kt")
        assertTrue("val deltaStr = fmt.paceDelta(realPaceSPerKm, gapPaceSPerKm)" in telemetry)
        assertFalse("fmt.paceDelta(gapPaceSPerKm - realPaceSPerKm)" in telemetry)
    }

    /**
     * Review of H1-10: the tile on Today and the metric detail built "… vs medián" by hand for most metrics, each with
     * its own sign and precision ("-0,0 kg" for a difference that rounds away, one decimal for bone mass on the tile
     * and two in the detail, kilograms under a value shown in percent). Both go through one rule now.
     */
    @Test
    fun differenceFromTheMedianHasOneRuleOnTodayAndInTheDetail() {
        val personal = source("PersonalScreens.kt")
        // The tile says "o 12 ms méně než obvykle"; precision and unit still come from MetricDelta.
        assertTrue("usualComparison(mType, currentNumeric, loaded.usualByType[mType], isToday, cfg.unit)" in personal)
        assertTrue("MetricDelta.magnitude(type, value - usual, unit, fmt)" in source("DaySummaryCard.kt"))
        assertTrue("app.pulse4.ui.MetricDelta.vsMedian(type, diff, cfg.unit, fmt, bodyMode)" in personal)
        assertTrue(
            "app.pulse4.ui.MetricDelta.BodyMode(asShare = bodyUnitMode == BodyUnitMode.PERCENT, refWeightKg = rw)" in personal,
        )
        assertTrue("metricDeltaColor(type, if (app.pulse4.ui.MetricDelta.vanished(text)) 0.0 else diff)" in personal)
        val handBuilt = personal.lines().filter { "vs medián\"" in it }
        assertEquals(emptyList(), handBuilt, "a hand-built difference from the median")
    }
}
