package app.pulse4.ui

import app.pulse4.domain.Tr
import app.pulse4.domain.tr

/** Slova ke kartě „Tréninkový efekt“ z kódů, které posílá Garmin (např. `IMPROVING_AEROBIC_BASE_8`). */
object TrainingEffectText {
    private val NUMBER = Regex("_\\d+$")

    private val EFFECTS = listOf(
        "HIGHLY_IMPROVING_" to Tr("Výrazně zlepšuje", "Clearly improves"),
        "IMPROVING_" to Tr("Zlepšuje", "Improves"),
        "MAINTAINING_" to Tr("Udržuje", "Maintains"),
        "HIGHLY_IMPACTING_" to Tr("Výrazně rozvíjí", "Strongly develops"),
        "IMPACTING_" to Tr("Rozvíjí", "Develops"),
    )

    private val ABILITIES = mapOf(
        "AEROBIC_BASE" to Tr("základní vytrvalost", "base endurance"),
        "AEROBIC_FITNESS" to Tr("celkovou kondici", "overall fitness"),
        "AEROBIC_ENDURANCE" to Tr("vytrvalost při dlouhé zátěži", "endurance for long efforts"),
        "TEMPO" to Tr("vytrvalost ve svižném tempu", "endurance at a brisk pace"),
        "LACTATE_THRESHOLD" to Tr("výdrž v rychlém tempu", "stamina at a fast pace"),
        "VO2_MAX" to Tr("VO2 Max", "VO2 Max"),
        "ANAEROBIC_BASE" to Tr("základ rychlosti a síly", "basic speed and power"),
        "ANAEROBIC_POWER" to Tr("sílu v krátkém úsilí", "power in short efforts"),
        "ANAEROBIC_CAPACITY_AND_POWER" to Tr("výdrž ve vysoké intenzitě a sílu", "stamina at high intensity and power"),
        "ANAEROBIC_CAPACITY_AND_SPEED" to Tr("výdrž ve vysoké intenzitě a rychlost", "stamina at high intensity and speed"),
        "ECONOMY_AND_ANAEROBIC_BASE" to Tr("úspornost pohybu a základ rychlosti", "movement economy and basic speed"),
        "FAST_FORCE_PRODUCTION" to Tr("výbušnou sílu", "explosive power"),
        "SPEED" to Tr("rychlost", "speed"),
    )

    /** Věta ke kódu; `null` = kód bez věty (žádný nebo malý přínos) či neznámý, text se pak bere podle čísla 0–5. */
    fun message(code: String?): String? {
        // Číslo na konci se mezi hodinkami liší i u stejného významu, proto se nečte.
        val plain = code.orEmpty().trim().uppercase().replace(NUMBER, "")
        if (plain.startsWith("OVERREACHING")) return tr("Velmi vysoká zátěž, dopřejte si dost odpočinku.", "Very high load, get enough rest.")
        return EFFECTS.firstNotNullOfOrNull { (prefix, effect) ->
            ABILITIES[plain.removePrefix(prefix)]?.takeIf { plain.startsWith(prefix) }?.let { "${effect()} ${it()}." }
        }
    }

    /** Proč je intenzivních minut víc, než aktivita trvala; `null`, když se nic nenásobilo. */
    fun intensityNote(moderate: Int, vigorous: Int): String? = if (vigorous <= 0) null else tr(
        "Intenzivní minuty nejsou délka aktivity. Vysoká intenzita se počítá 2×: $moderate min střední + 2 × $vigorous min vysoké.",
        "Intensity minutes are not the activity's length. High intensity counts 2×: $moderate min moderate + 2 × $vigorous min high.",
    )
}
