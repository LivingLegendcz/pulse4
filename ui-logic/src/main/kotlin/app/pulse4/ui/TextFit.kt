package app.pulse4.ui

/** Pravidla sazby společná pro všechny texty: co musí zůstat na jednom řádku. */
object TextFit {
    private const val NBSP = '\u00A0'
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

    /** Zlomil se některý řádek uprostřed slova nebo čísla? [lineEnds] jsou indexy prvního znaku za každým řádkem. */
    fun breaksWord(text: String, lineEnds: List<Int>): Boolean = lineEnds.any { end ->
        end in 1..text.lastIndex && !text[end - 1].isBreakable() && !text[end].isBreakable()
    }

    private fun Char.isBreakable(): Boolean = (isWhitespace() && this != NBSP) || (!isLetterOrDigit() && this != NBSP)
}
