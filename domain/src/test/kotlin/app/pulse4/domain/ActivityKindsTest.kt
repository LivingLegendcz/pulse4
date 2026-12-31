package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityKindsTest {
    @Test
    fun `Garmin keys are found with and without the version ending and never twice`() {
        assertEquals("Dechové cvičení", ActivityKinds.of("breathwork")?.name)
        assertEquals("Veslování", ActivityKinds.of("rowing")?.name)
        assertEquals("Běžky", ActivityKinds.of("cross_country_skiing_ws")?.name)
        assertNull(ActivityKinds.of("cold_plunge"))
        assertEquals(ActivityKinds.ALL.size, ActivityKinds.ALL.map { it.key.removeSuffix("_v2") }.toSet().size)
    }

    @Test
    fun `the kind is read from the title when the source has only that`() {
        fun kind(title: String) = Sport.OTHER.kindOf(null, title)?.key
        assertEquals("breathwork", kind("Dýchání"))
        assertEquals("breathwork", kind("Dechové cvičení"))
        assertEquals("breathwork", kind("Guided breathing"))
        assertEquals("yoga", kind("Praha - Jóga"))
        assertEquals("table_tennis", kind("Stolní tenis"))
        assertEquals("multi_sport", kind("Multisport (3 úseky)"))
        assertNull(kind("Ostatní aktivita"))
        assertNull(kind("Boxerky na praní"))
        assertNull(Sport.RUNNING.kindOf(null, "Běh po józe, dýchání"))
        assertEquals("trail_running", Sport.RUNNING.kindOf("trail_running", "Ráno")?.key)
        assertEquals("yoga", Sport.OTHER.kindOf("other", "Jóga")?.key)
    }

    @Test
    fun `an activity without its own title is called by its kind and only real wholes have legs`() {
        val a = Activity("fit-1", Provider.GARMIN_DIRECT, "a", null, Sport.OTHER, 0, "UTC", 60.0)
        assertEquals("Ostatní aktivita", a.shownTitle)
        assertEquals("Dechové cvičení", a.copy(garminType = "breathwork", title = " ").shownTitle)
        assertEquals("Ráno", a.copy(garminType = "breathwork", title = "Ráno").shownTitle)
        assertFalse(a.copy(garminType = "breathwork").hasLegs)
        assertTrue(a.copy(garminType = "multi_sport").hasLegs)
        assertTrue(a.copy(garminType = "breathwork", tags = setOf(ActivityKinds.PARTS_TAG)).hasLegs)
    }
}
