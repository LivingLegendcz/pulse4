package app.pulse4.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.floor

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

    /**
     * Text pole („75,2“ nebo „165.8“) v jednotkách formátovače [fmt] převedený na kg. Meze platí v jednotkách
     * uživatele a jsou zaokrouhlené dovnitř: 5 kg je 11,02 lb, takže hláška „od 11 lb“ by jmenovala hodnotu,
     * kterou pole odmítne.
     */
    fun parse(text: String, fmt: Fmt): Parsed {
        val trimmed = text.trim().replace(" ", "")
        val shown = trimmed.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
        val min = ceil(fmt.convertWeight(MIN_KG))
        val max = floor(fmt.convertWeight(MAX_KG))
        return when {
            trimmed.isEmpty() -> Parsed.Empty
            shown == null -> Parsed.NotANumber
            shown in min..max -> Parsed.Ok(fmt.weightToKg(shown))
            else -> Parsed.OutOfRange("${fmt.number(min)} ${fmt.weightUnit()}", "${fmt.number(max)} ${fmt.weightUnit()}")
        }
    }

    /** Ukázková hodnota do popisku pole v jednotkách uživatele („75,2“ / „165,8“). */
    fun example(fmt: Fmt): String = fmt.number(fmt.convertWeight(EXAMPLE_KG), 1)

    /** Den záznamu: okamžik uložení [nowMs] v pásmu [zone]. */
    fun localDate(nowMs: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

    private const val EXAMPLE_KG = 75.2
}
