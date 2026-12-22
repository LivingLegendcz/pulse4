package app.pulse4.android.ui

import app.pulse4.analytics.PersonalBand
import app.pulse4.analytics.Readiness
import app.pulse4.android.R
import app.pulse4.backup.BackupCodec
import app.pulse4.physio.MorningHrvTrend
import app.pulse4.provider.SyncArea
import app.pulse4.withings.WithingsSyncOutcome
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

    /** Všechny `<plurals>` ze všech souborů strings*.xml ve složce (strings_ui2.xml, strings_withings.xml, ...). */
    private fun allPlurals(values: String): Map<String, Map<String, String>> =
        file("src/main/res/$values").listFiles().orEmpty()
            .filter { it.name.startsWith("strings") && it.extension == "xml" }
            .sortedBy { it.name }
            .fold(emptyMap()) { acc, f -> acc + plurals("src/main/res/$values/${f.name}") }

    @Test
    fun `czech and english plurals are complete and carry the count`() {
        val cs = allPlurals("values")
        val en = allPlurals("values-en")
        assertTrue(cs.keys.containsAll(setOf("ui2_records", "withings_sync_imported", "withings_sync_imported_partial")), "${cs.keys}")
        assertEquals(cs.keys, en.keys, "Czech and English plurals differ")
        val count = Regex("""%(\d+\$)?d""")
        // „X z Y kontaktů“: tvar řídí druhé číslo (celek), první je kolik z něj; takové texty nesou čísla dvě.
        val partOfWhole = setOf("identity_rotation_progress")
        // Text vyjmenuje položky místo počtu („na původním dni (12. 3.)“ / „na původních dnech (12. 3., 14. 3.)“,
        // „Jana ještě není spárována“ / „Jana a Petr ještě nejsou spárováni“): počet řídí jen tvar slov a v textu není,
        // zato text nese výčet (zde uvedený argument).
        val listedInstead = mapOf("plans_garmin_left_on_old_days" to "%1\$s", "circles_share_skips_unpaired" to "%2\$s")
        assertTrue(cs.keys.containsAll(partOfWhole + listedInstead.keys), "a plural listed as an exception no longer exists")
        fun numbers(name: String) = when (name) {
            in partOfWhole -> 2
            in listedInstead -> 0
            else -> 1
        }
        listedInstead.forEach { (name, list) ->
            (cs.getValue(name).values + en.getValue(name).values).forEach { assertTrue(list in it, "$name lists its items: $it") }
        }
        cs.forEach { (name, q) ->
            assertEquals(setOf("one", "few", "many", "other"), q.keys, "cs $name")
            q.values.forEach { assertEquals(numbers(name), count.findAll(it).count(), "cs $name: $it") }
        }
        en.forEach { (name, q) ->
            assertEquals(setOf("one", "other"), q.keys, "en $name")
            q.values.forEach { assertEquals(numbers(name), count.findAll(it).count(), "en $name: $it") }
        }
        assertEquals("%d záznamy", cs.getValue("ui2_records").getValue("few"))
        assertEquals("%d žádosti dětí čekají na schválení.", cs.getValue("ui2_child_requests_waiting").getValue("few"))
    }

    @Test
    fun `no count is glued to a fixed plural form in the app code`() {
        val glued = Regex(
            """\$\{?[A-Za-z_][A-Za-z0-9_.()]*\}? (záznamů|aktivit|členů|sekcí|příjemců|kroků|změn|žádostí|bodů|metrik|oblastí|souborů|polí|úseků|úseky|dní|dny|aktivity|záznamy)\b""",
        )
        // Počty, které jsou konstanty ≥ 5 nebo po nichž stojí 2. pád množného čísla pro každé n ≥ 2.
        val allowed = listOf(
            "Readiness.MIN_BASELINE} dní",
            "Readiness.BASELINE_DAYS} dní",
            "Readiness.NEUTRAL_SCORE} bodů",
            "Všech \${garminAreas.size} oblastí OK",
            "selectedTypes.size > 1 -> \"Porovnání \${selectedTypes.size} metrik\"",
        )
        // Příčestí před počtem se shoduje s číslovkou („Odesláno 1 / 5 vážení“, ale „Odeslána 2 vážení“).
        val participle = Regex(
            """\b(Staženo|Odesláno|Uloženo|Načteno|Smazáno|Přeskočeno|Nalezeno|Přidáno|Odebráno|Exportováno|Odstraněno|Přijato|Nahráno) \$\{?[A-Za-z_][A-Za-z0-9_.()]*\}? \p{Ll}""",
        )
        val offenders = file("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                val code = line.trim()
                if (code.startsWith("//") || code.startsWith("*")) return@mapIndexedNotNull null
                val bad = (glued.containsMatchIn(line) && allowed.none { it in line }) || participle.containsMatchIn(line)
                if (bad) "${f.name}:${i + 1}: $code" else null
            }
        }.toList()
        assertTrue(offenders.isEmpty(), "use <plurals> or CzechPlural:\n" + offenders.joinToString("\n"))
    }

    @Test
    fun `withings sync notice picks the czech form for the number of measurements`() {
        val full = withingsSyncNotice(WithingsSyncOutcome.Imported(saved = 3, partial = false)) { "" }
        assertEquals(R.plurals.withings_sync_imported, full.pluralsRes)
        assertEquals(3, full.quantity)
        assertEquals(listOf<Any>(3), full.args)
        val partial = withingsSyncNotice(WithingsSyncOutcome.Imported(saved = 1, partial = true)) { "" }
        assertEquals(R.plurals.withings_sync_imported_partial, partial.pluralsRes)
        assertEquals(1, partial.quantity)

        val cs = plurals("src/main/res/values/strings_withings.xml")
        assertEquals("Staženo %1\$d měření z Withings.", cs.getValue("withings_sync_imported").getValue("one"))
        assertEquals("Stažena %1\$d měření z Withings.", cs.getValue("withings_sync_imported").getValue("few"))
        assertEquals("Staženo %1\$d měření z Withings.", cs.getValue("withings_sync_imported").getValue("other"))
        assertTrue(cs.getValue("withings_sync_imported_partial").getValue("few").startsWith("Stažena %1\$d měření"))
        // Jediný zápis prostředku: <string> se stejným jménem by se s <plurals> nepoznal v kódu.
        val strings = file("src/main/res/values/strings_withings.xml").readText()
        assertTrue("<string name=\"withings_sync_imported" !in strings)
    }

    /**
     * Zbylé počty v textech prostředků a v kódu dostávají konstanty, pro které je pevný tvar správný. Kdyby se konstanta
     * změnila, test ukáže, který text převést na `<plurals>`.
     */
    @Test
    fun `counts fixed by constants keep a correct form`() {
        // 6. pád množného čísla („po 14 dnech měření“, „při aspoň 3 měřeních“) platí pro každé n ≥ 2.
        val locativeCounts = mapOf(
            "physio_hrv_trend_need_history" to MorningHrvTrend.MIN_HISTORY,
            "physio_hrv_trend_need_recent" to MorningHrvTrend.MIN_RECENT,
        )
        // 2. pád množného čísla („60 dní“, „alespoň 12 znaků“, „Všech 6 oblastí“) jen pro n ≥ 5.
        val genitiveCounts = mapOf(
            "physio_hrv_band_label" to MorningHrvTrend.BASELINE_DAYS,
            "physio_status_collecting" to PersonalBand.MIN_VALUES,
            "backup_passphrase_label" to BackupCodec.MIN_PASSPHRASE_CHARS,
            "Readiness.MIN_BASELINE" to Readiness.MIN_BASELINE,
            "Readiness.BASELINE_DAYS" to Readiness.BASELINE_DAYS,
            "Readiness.NEUTRAL_SCORE" to Readiness.NEUTRAL_SCORE,
            "garminAreas" to SyncArea.entries.count { it != SyncArea.WEIGHT },
        )
        locativeCounts.forEach { (where, n) -> assertTrue(n >= 2, "$where: $n") }
        genitiveCounts.forEach { (where, n) -> assertTrue(n >= 5, "$where: $n") }
        val physio = file("src/main/res/values/strings_physio.xml").readText()
        assertTrue("po %1\$d dnech měření" in physio && "při aspoň %1\$d měřeních" in physio && "(%1\$d dní)" in physio)
    }

    /**
     * Review: texts in ui-logic take their forms from `CzechPlural`, texts in the app from `<plurals>`. The same noun
     * must read the same in both, for every count Android can ask about (cs: 1 = one, 2-4 = few, the rest = other).
     */
    @Test
    fun `czech plural helper agrees with the resources`() {
        val cs = allPlurals("values")
        val twins: Map<String, (Int) -> String> = mapOf(
            "sharing_days" to { n -> app.pulse4.ui.CzechPlural.days(n) },
            "ui2_records" to { n -> app.pulse4.ui.CzechPlural.records(n) },
            "ui2_points" to { n -> app.pulse4.ui.CzechPlural.points(n) },
            "ui2_activities" to { n -> app.pulse4.ui.CzechPlural.activities(n) },
        )
        fun quantity(n: Int) = when (n) {
            1 -> "one"
            in 2..4 -> "few"
            else -> "other"
        }
        for ((name, helper) in twins) {
            val forms = cs.getValue(name)
            for (n in listOf(0, 1, 2, 3, 4, 5, 11, 12, 14, 21, 22, 24, 25, 100, 101, 102)) {
                assertEquals(forms.getValue(quantity(n)).replace("%d", n.toString()), helper(n), "$name for $n")
            }
        }
        // The helper has no decimal form; a decimal count must go through <plurals> (quantity "many").
        cs.forEach { (name, q) -> assertTrue(q.getValue("many").isNotBlank(), "cs $name lacks the form for decimals") }
    }

    /** Follow-up: the two strings that the changes of this batch left without a user are gone in both languages. */
    @Test
    fun `strings without a user are removed in both languages`() {
        val removed = listOf("ui_aktivni_prijem", "ui_hmotnost_v_kg_napr_75_2")
        for (dir in listOf("values", "values-en")) {
            val text = file("src/main/res/$dir/strings.xml").readText()
            removed.forEach { assertTrue("name=\"$it\"" !in text, "$dir still carries $it") }
        }
        val used = file("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
            .flatMap { f -> removed.filter { "R.string.$it" in f.readText() }.map { "${f.name}: $it" } }.toList()
        assertEquals(emptyList(), used)
    }

    /** "Načteno všech 0 záznamů" under an empty list: the empty state has its own sentence. */
    @Test
    fun `an empty list does not announce that all zero records are loaded`() {
        val src = file("src/main/kotlin/app/pulse4/android/ui/PersonalScreens.kt").readText()
        val empty = src.indexOf("shownItems.isEmpty() -> stringResource(R.string.ui_zatim_zadne_historicke_hodnoty)")
        val loaded = src.indexOf("else -> pluralStringResource(R.plurals.ui2_all_records_loaded, shownItems.size, shownItems.size)")
        assertTrue(empty in 0 until loaded, "the empty case must be decided before the count is formatted")
    }
}
