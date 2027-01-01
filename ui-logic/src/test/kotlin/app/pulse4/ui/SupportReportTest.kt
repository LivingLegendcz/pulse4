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
        assertEquals(
            listOf("váha (Garmin)", "váha (Withings)", "spánek (Withings)", "EKG (Withings)", "kroky a stres (Health Connect)", "nova.VEC"),
            listOf("WEIGHT", "withings.WEIGHT", "withings.sub.SLEEP", "withings.sub.ECG", "hc.STEPS_STRESS", "nova.VEC").map(SupportReport::areaLabel),
        )
        assertFalse("Údržba dat" in report, "no maintenance section without maintenance tasks")
    }

    @Test
    fun `abandoned maintenance is listed separately from finished maintenance`() {
        val maintenance = listOf(
            MaintenanceStatus("activity-cleanup", MaintenanceStatus.State.ABANDONED, failures = 3),
            MaintenanceStatus("index-rebuild", MaintenanceStatus.State.PENDING, failures = 1),
            MaintenanceStatus("old-step", MaintenanceStatus.State.DONE),
        )
        val report = SupportReport.build("0.2.15", 20, 36, now, emptyList(), emptyList(), maintenance)
        assertTrue("Údržba dat:" in report, report)
        assertTrue("- activity-cleanup: vzdáno, chyby: 3" in report, report)
        assertTrue("- index-rebuild: probíhá, chyby: 1" in report, report)
        assertTrue("- old-step: hotovo" in report, report)
        assertEquals(listOf("activity-cleanup"), SupportReport.abandoned(maintenance).map { it.task })
    }

    @Test
    fun `contacts on an older version and messages waiting for their update are counted without identities`() {
        val report = SupportReport.build(
            "0.2.16", 21, 36, now, emptyList(), emptyList(),
            protocol = ProtocolStatus(contacts = 4, announced = 2, legacy = 1, waitingForUpgrade = mapOf("circle.sharing" to 2, "circle.goal" to 1)),
        )
        assertTrue("- kontaktů 4: co jejich aplikace umí, oznámilo 2, na to má příliš starou verzi 1, bez odpovědi 1" in report, report)
        assertTrue("odejdou po její aktualizaci: 3 (circle.goal 1×, circle.sharing 2×)" in report, report)
    }

    @Test
    fun `crashes recorded on the phone are listed newest first and counted per build`() {
        val crashes = listOf(
            CrashRecord(now - 5 * hour, 20, "java.lang.IllegalStateException @ app.pulse4.android.di.ShareService.plan(Services.kt:10)"),
            CrashRecord(now - hour, 21, "java.lang.NullPointerException <- java.io.IOException\n@ app.pulse4.Foo.bar(Foo.kt:3)"),
        )
        val report = SupportReport.build("0.2.16", 21, 36, now, emptyList(), emptyList(), crashes = crashes)
        val newest = report.indexOf("build 21: java.lang.NullPointerException <- java.io.IOException @ app.pulse4.Foo.bar(Foo.kt:3)")
        val older = report.indexOf("build 20: java.lang.IllegalStateException")
        assertTrue(newest in 0 until older, report)
        assertEquals(1, SupportReport.crashesIn(21, crashes))
        assertTrue("- žádné" in SupportReport.build("0.2.16", 21, 36, now, emptyList(), emptyList(), crashes = emptyList()))
        assertFalse("Pády aplikace" in SupportReport.build("0.2.16", 21, 36, now, emptyList(), emptyList()))
    }
}
