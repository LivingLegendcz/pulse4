package app.pulse4.android.ui

import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.TrackPoint
import app.pulse4.physio.HrMaxReference
import app.pulse4.physio.HrMaxSource
import app.pulse4.physio.HrZones
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F-06 / H1-15: tepové zóny detailu aktivity, relativní úsilí a barvy tepu na mapě mají jeden zdroj: zóny ze
 * zařízení, jinak osobní maximum tepu (Nastavení nebo věk). Maximum samotné aktivity referencí není nikdy.
 */
class ActivityHrZonesTest {
    private val user195 = HrMaxReference(195, HrMaxSource.USER)

    /** Lehká hodina 138–146 tepů/min s jedním 20s výkyvem na 172 (scénář z ověření F-06). */
    private val easyHourWithSpike = (0..3600).map { s ->
        TrackPoint(tMs = s * 1000L, heartRate = if (s in 1800 until 1820) 172 else if (s % 120 < 60) 146 else 138)
    }

    @Test
    fun zonesFromTheWatchWinOverTheEstimate() {
        val watch = listOf(60.0, 240.0, 200.0, 80.0, 20.0)
        val resolved = ActivityHrZones.resolve(watch, easyHourWithSpike, user195)

        assertEquals(ResolvedHrZones(watch, estimate = null), resolved)
    }

    @Test
    fun withoutWatchZonesTheEstimateUsesThePersonalMaximumNotTheSessionPeak() {
        val resolved = assertNotNull(ActivityHrZones.resolve(emptyList(), easyHourWithSpike, user195))

        assertEquals(user195, resolved.estimate, "the card must say the zones are an estimate and from which maximum")
        assertTrue(resolved.timesS[2] > 3500.0, "the easy hour is Z3 (70-80 % of 195): ${resolved.timesS}")
        assertEquals(20.0, resolved.timesS[3], "only the spike is Z4: ${resolved.timesS}")
        assertEquals(0.0, resolved.timesS[4], "a 20 s spike to 172 is no Z5 time: ${resolved.timesS}")
    }

    @Test
    fun noZonesWithoutWatchZonesAndWithoutAPersonalMaximum() {
        assertNull(ActivityHrZones.resolve(emptyList(), easyHourWithSpike, reference = null))
        assertNull(ActivityHrZones.mapLowerBounds(null))
    }

    @Test
    fun mapColoursUseTheSameZoneBoundsAsTheZoneCard() {
        val bounds = assertNotNull(ActivityHrZones.mapLowerBounds(user195))
        val color = HeartRateMapColors.scale(easyHourWithSpike.mapNotNull { it.heartRate }, bounds)

        for (hr in listOf(90, 110, 130, 146, 160, 172, 180, 190)) {
            val zone = HrZones.zoneIndex(hr.toDouble(), bounds) ?: 0
            assertEquals(HeartRateMapColors.COLORS[zone], color(hr), "map colour of $hr bpm follows the zone card")
        }
        // Dříve: 90 % z maxima aktivity (172) = Z5 i pro 155 tepů/min. S osobním maximem 195 je 172 jen Z4.
        assertEquals(HeartRateMapColors.COLORS[3], color(172))
        assertEquals(HeartRateMapColors.COLORS[2], color(155))
        assertEquals(HeartRateMapColors.NO_HEART_RATE, color(null))
    }

    @Test
    fun withoutAPersonalMaximumTheMapOnlyShowsARelativeScale() {
        val steady = HeartRateMapColors.scale(List(600) { 140 }, zoneLowerBounds = null)
        assertEquals(HeartRateMapColors.COLORS.first(), steady(140), "a steady effort is not painted as maximal")

        val ramp = (100..180).toList()
        val relative = HeartRateMapColors.scale(ramp, zoneLowerBounds = null)
        assertEquals(HeartRateMapColors.COLORS.first(), relative(100))
        assertEquals(HeartRateMapColors.COLORS.last(), relative(180))
        assertEquals(HeartRateMapColors.NO_HEART_RATE, HeartRateMapColors.scale(emptyList(), null)(150))
    }

    @Test
    fun theReferencePrefersTheEnteredValueAndOtherwiseTheAgeOnTheActivityDay() = withJdbcRoomDb { db ->
        val s = Settings(db)
        val day = LocalDate.of(2026, 12, 16)
        assertNull(s.hrMaxReference(day), "no value and no date of birth: no fallback zones")

        s.put(KEY_BIRTH_DATE, "1986-05-01")
        assertEquals(HrMaxReference(180, HrMaxSource.AGE_ESTIMATE), s.hrMaxReference(day))
        assertEquals(HrMaxReference(187, HrMaxSource.AGE_ESTIMATE), s.hrMaxReference(LocalDate.of(2016, 6, 1)), "age at the activity")

        s.setHrMaxUserBpm(192)
        assertEquals(HrMaxReference(192, HrMaxSource.USER), s.hrMaxReference(day))
        assertEquals(192, s.hrMaxUserBpm())

        s.put(KEY_HR_MAX, "1860")
        assertEquals(HrMaxSource.AGE_ESTIMATE, s.hrMaxReference(day)?.source, "a stored typo is ignored")

        s.setHrMaxUserBpm(null)
        assertNull(s.hrMaxUserBpm())
        assertEquals(HrMaxSource.AGE_ESTIMATE, s.hrMaxReference(day)?.source)
    }

    /** Text řetězce [id] v češtině a v angličtině, přímo ze souborů, které se balí do aplikace. */
    private fun texts(id: Int): Pair<String, String> {
        val name = R.string::class.java.fields.first { it.getInt(null) == id }.name
        fun read(dir: String): String {
            val xml = File("src/main/res/$dir/strings_misc.xml").readText()
            return assertNotNull(Regex("<string name=\"$name\">(.*?)</string>").find(xml), "$name is missing in $dir").groupValues[1]
        }
        return read("values") to read("values-en")
    }

    @Test
    fun everyPlaceThatUsesEstimatedZonesSaysSoAndNamesTheMaximum() {
        val notes = HrMaxSource.entries.flatMap { source -> HrEstimatePlace.entries.map { place -> HrEstimateLabels.note(source, place) } }
        assertEquals(notes.size, notes.toSet().size, "each place and each origin of the maximum has its own text")

        val labels = notes + listOf(R.string.misc_hrzones_estimated_title, R.string.misc_map_hr_zones_estimate, R.string.misc_hrmax_status_estimate)
        for (id in labels) {
            val (czech, english) = texts(id)
            assertTrue("odhad" in czech.lowercase(), "the Czech text does not say it is an estimate: $czech")
            assertTrue("estimate" in english.lowercase(), "the English text does not say it is an estimate: $english")
        }
        for (id in notes) {
            val (czech, english) = texts(id)
            assertTrue("%d" in czech && "%d" in english, "the note must name the maximum it used: $czech / $english")
        }
        val (settingsCzech, settingsEnglish) = texts(R.string.misc_hrmax_explanation)
        assertTrue("odhad" in settingsCzech && "estimate" in settingsEnglish, "the setting says what it is used for: an estimate")
        // Barvy tepu na mapě žádná obrazovka nezapíná; nastavení je proto neslibuje.
        assertTrue("map" !in settingsCzech && "map" !in settingsEnglish, "the setting promises map colours no screen shows")
    }

    @Test
    fun helpTextsNoLongerClaimThatTheAppNeverEstimatesZones() {
        val zones = getTelemetryTopicContent(TelemetryTopic.HR_ZONES)
        val effort = getTelemetryTopicContent(TelemetryTopic.RELATIVE_EFFORT)

        for (help in listOf(zones, effort)) {
            val text = "${help.title} ${help.subtitle} ${help.description}"
            assertTrue("odhad" in text.lowercase(), "the help must say that missing zones are estimated: $text")
            assertTrue("maximálního tepu" in text, "the help must say what the estimate is based on: $text")
        }
        assertTrue("sama nepočítá" !in zones.description, "the app does compute zones when the watch gave none")
        assertTrue("Bez nich se nezobrazuje" !in effort.description, "the effort is shown for estimated zones too")
    }
}
