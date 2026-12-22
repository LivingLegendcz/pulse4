package app.pulse4.android

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Nezletilý, který čeká na zástupce, nemá mít v aplikaci žádná data poskytovatelů. Když se stav brány nepodaří
 * přečíst, import se neprovede (oprava po revizi PR #49 pro workery). Totéž platí pro čtení Health Connect
 * v popředí, které přibylo v dávce 1 a běží vedle workeru.
 */
class GuardianGateFailClosedTest {
    private val gate = Regex("""isAppGatedForGuardian\(\)\s*}\s*\.getOrDefault\((true|false)\)""")

    private fun source(path: String): String? {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).firstOrNull { it.isDirectory } ?: return null
        return File(root, path).readText()
    }

    private fun defaults(text: String) = gate.findAll(text).map { it.groupValues[1] }.toList()

    @Test
    fun `imports of provider data stay closed when the guardian gate cannot be read`() {
        val importers = listOf(
            "app/pulse4/android/work/Workers.kt",
            "app/pulse4/android/work/HealthConnectManualSync.kt",
            "app/pulse4/android/di/GarminDirectService.kt",
            "app/pulse4/android/di/GarminUsbMtpService.kt",
        )
        for (path in importers) {
            val found = defaults(source(path) ?: return)
            assertTrue(found.isNotEmpty(), "$path no longer checks the guardian gate")
            assertTrue(found.all { it == "true" }, "$path: an unreadable guardian gate must stop the import, found $found")
        }
        val app = source("app/pulse4/android/Pulse4App.kt") ?: return
        val healthConnect = app.substringAfter("private fun syncHealthConnectInForeground()").substringBefore("private companion object")
        assertEquals(listOf("true"), defaults(healthConnect), "the Health Connect read on app open")
    }
}
