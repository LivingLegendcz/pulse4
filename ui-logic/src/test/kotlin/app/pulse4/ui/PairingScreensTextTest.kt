package app.pulse4.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The screens of the pairing round (pairing requests, request notifications, the QR scanner, the welcome steps) take
 * every text the user reads from string resources, and each of them has an English twin. A text written in Kotlin is
 * shown in Czech to everyone: the reminder of the "sharing" welcome step and the dialogs for a new circle and a
 * family link did that.
 */
class PairingScreensTextTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").exists() }

    private val czechLetter = Regex("[áčďéěíňóřšťúůýžÁČĎÉĚÍŇÓŘŠŤÚŮÝŽ]")
    private val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
    private val entry = Regex("""<(string|plurals) name="([^"]+)"[^>]*>(.*?)</\1>""", RegexOption.DOT_MATCHES_ALL)
    private val placeholder = Regex("""%(?:\d+\$)?[sd]""")

    private fun sources(): List<File> {
        val ui = File(root, "app/src/main/kotlin/app/pulse4/android/ui")
        val own = listOf(
            "PairingRequestsUi.kt", "PairingAddContactUi.kt", "PairingEntry.kt", "RequestNotificationsUi.kt",
            "ParentRequest.kt", "OnboardingWelcome.kt", "CircleDrafts.kt",
        ).map { File(ui, it) }
        val folders = listOf(File(ui, "qr"), File(root, "app/src/main/kotlin/app/pulse4/android/notify"))
        return own + folders.flatMap { dir -> dir.listFiles { f -> f.extension == "kt" }.orEmpty().sorted() }
    }

    /** Lines of [file] with a Czech text in a string literal; comments and KDoc are Czech on purpose. */
    private fun czechLiterals(file: File): List<String> = file.readLines().mapIndexedNotNull { index, line ->
        val code = line.trim().takeUnless { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }.orEmpty().substringBefore("//")
        val czech = literal.findAll(code).any { czechLetter.containsMatchIn(it.groupValues[1]) }
        "${file.name}:${index + 1}".takeIf { czech }
    }

    @Test
    fun `screens of the pairing round have no text written in Kotlin`() {
        val files = sources()
        assertTrue(files.size >= 12 && files.all { it.isFile }, "the list of screens is out of date: ${files.filterNot { it.isFile }}")

        val offenders = files.flatMap(::czechLiterals)

        assertEquals(emptyList(), offenders, "move these texts to strings_pairing.xml (Czech and English)")
    }

    private fun entries(path: String): Map<String, Pair<String, String>> =
        entry.findAll(File(root, path).readText()).associate { it.groupValues[2] to (it.groupValues[1] to it.groupValues[3]) }

    @Test
    fun `every text of the pairing round has an English twin with the same placeholders`() {
        val czech = entries("app/src/main/res/values/strings_pairing.xml")
        val english = entries("app/src/main/res/values-en/strings_pairing.xml")
        assertTrue(czech.size > 80, "strings_pairing.xml was not read: ${czech.size} entries")
        assertEquals(czech.keys, english.keys, "texts missing in one language")

        val different = czech.keys.filter { name ->
            val (kind, body) = czech.getValue(name)
            val (otherKind, otherBody) = english.getValue(name)
            // A plural has a different number of forms in each language; what one form takes must be the same.
            fun shape(text: String): List<String> {
                val used = placeholder.findAll(text).map { it.value }.toList()
                return (if (kind == "plurals") used.distinct() else used).sorted()
            }
            kind != otherKind || shape(body) != shape(otherBody)
        }

        assertEquals(emptyList(), different, "placeholders differ between Czech and English")
        // The steps of the welcome screen and the dialogs that used to be written in Kotlin.
        listOf("welcome_sharing_title", "welcome_sources_title", "family_request_sent", "group_create_and_open", "pairing_save_failed")
            .forEach { assertTrue(it in czech, "text '$it' is missing") }
    }
}
