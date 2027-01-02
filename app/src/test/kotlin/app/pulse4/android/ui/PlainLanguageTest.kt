package app.pulse4.android.ui

import app.pulse4.ui.TextBlocks
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Názvy v aplikaci mají být běžná slova. Test hlídá, aby se odborné výrazy nevrátily do textů pro uživatele. */
class PlainLanguageTest {
    private val jargon = Regex(
        "sovereign|telemetr|observato|kryptograf|cryptograph|geofenc|keystore|propagat|gateway|\\bP2P\\b|\\bE2EE\\b|" +
            "\\bmesh\\b|\\bgrant|snapshot|\\buz(el|lu|ly|lem|lů)\\b|\\bnodu?\\b|\\bnodes?\\b|biometri|CLOSE_ALL|\\bGATT\\b|otisk|fingerprint|key store|úložiště klíčů",
        RegexOption.IGNORE_CASE,
    )

    @Test
    fun resourceTextsUsePlainWordsInBothLanguages() {
        for (dir in listOf("values", "values-en")) {
            val files = File("src/main/res/$dir").listFiles { f -> f.name.startsWith("strings") }.orEmpty()
            assertTrue(files.isNotEmpty(), "no string files in $dir")
            val bad = files.flatMap { f ->
                Regex(">([^<>]+)</(?:string|item)>").findAll(f.readText()).map { it.groupValues[1] }.filter { jargon.containsMatchIn(it) }
            }
            assertEquals(emptyList(), bad, dir)
        }
    }

    /** Delší vysvětlení patří rozdělit na odstavce, body nebo oddíly (zápis viz [TextBlocks]), ne psát jako jeden blok. */
    @Test
    fun longTextsAreSplitIntoReadableBlocks() {
        val whole = Regex("_find$|^play_diag_consent_note$|^ui_mapove_dlazdice_|^suunto_pairing_steps$")
        for (dir in listOf("values", "values-en")) {
            val bad = File("src/main/res/$dir").listFiles { f -> f.name.startsWith("strings") }.orEmpty().flatMap { f ->
                Regex("<string name=\"(\\w+)\"[^>]*>([^<]+)</string>").findAll(f.readText())
                    .filterNot { whole.containsMatchIn(it.groupValues[1]) }
                    .filter { m -> TextBlocks.split(m.groupValues[2].replace("\\n", "\n")).any { it.text.length > TextBlocks.READABLE } }
                    .map { "${f.name}: ${it.groupValues[1]}" }
            }
            assertEquals(emptyList(), bad, dir)
        }
    }

    @Test
    fun czechTextsWrittenInScreensUsePlainWords() {
        val czech = Regex("[ěščřžýáíéúůťďňĚŠČŘŽÝÁÍÉÚŮŤĎŇ]")
        val literal = Regex("\"(?:[^\"\\\\]|\\\\.)*\"")
        val template = Regex("\\$\\{[^}]*(?:}|$)|\\$\\w+")
        val bad = File("src/main/kotlin/app/pulse4/android/ui").walk().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/") }
                .flatMap { line -> literal.findAll(line).map { it.value.replace(template, "") } }
                .filter { czech.containsMatchIn(it) && jargon.containsMatchIn(it) }
                .map { "${f.name}: $it" }
        }.toList()
        assertEquals(emptyList(), bad)
    }

    /**
     * Anglická verze nemá obsahovat češtinu. Český text v kódu proto patří do `tr("česky", "anglicky")` (nebo do
     * tvarů po číslovce) a anglická strana nesmí mít českou diakritiku. Mimo zůstávají záznamy pro vývojáře.
     */
    @Test
    fun czechTextsInCodeHaveAnEnglishSide() {
        val sources = File("..").listFiles { m -> File(m, "src/main/kotlin").isDirectory }.orEmpty()
            .flatMap { m -> File(m, "src/main/kotlin").walk().filter { it.extension == "kt" && it.name !in DEVELOPER_FILES } }
        assertTrue(sources.size > 300, "only ${sources.size} sources found")
        val bad = sources.flatMap { f -> CzechLiterals(f.readText()).untranslated().filter { t -> SEARCHED_WORDS.none { it in t } }.map { "${f.name}:$it" } }
        assertTrue(bad.isEmpty(), "write these texts as tr(\"česky\", \"English\"):\n" + bad.joinToString("\n"))
    }

    @Test
    fun theScannerFindsAForgottenText() {
        fun lines(code: String) = CzechLiterals(code).untranslated().size
        assertEquals(1, lines("""Text("Spánek")"""))
        assertEquals(0, lines("""Text(tr("Spánek ${'$'}{if (a) "é" else ""}", "Sleep")) // "Spánek" """))
        assertEquals(1, lines("""Text(tr("Spánek", "Spánek"))"""))
        assertEquals(1, lines("""Text(tr("Noc", "Night") + "${'$'}{f(1)} měření")"""))
        assertEquals(0, lines("""PLog.w(TAG) { "Selhání ${'$'}x" }; word(n, "měření", "měření", "měření", "one", "many")"""))
    }

    private companion object {
        /** Zprávy a nástroje pro vývojáře, důvody v kódu a hledaná česká slova; uživatel je v aplikaci nečte. */
        val DEVELOPER_FILES = setOf(
            "BackupContent.kt", "DiagnosticsService.kt", "Capture.kt", "DiagnosticBundle.kt", "BundlePrivacy.kt", "FakeGarminWatch.kt",
            "SharedLinkListener.kt", "Journeys.kt", "ReticulumBridge.kt", "TextFit.kt", "MsgPack.kt",
            // Poznámky ve sdílených datech: nikde se neukazují a s jazykem telefonu by se měnil otisk obsahu.
            "ActivityShare.kt",
        )

        /** Slova, podle kterých aplikace poznává cizí texty (názvy aktivit, odpovědi serveru). */
        val SEARCHED_WORDS = listOf("\"dých\"", "\"protaž\"", "\"strečink\"", "\"příliš mnoho pokusů\"")
    }
}

/** Projde zdrojový kód a najde české řetězce, které nejsou českou stranou překladu ani záznamem pro vývojáře. */
private class CzechLiterals(private val code: String) {
    private val found = mutableListOf<String>()

    /** Otevřené závorky: jméno volání a pořadí argumentu, ve kterém se čtení právě nachází. */
    private class Call(val name: String, var argument: Int = 0)

    private val calls = ArrayDeque<Call>()

    fun untranslated(): List<String> {
        read(0, false)
        return found
    }

    private fun read(from: Int, inTemplate: Boolean): Int {
        var i = from
        val depth = calls.size
        while (i < code.length) {
            when {
                code.startsWith("//", i) -> i = code.indexOf('\n', i).let { if (it < 0) code.length else it }
                code.startsWith("/*", i) -> i = code.indexOf("*/", i) + 2
                code[i] == '\'' -> i = CHAR.matchAt(code, i)?.range?.last?.plus(1) ?: (i + 1)
                code[i] == '"' -> i = literal(i)
                code[i] in "([{" -> {
                    calls.addLast(Call(nameBefore(i)))
                    i++
                }
                code[i] in ")]}" -> {
                    if (inTemplate && calls.size == depth) return i + 1
                    calls.removeLastOrNull()
                    i++
                }
                else -> {
                    if (code[i] == ',') calls.lastOrNull()?.let { it.argument++ }
                    i++
                }
            }
        }
        return i
    }

    private fun nameBefore(at: Int): String {
        val before = code.substring(maxOf(0, at - NAME_WINDOW), at)
        return CALL.find(before)?.groupValues?.get(1).orEmpty()
    }

    private fun literal(from: Int): Int {
        val quote = if (code.startsWith("\"\"\"", from)) "\"\"\"" else "\""
        val text = StringBuilder()
        var i = from + quote.length
        while (!code.startsWith(quote, i)) {
            when {
                code[i] == '\\' && quote.length == 1 -> i += 2
                code.startsWith("\${", i) -> i = read(i + 2, true)
                else -> text.append(code[i++])
            }
        }
        if (CZECH.containsMatchIn(text) && !allowed()) found += "${code.substring(0, from).count { it == '\n' } + 1} \"$text\""
        while (code.startsWith("$quote\"", i)) i++
        return i + quote.length
    }

    private fun allowed(): Boolean = calls.any { c ->
        when (c.name.substringAfterLast('.')) {
            "tr", "Tr" -> c.argument == 0
            "word", "count" -> c.argument <= CZECH_FORMS
            in DEVELOPER_CALLS -> true
            else -> LOG.containsMatchIn(c.name)
        }
    }

    private companion object {
        const val NAME_WINDOW = 200
        const val CZECH_FORMS = 3
        val CZECH = Regex("[ěščřžýáíéúůťďňĚŠČŘŽÝÁÍÉÚŮŤĎŇ]")
        val CHAR = Regex("""'(\\u[0-9a-fA-F]{4}|\\.|[^'\\])'""")

        /** `volání(`, `volání(…) {` i `volání {`. */
        val CALL = Regex("""([\w.]+)\s*(?:\([^(){}]*\)\s*)?$""")
        val LOG = Regex("""Log\.\w+$""")
        val DEVELOPER_CALLS = setOf("note", "require", "check", "contains", "Suppress", "Deprecated")
    }
}
