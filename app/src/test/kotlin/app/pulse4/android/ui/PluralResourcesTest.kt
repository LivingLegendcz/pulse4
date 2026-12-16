package app.pulse4.android.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.w3c.dom.Element

/**
 * H2-09: počty v UI mají české tvary po číslovce. Kontroluje úplnost `<plurals>` (cs: one/few/many/other, en: one/other)
 * a hlídá, aby se do kódu nevrátil počet slepený s pevným tvarem („$n záznamů“).
 */
class PluralResourcesTest {
    private fun file(rel: String): File =
        listOf(File(rel), File("app/$rel")).firstOrNull { it.exists() } ?: error("cannot find $rel from ${File(".").absolutePath}")

    private fun plurals(rel: String): Map<String, Map<String, String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file(rel))
        val nodes = doc.getElementsByTagName("plurals")
        return (0 until nodes.length).associate { i ->
            val p = nodes.item(i) as Element
            val items = p.getElementsByTagName("item")
            p.getAttribute("name") to (0 until items.length).associate { j ->
                val it = items.item(j) as Element
                it.getAttribute("quantity") to it.textContent
            }
        }
    }

    @Test
    fun `czech and english plurals are complete and carry the count`() {
        val cs = plurals("src/main/res/values/strings_ui2.xml")
        val en = plurals("src/main/res/values-en/strings_ui2.xml")
        assertTrue(cs.isNotEmpty())
        assertEquals(cs.keys, en.keys, "Czech and English plurals differ")
        cs.forEach { (name, q) ->
            assertEquals(setOf("one", "few", "many", "other"), q.keys, "cs $name")
            q.values.forEach { assertEquals(1, Regex("%d").findAll(it).count(), "cs $name: $it") }
        }
        en.forEach { (name, q) ->
            assertEquals(setOf("one", "other"), q.keys, "en $name")
            q.values.forEach { assertEquals(1, Regex("%d").findAll(it).count(), "en $name: $it") }
        }
        assertEquals("%d záznamy", cs.getValue("ui2_records").getValue("few"))
        assertEquals("%d žádosti dětí čekají na schválení.", cs.getValue("ui2_child_requests_waiting").getValue("few"))
    }

    @Test
    fun `no count is glued to a fixed plural form in the app code`() {
        val glued = Regex(
            "\\$\\{?[A-Za-z_][A-Za-z0-9_.()]*\\}? (záznamů|aktivit|členů|sekcí|příjemců|kroků|změn|žádostí|bodů|metrik|oblastí|souborů|polí|úseků|úseky|dní|dny|aktivity|záznamy)\\b",
        )
        // Počty, které jsou konstanty ≥ 5 nebo po nichž stojí 2. pád množného čísla pro každé n ≥ 2.
        val allowed = listOf(
            "Readiness.MIN_BASELINE} dní",
            "Readiness.BASELINE_DAYS} dní",
            "Readiness.NEUTRAL_SCORE} bodů",
            "Všech \${garminAreas.size} oblastí OK",
            "selectedTypes.size > 1 -> \"Porovnání \${selectedTypes.size} metrik\"",
        )
        val offenders = file("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                val code = line.trim()
                if (code.startsWith("//") || code.startsWith("*")) return@mapIndexedNotNull null
                if (glued.containsMatchIn(line) && allowed.none { it in line }) "${f.name}:${i + 1}: $code" else null
            }
        }.toList()
        assertTrue(offenders.isEmpty(), "use <plurals> or CzechPlural:\n" + offenders.joinToString("\n"))
    }
}
