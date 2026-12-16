package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Regrese ke zbytku dávky 2: Body Battery se ukládá i sdílí jako denní maximum (integrace 2e7f23a). Žádný popisek
 * v aplikaci, zdrojích textů ani v dokumentech zásad ho nesmí nazývat poslední nebo aktuální hodnotou.
 */
class BodyBatteryWordingTest {
    private fun dir(rel: String): File? = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isDirectory }

    private val wrongWording = listOf(
        "poslední hodnota", "posledni hodnota", "aktuální stav energie", "last value", "latest value", "current energy",
    )

    @Test
    fun noBodyBatteryLabelCallsTheDayValueLastOrCurrent() {
        val roots = listOfNotNull(dir("src/main/kotlin"), dir("src/main/res"), dir("docs"))
        assertTrue(roots.size == 3, "sources, resources and docs must all be scanned: $roots")
        val files = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "md") }.toList()
        }
        val offending = files.flatMap { f ->
            f.readLines().withIndex()
                .filter { (_, line) ->
                    val l = line.lowercase()
                    ("body battery" in l || "bb_last" in l || "body_battery" in l) && wrongWording.any { it in l }
                }
                .map { (i, line) -> "${f.path}:${i + 1}: ${line.trim()}" }
        }
        assertTrue(offending.isEmpty(), "Body Battery is the day maximum, not the last value:\n" + offending.joinToString("\n"))
    }
}
