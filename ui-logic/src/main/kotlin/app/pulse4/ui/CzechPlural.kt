package app.pulse4.ui

import app.pulse4.domain.tr
import kotlin.math.abs

/**
 * České tvary po číslovce pro texty, které vznikají mimo Android zdroje (moduly JVM, uložené názvy):
 * 1 den, 2–4 dny, 0 a 5+ dní (H2-09). Pravidlo je totéž jako kategorie `one` / `few` / `other` v CLDR,
 * podle kterých Android vybírá položku `<plurals>`; desetinná čísla (`many`, „1,5 dne“) tu nevznikají.
 * Angličtina má jen dva tvary, proto má každé slovo navíc `enOne` a `enOther`.
 */
@Suppress("TooManyFunctions") // slovník: jedna krátká funkce na slovo, aby volající nepsal tvary ručně
object CzechPlural {
    enum class Form { ONE, FEW, OTHER }

    /** „Několik“ (2–4) bere tvar `few`, od pěti tvar `other`. */
    private val FEW_RANGE = 2L..4L

    fun form(n: Long): Form = when (abs(n)) {
        1L -> Form.ONE
        in FEW_RANGE -> Form.FEW
        else -> Form.OTHER
    }

    fun form(n: Int): Form = form(n.toLong())

    /** Tvar slova pro počet [n]: `word(3, "den", "dny", "dní")` = „dny“. */
    fun word(n: Long, one: String, few: String, other: String, enOne: String, enOther: String): String = when (form(n)) {
        Form.ONE -> tr(one, enOne)
        Form.FEW -> tr(few, enOther)
        Form.OTHER -> tr(other, enOther)
    }

    fun word(n: Int, one: String, few: String, other: String, enOne: String, enOther: String): String = word(n.toLong(), one, few, other, enOne, enOther)

    /** Počet se slovem: `count(3, "den", "dny", "dní")` = „3 dny“. */
    fun count(n: Long, one: String, few: String, other: String, enOne: String, enOther: String): String = "$n ${word(n, one, few, other, enOne, enOther)}"

    fun count(n: Int, one: String, few: String, other: String, enOne: String, enOther: String): String = count(n.toLong(), one, few, other, enOne, enOther)

    fun days(n: Long): String = count(n, "den", "dny", "dní", "day", "days")

    fun days(n: Int): String = days(n.toLong())

    fun records(n: Int): String = count(n, "záznam", "záznamy", "záznamů", "record", "records")

    fun areas(n: Int): String = count(n, "oblast", "oblasti", "oblastí", "area", "areas")

    fun points(n: Int): String = count(n, "bod", "body", "bodů", "point", "points")

    fun legs(n: Int): String = count(n, "úsek", "úseky", "úseků", "leg", "legs")

    fun files(n: Int): String = count(n, "soubor", "soubory", "souborů", "file", "files")

    fun activities(n: Int): String = count(n, "aktivita", "aktivity", "aktivit", "activity", "activities")

    /** „1 soubor selhal“, „2 soubory selhaly“, „5 souborů selhalo“. */
    fun filesFailed(n: Int): String = "$n ${word(n, "soubor selhal", "soubory selhaly", "souborů selhalo", "file failed", "files failed")}"

    /** „1 soubor nerozpoznán“, „2 soubory nerozpoznány“, „5 souborů nerozpoznáno“. */
    fun filesUnrecognized(n: Int): String = "$n ${word(n, "soubor nerozpoznán", "soubory nerozpoznány", "souborů nerozpoznáno", "file not recognised", "files not recognised")}"
}
