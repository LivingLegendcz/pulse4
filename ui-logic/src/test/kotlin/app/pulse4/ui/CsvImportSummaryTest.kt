package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/** Zpráva po importu CSV Withings (H1-V11). */
class CsvImportSummaryTest {
    private fun counts(weighings: Int, values: Int, excludedWeighings: Int = 0, excludedValues: Int = 0) =
        CsvImportSummary.Counts(weighings, values, excludedWeighings, excludedValues)

    @Test
    fun `a wrong file says why instead of imported 0 skipped 1`() {
        assertEquals(
            "Soubor nelze naimportovat: Chybí sloupec Date nebo Weight.",
            CsvImportSummary.text(counts(0, 0), listOf(CsvImportSummary.RowError(1, "Chybí sloupec Date nebo Weight"))),
        )
        assertEquals(
            "Soubor nelze naimportovat: Velikost souboru mimo limit.",
            CsvImportSummary.text(counts(0, 0), listOf(CsvImportSummary.RowError(0, "Velikost souboru mimo limit"))),
        )
    }

    @Test
    fun `weighings are counted as weighings and values separately`() {
        assertEquals("Import hotov: 100 vážení (500 hodnot).", CsvImportSummary.text(counts(100, 500), emptyList()))
        assertEquals("Import hotov: 1 vážení (1 hodnota).", CsvImportSummary.text(counts(1, 1), emptyList()))
        assertEquals("Import hotov: 2 vážení (3 hodnoty).", CsvImportSummary.text(counts(2, 3), emptyList()))
        assertEquals("Žádné vážení k uložení.", CsvImportSummary.text(counts(0, 0), emptyList()))
    }

    @Test
    fun `weighings excluded earlier and row errors with line numbers are reported`() {
        val errors = listOf(
            CsvImportSummary.RowError(4, "Nečitelné datum"),
            CsvImportSummary.RowError(9, "Váha chybí nebo je mimo rozsah"),
            CsvImportSummary.RowError(12, "Nečitelné datum"),
            CsvImportSummary.RowError(13, "Nečitelné datum"),
            CsvImportSummary.RowError(20, "Nečitelné datum"),
        )
        assertEquals(
            "Import hotov: 98 vážení (490 hodnot). Vynechaná cizí vážení: 2. Přeskočené řádky (5): řádek 4: Nečitelné datum; " +
                "řádek 9: Váha chybí nebo je mimo rozsah; řádek 12: Nečitelné datum a další 2.",
            CsvImportSummary.text(counts(98, 490, excludedWeighings = 2, excludedValues = 10), errors),
        )
        assertEquals(
            "Import hotov: 3 vážení (12 hodnot). Vynechané vyřazené hodnoty: 3.",
            CsvImportSummary.text(counts(3, 12, excludedValues = 3), emptyList()),
        )
        // Everything in the file was excluded earlier: no "file cannot be imported".
        assertEquals(
            "Žádné vážení k uložení. Vynechaná cizí vážení: 1.",
            CsvImportSummary.text(counts(0, 0, excludedWeighings = 1, excludedValues = 1), emptyList()),
        )
    }
}
