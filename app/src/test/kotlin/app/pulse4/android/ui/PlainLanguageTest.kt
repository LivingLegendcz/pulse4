package app.pulse4.android.ui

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
}
