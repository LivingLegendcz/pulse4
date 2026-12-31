package app.pulse4.ui

/** Pravidla sazby společná pro všechny texty: co musí zůstat na jednom řádku. */
object TextFit {
    private val VALUE_WITH_UNIT = Regex("""([-+]?[\d\s\u00A0.,]*\d)[\s\u00A0]+(\D+)""")

    /** Rozsah hodnot; společnou jednotku napíše jen jednou: „7 088 – 10 780 kroků“. */
    fun range(low: String, high: String): String {
        val from = VALUE_WITH_UNIT.matchEntire(low)?.destructured
        val unit = VALUE_WITH_UNIT.matchEntire(high)?.groupValues?.get(2)
        return if (from != null && from.component2() == unit) "${from.component1()} – $high" else "$low – $high"
    }

    private const val NBSP = '\u00A0'
    private const val WORD_JOINER = '\u2060'
    private const val UNITS = "kg|lb|km/h|km|mi/h|mi|ft|m|cm|mm|ms|sp|s|min|hod|h|bpm|kcal|W|%|tepů|MB|kB|B|dB|let|dní|dny|den|days?|hours?|years?|Hz|°C"

    /** Mezera mezi číslem a jednotkou, mezi částmi data nebo doby a za jednopísmennou předložkou. */
    private val GLUE = Regex(
        """(?<=\d) (?=($UNITS)(/|\b|$|[^\p{L}\d]))""" + // 75,4 kg
            """|(?<=\b\d{1,2}\.) (?=\d{1,2}\.)""" + // 27. 12.
            """|(?<=\b\d{1,2}\. \d{1,2}\.) (?=\d{4}\b)""" + // 27. 12. 2026
            """|(?<=\d) (?=\d{3}(\D|$))""" + // 12 500
            """|(?<=\d h) (?=\d{1,2} min\b)""" + // 6 h 48 min
            """|(?<=(^|[\s(])[KkSsVvZzOoUuAaIi]) (?=\S)""" + // v telefonu
            """| (?=[›→]$)""",
    )

    /** Nahradí jen mezery, takže délka i pozice znaků v textu zůstávají stejné. */
    fun keepTogether(text: String): String = if (' ' in text) GLUE.replace(text, NBSP.toString()) else text

    /** Hodnota s jednotkou s lomítkem („18,4 d/min“, „7:49 /km“), která se nesmí zlomit ani v mezeře, ani za lomítkem. */
    fun unbroken(value: String): String = value.replace(' ', NBSP).replace("/", "/$WORD_JOINER")

    /** Zlomil se některý řádek uprostřed slova nebo čísla? [lineEnds] jsou indexy prvního znaku za každým řádkem. */
    fun breaksWord(text: String, lineEnds: List<Int>): Boolean = lineEnds.any { end ->
        end in 1..text.lastIndex && !text[end - 1].isBreakable() && !text[end].isBreakable()
    }

    private fun Char.isBreakable(): Boolean = (isWhitespace() && this != NBSP) || (!isLetterOrDigit() && this != NBSP)
}
