package app.pulse4.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Rychlý ruční zápis váhy (H1-11). Uživatel píše v jednotkách, které aplikace ukazuje (kg nebo lb); uloží se vždy kg.
 * Den záznamu se počítá z okamžiku uložení v pásmu z Nastavení, ne z „dneška“, který si obrazovka pamatuje od
 * posledního načtení (přes půlnoc by záznam spadl na včerejšek).
 */
object ManualWeightEntry {
    const val MIN_KG = 5.0
    const val MAX_KG = 250.0

    sealed interface Parsed {
        data class Ok(val kg: Double) : Parsed

        data object Empty : Parsed

        data object NotANumber : Parsed

        /** Mimo rozsah; [min] a [max] jsou meze už naformátované v jednotkách uživatele. */
        data class OutOfRange(val min: String, val max: String) : Parsed
    }

    /** Text pole („75,2“ nebo „165.8“) v jednotkách formátovače [fmt] převedený na kg. */
    fun parse(text: String, fmt: Fmt): Parsed {
        val trimmed = text.trim().replace(" ", "")
        val shown = trimmed.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
        val kg = shown?.let(fmt::weightToKg)
        return when {
            trimmed.isEmpty() -> Parsed.Empty
            kg == null -> Parsed.NotANumber
            kg in MIN_KG..MAX_KG -> Parsed.Ok(kg)
            else -> Parsed.OutOfRange(fmt.weight(MIN_KG, 0), fmt.weight(MAX_KG, 0))
        }
    }

    /** Ukázková hodnota do popisku pole v jednotkách uživatele („75,2“ / „165,8“). */
    fun example(fmt: Fmt): String = fmt.number(fmt.convertWeight(EXAMPLE_KG), 1)

    /** Den záznamu: okamžik uložení [nowMs] v pásmu [zone]. */
    fun localDate(nowMs: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

    private const val EXAMPLE_KG = 75.2
}
