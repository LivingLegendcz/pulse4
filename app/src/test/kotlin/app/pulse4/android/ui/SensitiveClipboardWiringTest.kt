package app.pulse4.android.ui

import app.pulse4.ui.SensitiveClipExpiry
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Šestý bezpečnostní audit, nález 14: citlivý text ve schránce má lhůtu. Rozhodování samo zkouší
 * `SensitiveClipExpiryTest` v modulu ui-logic; tady se hlídá zapojení do Androidu, které v JVM testu spustit nejde.
 */
class SensitiveClipboardWiringTest {
    private fun file(rel: String): File =
        listOf(File(rel), File("app/$rel")).firstOrNull { it.exists() } ?: error("cannot find $rel from ${File(".").absolutePath}")

    private fun source(rel: String): String = file("src/main/kotlin/app/pulse4/android/$rel").readText()

    private val helper = source("ui/SensitiveClipboard.kt")

    private fun mainSources(): List<File> =
        file("src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun everySensitiveCopyStartsTheDeadlineAndTheBackupJob() {
        val copy = helper.substringAfter("fun copySensitiveToClipboard(").substringBefore("\n}\n")
        val set = copy.indexOf("cm.setPrimaryClip(clip)")
        val arm = copy.indexOf("if (copied) runCatchingCancellable { SensitiveClipboardGuard.arm(")
        assertTrue(set >= 0 && arm > set, "the deadline starts only after the text really is in the clipboard")
        assertTrue("putString(SensitiveClipboardGuard.EXTRA_MARKER, marker)" in copy, "the clip carries the marker it is recognised by")
        assertTrue("putBoolean(key, true)" in copy, "the clip stays marked as sensitive (audit L9)")

        val armBody = helper.substringAfter("fun arm(appContext: Context, marker: String)").substringBefore("\n    }\n")
        assertTrue("current.expiry.onCopied(marker, markerReadable)" in armBody)
        assertTrue("OneTimeWorkRequestBuilder<SensitiveClipboardClearWorker>()" in armBody)
        assertTrue(".setInitialDelay(SensitiveClipExpiry.LIFETIME_MS, TimeUnit.MILLISECONDS)" in armBody)
        assertTrue("enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)" in armBody)

        val worker = source("work/SensitiveClipboardClearWorker.kt")
        assertTrue("SensitiveClipboardGuard.expireFromBackup(applicationContext, inputData)" in worker)
        assertTrue("clipboardManager.clearPrimaryClip()" in helper)
        // A handled copy cancels the job, so a later process can never wipe what the user copied afterwards.
        assertTrue("WorkManager.getInstance(appContext).cancelUniqueWork(WORK_NAME)" in helper.substringAfter("private fun settled()"))
    }

    @Test
    fun theAppNeverReadsClipboardContent() {
        // Ownership is decided from the clip description. Reading the content would touch other apps' text
        // and Android 12+ would tell the user that Pulse4 pasted from the clipboard.
        val contentRead = Regex("""\.primaryClip\b(?!Description)|getPrimaryClip\s*\(|[cC]lipboard\w*\.getText\s*\(|[cC]lipboard\w*\.getClip\s*\(""")
        val offenders = mainSources().filter { contentRead.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList(), offenders)
        assertTrue("clipboardManager.primaryClipDescription" in helper)
    }

    @Test
    fun secretsAreCopiedOnlyThroughTheHelperAndTheUserIsTold() {
        val groups = source("ui/GroupsScreen.kt")
        assertTrue(
            """sensitiveCopyMessage(ctx, R.string.ui2_pairing_code_copied, copySensitiveToClipboard(ctx, tr("Pulse4 párovací kód", "Pulse4 pairing code"), text))""" in groups,
            "the pairing code goes through the sensitive helper and the message says it will disappear",
        )
        val withings = source("ui/WithingsWebLoginDialog.kt")
        assertTrue("""copySensitiveToClipboard(ctx, tr("Diagnostika Withings", "Withings diagnostics"), text)""" in withings)
        assertTrue("if (copied) {\n                    Text(sensitiveClipLifetimeNote(ctx)" in withings)
        // The raw system clipboard is used by two helpers only: the sensitive one, and the one for text that is not a
        // secret and therefore gets no deadline (app version, own address, address of a public node).
        val rawUsers = mainSources().filter { "setPrimaryClip(" in it.readText() }.map { it.name }.sorted()
        assertEquals(listOf("PlainClipboard.kt", "SensitiveClipboard.kt"), rawUsers)
        // A new caller of the plain helper is a decision that its text is not a secret, so the known ones are listed.
        val plainCalls = mainSources().filter { it.name != "PlainClipboard.kt" }
            .associate { it.name to Regex("""\bcopyPlainText\(""").findAll(it.readText()).count() }
            .filterValues { it > 0 }
        assertEquals(mapOf("RnsOnboardingSheet.kt" to 1, "SettingsConnectionParts.kt" to 1, "SettingsGeneralUi.kt" to 1), plainCalls)
        assertFalse("copyPlainText(" in groups, "the pairing dialog never uses the helper without a deadline")
        assertFalse("copyPlainText(" in withings)
    }

    @Test
    fun theTextShownToTheUserNamesTheRealLifetime() {
        assertTrue(
            "R.plurals.ui2_clipboard_auto_clear,\n    SensitiveClipExpiry.LIFETIME_MINUTES,\n    SensitiveClipExpiry.LIFETIME_MINUTES," in helper,
            "the number of minutes in the text comes from the same constant as the timer",
        )
        assertEquals(SensitiveClipExpiry.LIFETIME_MINUTES * 60_000L, SensitiveClipExpiry.LIFETIME_MS)
        for (values in listOf("values", "values-en")) {
            val xml = file("src/main/res/$values/strings_ui2.xml").readText()
            val plural = xml.substringAfter("<plurals name=\"ui2_clipboard_auto_clear\">").substringBefore("</plurals>")
            val items = Regex("""<item quantity="(\w+)">([^<]*)</item>""").findAll(plural).toList()
            assertTrue(items.isNotEmpty(), values)
            items.forEach { assertTrue("%d" in it.groupValues[2], "$values ${it.groupValues[1]}") }
            assertFalse("ui2_pairing_code_copied\"></string>" in xml)
        }
    }

    /** The clearing job is work the app does without an open window, so the document that lists such work names it. */
    @Test
    fun backgroundWorkDocumentListsTheClipboardJob() {
        val doc = listOf(File("../docs/BACKGROUND_WORK.md"), File("docs/BACKGROUND_WORK.md")).first { it.exists() }.readText()
        val row = assertNotNull(
            doc.lines().singleOrNull { "`SensitiveClipboardClearWorker`" in it },
            "one row of the table names the backup job",
        )
        assertTrue("`SensitiveClipboardGuard`" in row)
        assertTrue("po ${SensitiveClipExpiry.LIFETIME_MINUTES} minutách" in row, "the row gives the real lifetime")
    }
}
