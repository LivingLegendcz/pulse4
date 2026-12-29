package app.pulse4.ui

import app.pulse4.domain.tr

/**
 * Zpráva po importu CSV z aplikace Withings (H1-V11). Dřív „Naimportováno N měření (přeskočeno M)“: N byly hodnoty
 * (váha, tuk, svaly, voda … každá zvlášť), ne vážení, počítané ještě před uživatelovými vyřazeními, a důvody od
 * parseru se zahodily, takže špatně vybraný soubor hlásil „Naimportováno 0 měření (přeskočeno 1)“.
 */
object CsvImportSummary {
    /** Kolik chybných řádků se vypíše jmenovitě; zbytek jako „a další N“. */
    const val SHOWN_ERRORS = 3

    /** Řádek 0 = celý soubor (velikost, počet řádků), řádek 1 = hlavička; od 2 datové řádky. */
    private const val FIRST_DATA_LINE = 2

    data class RowError(val line: Int, val reason: String)

    /** Co se po vyřazeních opravdu uložilo a co dřívější rozhodnutí „Cizí“ vynechala. */
    data class Counts(
        val storedWeighings: Int,
        val storedValues: Int,
        val excludedWeighings: Int,
        val excludedValues: Int,
    )

    fun text(counts: Counts, errors: List<RowError>): String {
        val fileError = errors.firstOrNull { it.line < FIRST_DATA_LINE }
        if (fileError != null && counts.storedValues == 0 && counts.excludedValues == 0) {
            return tr("Soubor nelze naimportovat: ${fileError.reason}.", "The file cannot be imported: ${fileError.reason}.")
        }
        val parts = ArrayList<String>()
        parts += when {
            counts.storedWeighings > 0 ->
                tr(
                    "Import hotov: ${weighings(counts.storedWeighings)} (${values(counts.storedValues)}).",
                    "Import finished: ${weighings(counts.storedWeighings)} (${values(counts.storedValues)}).",
                )
            counts.storedValues > 0 -> tr("Import hotov: ${values(counts.storedValues)} bez váhy.", "Import finished: ${values(counts.storedValues)} without weight.")
            else -> tr("Žádné vážení k uložení.", "No weigh-ins to save.")
        }
        when {
            counts.excludedWeighings > 0 -> parts += tr(
                "Vynechaná cizí vážení: ${counts.excludedWeighings}.",
                "Other people's weigh-ins left out: ${counts.excludedWeighings}.",
            )
            counts.excludedValues > 0 -> parts += tr("Vynechané vyřazené hodnoty: ${counts.excludedValues}.", "Excluded values left out: ${counts.excludedValues}.")
        }
        if (errors.isNotEmpty()) parts += rowErrors(errors)
        return parts.joinToString(" ")
    }

    private fun rowErrors(errors: List<RowError>): String {
        val shown = errors.take(SHOWN_ERRORS).joinToString("; ") { e ->
            if (e.line >= FIRST_DATA_LINE) tr("řádek ${e.line}: ${e.reason}", "line ${e.line}: ${e.reason}") else e.reason
        }
        val more = errors.size - SHOWN_ERRORS
        return tr("Přeskočené řádky (${errors.size}): $shown", "Skipped lines (${errors.size}): $shown") + (if (more > 0) tr(" a další $more", " and $more more") else "") + "."
    }

    /** „Vážení“ má ve všech tvarech po číslovce stejný tvar (1, 2, 5 vážení). */
    private fun weighings(n: Int): String = tr("$n vážení", "$n weigh-ins")

    private fun values(n: Int): String = CzechPlural.count(n, "hodnota", "hodnoty", "hodnot", "value", "values")
}
