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
    fun `routes reach every page and numbers from older notifications still work`() {
        for (page in SettingsPage.entries) assertEquals(page, SettingsPage.fromRoute(page.route.removePrefix("settings/")))
        assertEquals(SettingsPage.FAMILY, SettingsPage.fromRoute("5"))
        assertEquals(SettingsPage.DIAGNOSTICS, SettingsPage.fromRoute("6"))
        for (unknown in listOf("42", "-1", "x", null)) assertEquals(SettingsPage.OVERVIEW, SettingsPage.fromRoute(unknown))
    }

    @Test
    fun `every page but the overview is listed in one group and diagnostics only with experimental tools`() {
        val all = SettingsGroup.entries.flatMap { SettingsPage.of(it, diagnosticsShown = true) }
        assertEquals(SettingsPage.entries.toSet() - SettingsPage.OVERVIEW, all.toSet())
        assertEquals(all.size, all.toSet().size)
        val sources = SettingsPage.of(SettingsGroup.SOURCES, diagnosticsShown = false)
        assertEquals(listOf(SettingsPage.GARMIN, SettingsPage.WITHINGS, SettingsPage.HEALTH_CONNECT, SettingsPage.WEIGHT), sources)
        val plain = SettingsGroup.entries.flatMap { SettingsPage.of(it, diagnosticsShown = false) }
        assertEquals(all - SettingsPage.DIAGNOSTICS, plain)
    }

    @Test
    fun `back leads to the overview only from a page opened there`() {
        val overview = SettingsPlace.opened(SettingsPage.OVERVIEW)
        assertEquals(false, overview.backGoesToOverview(diagnosticsShown = true))
        assertTrue(SettingsPlace(SettingsPage.GARMIN, direct = false).backGoesToOverview(diagnosticsShown = false))
        // Opened from a notification: back returns to where the user came from.
        assertEquals(false, SettingsPlace.opened(SettingsPage.FAMILY).backGoesToOverview(diagnosticsShown = false))
        // Hidden diagnostics shows the overview, so Settings must not swallow the system "back".
        assertEquals(false, SettingsPlace(SettingsPage.DIAGNOSTICS, direct = true).backGoesToOverview(diagnosticsShown = false))
        assertEquals(false, SettingsPlace(SettingsPage.DIAGNOSTICS, direct = false).backGoesToOverview(diagnosticsShown = false))
    }

    @Test
    fun `search ignores diacritics and needs every word`() {
        val items = mapOf(SettingsPage.BACKUP to listOf("Záloha a smazání dat"), SettingsPage.DISPLAY to listOf("Jednotky", "Tmavý režim"))
        assertEquals(listOf(SettingsPage.BACKUP), SettingsSearch.find("zaloha", items).map { it.page })
        assertEquals(listOf(SettingsPage.DISPLAY), SettingsSearch.find("REZIM tmavy", items).map { it.page })
        assertEquals(emptyList(), SettingsSearch.find("zaloha tmavy", items))
        assertEquals(emptyList(), SettingsSearch.find("  ", items))
    }

    @Test
    fun `the source status puts what needs the user first`() {
        fun of(connected: Boolean = true, expired: Boolean = false, errors: List<String> = emptyList(), last: Long? = 1L) = SourceHealth.of(connected, expired, errors, last)
        assertEquals(SourceHealth.OFF, of(connected = false, last = null))
        assertEquals(SourceHealth.SIGN_IN_AGAIN, of(expired = true, errors = listOf("Network")))
        assertEquals(SourceHealth.FAILED, of(errors = listOf("Network", "Forbidden")))
        assertEquals(SourceHealth.FAILED, of(errors = listOf("Partial:STEPS=Network,STRESS=Forbidden")))
        assertEquals(SourceHealth.FAILED, of(errors = listOf("Network"), last = null), "bez jediného úspěchu nejde o krátký výpadek")
        assertEquals(SourceHealth.OFFLINE, of(errors = listOf("Network", "Partial:STEPS=Network")))
        assertEquals(SourceHealth.WAITING, of(last = null))
        assertEquals(SourceHealth.OK, of())
        assertEquals(setOf(SourceHealth.SIGN_IN_AGAIN, SourceHealth.FAILED), SourceHealth.entries.filter { it.needsAttention }.toSet())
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
