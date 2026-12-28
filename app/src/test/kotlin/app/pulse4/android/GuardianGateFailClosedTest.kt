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
            "app/pulse4/android/di/GarminWatchListener.kt",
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

    /**
     * Po sloučení dávky 2 s main: na main zůstávaly tři brány v Pulse4App (obnova relací po startu, dohnání importů
     * při otevření aplikace, obnova relace Withings v popředí) při chybě čtení otevřené, dávka 2 je zavřela a přidala
     * vlastní úlohu pro Health Connect. Žádné místo v aplikaci, které se brány ptá, nesmí při chybě pustit práci dál,
     * ani to, které teprve přibude.
     */
    @Test
    fun `no reader of the guardian gate lets provider work through when the gate cannot be read`() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val readers = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to defaults(it.readText()) }
            .filterValues { it.isNotEmpty() }
        assertEquals(emptyMap(), readers.filterValues { "false" in it }, "an unreadable guardian gate must stop the work")
        // Start-up keepalive of provider sessions, catch-up of imports, Withings session renewal, Health Connect.
        assertEquals(List(4) { "true" }, readers["app/pulse4/android/Pulse4App.kt"], "the gates of the app's own foreground work")
        // The three import workers: network imports, Health Connect, the watch over Bluetooth.
        assertEquals(List(3) { "true" }, readers["app/pulse4/android/work/Workers.kt"], "the gates of the background workers")
        // Every place that asks the gate does it in the guarded form counted above (the service itself answers
        // "gated" when the age state cannot be read, see AgeGateFailClosedTest).
        val calls = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .sumOf { Regex("""\.isAppGatedForGuardian\(\)""").findAll(it.readText()).count() }
        assertEquals(readers.values.sumOf { it.size }, calls, "a new call of the guardian gate does not say what happens when it cannot be read")
    }
}
