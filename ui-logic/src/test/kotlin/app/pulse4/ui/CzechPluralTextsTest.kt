package app.pulse4.ui

import app.pulse4.domain.AppLanguage
import app.pulse4.domain.Tr
import app.pulse4.provider.AreaResult
import app.pulse4.provider.ProviderError
import app.pulse4.provider.RetryAction
import app.pulse4.provider.SyncArea
import app.pulse4.sharing.Field
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** H2-09: české tvary po číslovce v textech modulu ui-logic (platnost klíče, souhrn synchronizace, interval). */
class CzechPluralTextsTest {
    private val nowMs = 1_800_000_000_000L
    private val dayMs = 86_400_000L
    private val fmt = Fmt(ZoneId.of("Europe/Prague"))

    @Test
    fun `plural forms follow the Czech one few other rule`() {
        assertEquals("1 den", CzechPlural.days(1))
        assertEquals("2 dny", CzechPlural.days(2))
        assertEquals("4 dny", CzechPlural.days(4))
        assertEquals("5 dní", CzechPlural.days(5))
        assertEquals("0 dní", CzechPlural.days(0))
        assertEquals("22 dní", CzechPlural.days(22))
        assertEquals("3 záznamy", CzechPlural.records(3))
        assertEquals("1 oblast", CzechPlural.areas(1))
        assertEquals("7 oblastí", CzechPlural.areas(7))
        assertEquals("2 body", CzechPlural.points(2))
        assertEquals("3 úseky", CzechPlural.legs(3))
        assertEquals("5 úseků", CzechPlural.legs(5))
        assertEquals("1 soubor", CzechPlural.files(1))
        assertEquals("4 aktivity", CzechPlural.activities(4))
        assertEquals("1 soubor selhal", CzechPlural.filesFailed(1))
        assertEquals("3 soubory selhaly", CzechPlural.filesFailed(3))
        assertEquals("6 souborů nerozpoznáno", CzechPlural.filesUnrecognized(6))
    }

    // Port of tests-ref ReviewUiFlowsTest (H2-09).
    @Test
    fun `key expiry uses Czech plural forms`() {
        val two = assertNotNull(Status.keyExpiry(nowMs + 2 * dayMs + 3_600_000L, nowMs)).text
        val four = assertNotNull(Status.keyExpiry(nowMs + 4 * dayMs + 3_600_000L, nowMs)).text
        val five = assertNotNull(Status.keyExpiry(nowMs + 5 * dayMs + 3_600_000L, nowMs)).text
        val one = assertNotNull(Status.keyExpiry(nowMs + 1 * dayMs + 3_600_000L, nowMs)).text
        assertTrue("za 5 dní" in five, five)
        assertTrue("za 2 dny" in two, "expected 'za 2 dny', got: $two")
        assertTrue("za 4 dny" in four, "expected 'za 4 dny', got: $four")
        assertTrue("za 1 den" in one, "expected 'za 1 den', got: $one")
    }

    @Test
    fun `key expiring later today does not say za 0 dni`() {
        val text = assertNotNull(Status.keyExpiry(nowMs + 3_600_000L, nowMs))
        assertFalse("za 0 dní" in text.text, "expected 'dnes' or similar, got: ${text.text}")
        assertTrue("24 hodin" in text.text, text.text)
        assertTrue(text.warn)
    }

    @Test
    fun `garmin summary reports deferred and skipped areas instead of an empty failure`() {
        val until = nowMs + 3_600_000L
        val text = GarminSyncSummary.summarize(
            mapOf(SyncArea.SLEEP to AreaResult.Deferred(until), SyncArea.HRV to AreaResult.Skipped),
            fmt,
        )
        assertFalse("selhala" in text, text)
        assertFalse("()" in text, text)
        assertTrue("spánek (další pokus ${fmt.time(until)})" in text, text)
        assertTrue("Čeká na dřívější odklad: HRV" in text, text)
    }

    @Test
    fun `garmin summary counts areas and records with plural forms`() {
        val all = GarminSyncSummary.summarize(
            mapOf(SyncArea.SLEEP to AreaResult.Success(1), SyncArea.HRV to AreaResult.Success(2)),
            fmt,
        )
        assertEquals("Garmin synchronizován (2 oblasti, uloženy 3 záznamy).", all)
        val partial = GarminSyncSummary.summarize(
            mapOf(
                SyncArea.SLEEP to AreaResult.Success(1),
                SyncArea.HRV to AreaResult.Deferred(nowMs),
                SyncArea.WEIGHT to AreaResult.Failed(ProviderError.Network("timeout")),
                SyncArea.ACTIVITIES to AreaResult.NeedsUser(RetryAction.NeedNewApiKey),
                SyncArea.HEART_RATE to AreaResult.Success(4),
            ),
            fmt,
        )
        assertTrue(partial.startsWith("Garmin částečně synchronizován (2/5 oblastí, uloženo 5 záznamů)."), partial)
        assertTrue("Chyby: váha: " in partial, partial)
        assertTrue("aktivity: Je potřeba nový klíč" in partial, partial)
        assertFalse("Zkontrolujte klíč" in partial, partial)
        val failed = GarminSyncSummary.summarize(mapOf(SyncArea.WEIGHT to AreaResult.Failed(ProviderError.Network("timeout"))), fmt)
        assertTrue(failed.startsWith("Synchronizace Garmin selhala. Chyby: váha: "), failed)
        assertTrue(failed.endsWith("Zkontrolujte klíč nebo přihlášení."), failed)
        assertEquals("Synchronizace již probíhá.", GarminSyncSummary.summarize(null, fmt))
    }

    @Test
    fun `sync interval sentence agrees with the number`() {
        assertEquals("každých 15 min", SyncSchedule.every(15))
        assertEquals("každou hodinu", SyncSchedule.every(60))
        assertEquals("každé 3 h", SyncSchedule.every(180))
        assertEquals("každých 6 h", SyncSchedule.every(360))
        assertEquals("každých 90 min", SyncSchedule.every(90))
        assertEquals("Vypnuto", SyncSchedule.every(SyncSchedule.OFF))
    }

    @Test
    fun `download result and series size use plural forms`() {
        assertEquals("Stažen 1 záznam", Labels.result(AreaResult.Success(1)))
        assertEquals("Staženy 2 záznamy", Labels.result(AreaResult.Success(2)))
        assertEquals("Staženo 0 záznamů", Labels.result(AreaResult.Success(0)))
    }

    @Test
    fun `English texts from code use English forms and unambiguous dates`() {
        assertEquals("Vše", twoLanguages())
        AppLanguage.english = true
        try {
            assertEquals("1 day", CzechPlural.days(1))
            assertEquals("2 days", CzechPlural.days(2))
            assertEquals("5 files failed", CzechPlural.filesFailed(5))
            assertEquals("every hour", SyncSchedule.every(60))
            assertEquals("every 3 h", SyncSchedule.every(180))
            assertEquals("Sleep: duration", Labels.field.getValue(Field.SLEEP_DURATION))
            assertEquals("OpenStreetMap (Classic)", MapProvider.OSM_STANDARD.title)
            assertEquals("19 Mar 2020", Fmt(ZoneId.of("Europe/Prague")).date("2020-03-19"))
            assertEquals("All", twoLanguages())
        } finally {
            AppLanguage.english = false
        }
    }

    /** Položka enumu vzniká jen jednou, jazyk si ale vybírá při každém čtení. */
    private val twoLanguages = Tr("Vše", "All")
}
