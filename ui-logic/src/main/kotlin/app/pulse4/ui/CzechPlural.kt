package app.pulse4.ui

import kotlin.math.abs

/**
 * České tvary po číslovce pro texty, které vznikají mimo Android zdroje (moduly JVM, uložené názvy):
 * 1 den, 2–4 dny, 0 a 5+ dní (H2-09). Pravidlo je totéž jako kategorie `one` / `few` / `other` v CLDR,
 * podle kterých Android vybírá položku `<plurals>`; desetinná čísla (`many`, „1,5 dne“) tu nevznikají.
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
    fun word(n: Long, one: String, few: String, other: String): String = when (form(n)) {
        Form.ONE -> one
        Form.FEW -> few
        Form.OTHER -> other
    }

    fun word(n: Int, one: String, few: String, other: String): String = word(n.toLong(), one, few, other)

    /** Počet se slovem: `count(3, "den", "dny", "dní")` = „3 dny“. */
    fun count(n: Long, one: String, few: String, other: String): String = "$n ${word(n, one, few, other)}"

    fun count(n: Int, one: String, few: String, other: String): String = count(n.toLong(), one, few, other)

    fun days(n: Long): String = count(n, "den", "dny", "dní")

    fun days(n: Int): String = days(n.toLong())

    fun records(n: Int): String = count(n, "záznam", "záznamy", "záznamů")

    fun areas(n: Int): String = count(n, "oblast", "oblasti", "oblastí")

    fun points(n: Int): String = count(n, "bod", "body", "bodů")

    fun legs(n: Int): String = count(n, "úsek", "úseky", "úseků")

    fun files(n: Int): String = count(n, "soubor", "soubory", "souborů")

    fun activities(n: Int): String = count(n, "aktivita", "aktivity", "aktivit")

    /** „1 soubor selhal“, „2 soubory selhaly“, „5 souborů selhalo“. */
    fun filesFailed(n: Int): String = "$n ${word(n, "soubor selhal", "soubory selhaly", "souborů selhalo")}"

    /** „1 soubor nerozpoznán“, „2 soubory nerozpoznány“, „5 souborů nerozpoznáno“. */
    fun filesUnrecognized(n: Int): String = "$n ${word(n, "soubor nerozpoznán", "soubory nerozpoznány", "souborů nerozpoznáno")}"
}
