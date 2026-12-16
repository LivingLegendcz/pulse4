package app.pulse4.ui

import app.pulse4.sharing.AgeState
import java.time.DateTimeException
import java.time.LocalDate
import java.time.Period

/** Stav zadání data narození na neutrální vstupní obrazovce. */
sealed interface BirthDateInput {
    /** Některé pole ještě není vyplněné; není to chyba a nic se nehlásí. */
    data object Incomplete : BirthDateInput

    /** Vyplněno, ale takové datum neexistuje nebo nedává smysl (budoucnost, příliš dávno). */
    data object Invalid : BirthDateInput

    data class Valid(val date: LocalDate) : BirthDateInput
}

/**
 * Neutrální zjištění věku pro Google Play Families: uživatel volně zadá den, měsíc a rok narození,
 * nic není předvyplněné a obrazovka neříká, co z odpovědi plyne. Datum se jen přepočte na stávající
 * věkový model (ADULT/MINOR); pravidla souhlasů a uvolnění rodičem se tím nemění.
 */
object BirthDatePolicy {
    const val ADULT_AGE_YEARS = 18

    /** Starší datum bereme jako překlep. */
    const val MAX_AGE_YEARS = 120

    /**
     * Kolikrát jde datum opravit bez rodiče. Jedna oprava stačí na překlep; neomezené opakování by z opravy
     * udělalo obejití věkové brány.
     */
    const val MAX_CORRECTIONS = 1

    private const val YEAR_DIGITS = 4

    /** Pole jsou text z klávesnice; [today] je dnešní datum v zařízení. */
    fun parse(day: String, month: String, year: String, today: LocalDate): BirthDateInput {
        val d = day.trim()
        val m = month.trim()
        val y = year.trim()
        if (d.isEmpty() || m.isEmpty() || y.length < YEAR_DIGITS) return BirthDateInput.Incomplete
        val date = dateOrNull(d, m, y)
        val plausible = date != null && !date.isAfter(today) && !date.isBefore(today.minusYears(MAX_AGE_YEARS.toLong()))
        return if (date != null && plausible) BirthDateInput.Valid(date) else BirthDateInput.Invalid
    }

    private fun dateOrNull(day: String, month: String, year: String): LocalDate? {
        val y = year.toIntOrNull()
        val m = month.toIntOrNull()
        val d = day.toIntOrNull()
        return if (y == null || m == null || d == null) {
            null
        } else {
            try {
                LocalDate.of(y, m, d)
            } catch (_: DateTimeException) {
                null
            }
        }
    }

    /** Dovršené roky k datu [today]. */
    fun ageYears(birthDate: LocalDate, today: LocalDate): Int = Period.between(birthDate, today).years

    /** Mapování na stávající věkový model: od dovršených 18 let ADULT, jinak MINOR. */
    fun ageState(birthDate: LocalDate, today: LocalDate): AgeState =
        if (ageYears(birthDate, today) >= ADULT_AGE_YEARS) AgeState.ADULT else AgeState.MINOR

    /**
     * Opravit datum narození jde jen dokud žádný rodič vazbu nepotvrdil (pak věk uvolňuje jen rodič podpisem)
     * a jen [MAX_CORRECTIONS]krát. [guardianLinkEverVerified] null = ještě se neví, tedy ne.
     */
    fun canCorrect(guardianLinkEverVerified: Boolean?, correctionsUsed: Int): Boolean =
        guardianLinkEverVerified == false && correctionsUsed < MAX_CORRECTIONS

    /** Oprava už byla vyčerpána, i když by ji věkový model jinak ještě dovolil. */
    fun correctionUsedUp(guardianLinkEverVerified: Boolean?, correctionsUsed: Int): Boolean =
        guardianLinkEverVerified == false && correctionsUsed >= MAX_CORRECTIONS

    /** Uložená podoba (ISO datum); zůstává jen v nastavení tohoto zařízení. */
    fun toStored(date: LocalDate): String = date.toString()

    fun fromStored(raw: String?): LocalDate? =
        try {
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let(LocalDate::parse)
        } catch (_: DateTimeException) {
            null
        }
}

/** Co se v režimu nezletilého nespouští. */
object MinorModePolicy {
    /**
     * Google code scanner (Google Play services) posílá Googlu identifikátor instalace a metriky použití.
     * Spouští se proto jen u potvrzeně dospělého; nezletilý ukáže svůj kód dospělému nebo kód vloží jako text.
     */
    fun googleScannerAllowed(state: AgeState): Boolean = state == AgeState.ADULT
}
