package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SupportReportTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    @Test
    fun `report lists the last error of each sync area and the process exits`() {
        val report = SupportReport.build(
            versionName = "0.2.15",
            versionCode = 20,
            sdk = 36,
            nowMs = now,
            areas = listOf(
                AreaSyncStatus("WEIGHT", now - 30 * hour, now - 2 * hour, "Unauthorized"),
                AreaSyncStatus("SLEEP", now - hour / 2, now - hour / 2, null),
            ),
            exits = listOf(ProcessExit("CRASH", now - 5 * hour, "java.lang.IllegalStateException")),
        )
        assertTrue("Pulse4 0.2.15 (build 20), Android SDK 36" in report)
        assertTrue("- WEIGHT: úspěch před 30 h, pokus před 2 h, chyba: Unauthorized" in report, report)
        assertTrue("- SLEEP: úspěch před méně než hodinou" in report, report)
        assertTrue("CRASH (java.lang.IllegalStateException)" in report, report)
    }

    @Test
    fun `error text is stripped of addresses and token-like strings and shortened`() {
        val raw = "login failed for jan.novak@example.com at https://account.example.com/x?session=abc token=AbCdEf0123456789AbCdEf0123456789 " + "x ".repeat(200)
        val redacted = SupportReport.redact(raw).orEmpty()
        assertFalse("jan.novak" in redacted)
        assertFalse("account.example.com" in redacted)
        assertFalse("AbCdEf0123456789" in redacted)
        assertTrue(redacted.length <= 120)
        assertNull(SupportReport.redact("  "))
    }

    @Test
    fun `an empty state still gives a readable report and only failing areas are flagged`() {
        val report = SupportReport.build("0.2.15", 20, 36, now, emptyList(), emptyList())
        assertTrue("zatím žádný záznam" in report)
        assertTrue("žádné v evidenci systému" in report)
        val areas = listOf(AreaSyncStatus("A", null, null, "Network"), AreaSyncStatus("B", now, now, null), AreaSyncStatus("C", null, null, " "))
        assertEquals(listOf("A"), SupportReport.failing(areas).map { it.area })
    }
}
