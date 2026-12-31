package app.pulse4.domain

import java.util.Locale

/**
 * Jazyk textů psaných přímo v kódu. Nastaví ho aplikace podle toho, které zdroje (`values` / `values-en`)
 * Android zvolil, takže se nikdy neliší od textů z `R.string`. Testy běží česky.
 */
object AppLanguage {
    @Volatile
    var english = false

    /** Zápis čísel a měsíců ke stejnému jazyku: česky „75,4“, anglicky „75.4“. */
    val locale: Locale get() = if (english) Locale.ENGLISH else CZECH

    private val CZECH = Locale.forLanguageTag("cs-CZ")
}

/** Text v jazyce aplikace. Vyhodnotí se při volání: do `const` ani do hodnoty počítané jednou nepatří, viz [Tr]. */
fun tr(cs: String, en: String): String = if (AppLanguage.english) en else cs

/** Dvojice textů pro místa, která vznikají jen jednou (položky enumů); jazyk se vybere až při čtení. Bez [en] je text v obou stejný. */
class Tr(private val cs: String, private val en: String = cs) {
    operator fun invoke(): String = tr(cs, en)

    internal fun both(): List<String> = listOf(cs, en)
}
