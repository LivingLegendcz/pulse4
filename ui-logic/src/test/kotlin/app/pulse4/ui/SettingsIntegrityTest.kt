package app.pulse4.ui

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** H2-11: trasa záložek Nastavení a datum vypršení klíče Garmin zadané uživatelem. */
class SettingsIntegrityTest {
    private val zone = ZoneId.of("Europe/Prague")

    @Test
    fun `settings route reaches every tab including diagnostics`() {
        assertEquals(SettingsTabs.DIAGNOSTICS, SettingsTabs.fromRoute("6"))
        assertEquals(SettingsTabs.FAMILY, SettingsTabs.fromRoute("5"))
        assertEquals(SettingsTabs.DIAGNOSTICS, SettingsTabs.fromRoute("42"))
        assertEquals(SettingsTabs.UNITS, SettingsTabs.fromRoute("-1"))
        assertEquals(SettingsTabs.UNITS, SettingsTabs.fromRoute("x"))
        assertEquals(SettingsTabs.UNITS, SettingsTabs.fromRoute(null))
    }

    @Test
    fun `key entered with an expiry date stays valid through that day and warns on its last day`() {
        val day = LocalDate.of(2026, 12, 20)
        val end = Status.keyExpiryEndOf(day, zone)
        assertEquals(day, Status.keyExpiryDate(end, zone))
        val lastMorning = day.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val onLastDay = assertNotNull(Status.keyExpiry(end, lastMorning))
        assertTrue(onLastDay.warn)
        assertTrue("24 hodin" in onLastDay.text, onLastDay.text)
        val dayAfter = day.plusDays(1).atTime(0, 1).atZone(zone).toInstant().toEpochMilli()
        assertTrue("vypršel" in assertNotNull(Status.keyExpiry(end, dayAfter)).text)
        val weekBefore = day.minusDays(7).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val early = assertNotNull(Status.keyExpiry(end, weekBefore))
        assertEquals("Klíč vyprší za 7 dní", early.text)
        assertEquals(false, early.warn)
    }
}
