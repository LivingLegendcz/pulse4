package app.pulse4.android

import java.io.File
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

/** Drobné texty musí jít přečíst: písmo aspoň 10 sp a tlumená barva s kontrastem aspoň 4,5 : 1 (WCAG AA). */
class ReadableSmallTextTest {
    private val ui = listOf(File("src/main/kotlin/app/pulse4/android/ui"), File("app/src/main/kotlin/app/pulse4/android/ui"))
        .first { it.isDirectory }

    @Test
    fun noFontBelowTenSp() {
        val size = Regex("""\bfontSize = (\d+(?:\.\d+)?)\.sp""")
        val offenders = ui.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                size.findAll(line).firstOrNull { it.groupValues[1].toDouble() < 10 }?.let { "${f.name}:${i + 1} ${it.value}" }
            }
        }.toList()
        assertTrue(offenders.isEmpty(), offenders.joinToString("\n"))
    }

    @Test
    fun mutedTextIsReadableOnAllCardBackgrounds() {
        val source = File(ui, "theme/Color.kt").readText()
        val muted = Regex("""val MutedText = Color\(0xFF([0-9A-F]{6})\)""").find(source)!!.groupValues[1]
        for (background in listOf("060A10", "0D1520", "162231", "1E293B")) {
            val contrast = (luminance(muted) + 0.05) / (luminance(background) + 0.05)
            assertTrue(contrast >= 4.5, "$muted na $background: $contrast")
        }
    }

    private fun luminance(hex: String): Double {
        val (r, g, b) = hex.chunked(2).map { it.toInt(16) / 255.0 }.map { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
}
