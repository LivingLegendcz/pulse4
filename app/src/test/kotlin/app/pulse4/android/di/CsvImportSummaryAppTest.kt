package app.pulse4.android.di

import app.pulse4.domain.MetricType
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Import CSV z aplikace Withings přes skutečný [WithingsService.importCsv] a Room (H1-V11): zpráva počítá uložená
 * vážení, ne hodnoty, nepočítá vážení vyřazená dřív jako „Cizí“ a říká, proč se řádky přeskočily.
 */
class CsvImportSummaryAppTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private fun newEnv() = WithingsTestEnv().also { envs += it }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    /** Všechny řádky měření včetně vyřazených. */
    private fun rows(env: WithingsTestEnv) =
        env.db.observations().ofTypesIncludingDeleted(MetricType.entries.map { it.name }, "2000-01-01", "2100-01-01")

    private val csv = """
        Date,Weight (kg),Fat mass (kg),Bone mass (kg),Muscle mass (kg),Hydration (kg),Comments
        2026-03-18 07:30:00,80.0,16.0,3.2,60.0,44.0,
        2026-03-19 07:31:00,79.8,15.9,3.2,59.9,43.9,
        2026-03-20 07:29:00,79.6,15.8,3.2,59.8,43.8,
        yesterday,80.1,16.0,3.2,60.0,44.0,
        2026-03-21 07:30:00,,16.0,3.2,60.0,44.0,
    """.trimIndent() + "\n"

    @Test
    fun aWrongFileSaysWhy() {
        val env = newEnv()
        val out = env.withings.importCsv("Date,Activity,Duration\n2026-03-18 07:30:00,Run,3600\n".toByteArray())
        assertEquals("Soubor nelze naimportovat: Chybí sloupec Date nebo Weight.", out.summary())
        assertTrue(rows(env).isEmpty())
    }

    @Test
    fun weighingsAreCountedAndRowErrorsCarryLineNumbers() {
        val env = newEnv()
        val out = env.withings.importCsv(csv.toByteArray())
        assertEquals(
            "Import hotov: 3 vážení (15 hodnot). Přeskočené řádky (2): řádek 5: Nečitelné datum; " +
                "řádek 6: Váha chybí nebo je mimo rozsah.",
            out.summary(),
        )
        assertEquals(15, rows(env).count { !it.deleted })
    }

    @Test
    fun weighingsMarkedForeignEarlierAreNotCountedAsImported() {
        val env = newEnv()
        env.withings.importCsv(csv.toByteArray())
        val weight = rows(env).first { it.type == MetricType.WEIGHT.name && it.localDate == "2026-03-19" }
        env.withings.markWrong(weight.id, 1_000L)

        val again = env.withings.importCsv(csv.toByteArray())
        assertEquals(2, again.counts.storedWeighings)
        assertEquals(1, again.counts.excludedWeighings)
        assertTrue(again.summary().startsWith("Import hotov: 2 vážení ("), again.summary())
        assertTrue("Vynechaná cizí vážení: 1." in again.summary(), again.summary())
        assertFalse(rows(env).any { it.id == weight.id && !it.deleted }, "the foreign weighing stays excluded")
    }

    @Test
    fun settingsShowsTheSummary() {
        val rel = "src/main/kotlin/app/pulse4/android/ui/SettingsWithingsUi.kt"
        val src = listOf(File(rel), File("app/$rel")).first { it.isFile }.readText()
        assertTrue("sl.withings.importCsv(bytes).summary()" in src)
        assertFalse("Naimportováno \${r.items.size} měření" in src)
    }
}
