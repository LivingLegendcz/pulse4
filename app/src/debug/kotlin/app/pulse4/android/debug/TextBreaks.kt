package app.pulse4.android.debug

import app.pulse4.ui.TextFit

/** Čistá pravidla pro rozpadlý text: co se nesmí rozdělit mezi řádky. Kreslení a procházení je v [TextAudit]. */
internal object TextBreaks {
    private const val UNITS = "kg|lb|km|mi|m|cm|ms|s|min|h|bpm|kcal|W|%|tepů|MB|kB|B|dB|let|dní|dny|den|days?|hours?|years?"
    private val DATE_BEFORE = Regex("""\d{1,2}\.$""")
    private val DATE_AFTER = Regex("""^(\d{1,2}\.|\d{4}\b)""")
    private val NUMBER_BEFORE = Regex("""\d$""")
    private val UNIT_AFTER = Regex("""^($UNITS)(\b|$|(?<=%))""")

    /** Méně znaků na řádek při nejméně tolika řádcích už je sloupeček, ne odstavec. */
    private const val SQUEEZED_CHARS = 9
    private const val SQUEEZED_LINES = 4

    enum class Kind { SPLIT_WORD, SPLIT_DATE, SPLIT_UNIT, SQUEEZED }

    /** @param lineEnds index prvního znaku za každým řádkem, včetně mezer na jeho konci */
    fun find(text: String, lineEnds: List<Int>): Set<Kind> = buildSet {
        for (end in lineEnds.dropLast(1)) {
            if (end <= 0 || end >= text.length || text[end - 1] == '\n') continue
            val before = text.substring(0, end).trimEnd()
            val after = text.substring(end).trimStart()
            when {
                TextFit.breaksWord(text, listOf(end)) -> add(Kind.SPLIT_WORD)
                DATE_BEFORE.containsMatchIn(before) && DATE_AFTER.containsMatchIn(after) -> add(Kind.SPLIT_DATE)
                NUMBER_BEFORE.containsMatchIn(before) && UNIT_AFTER.containsMatchIn(after) -> add(Kind.SPLIT_UNIT)
            }
        }
        val visible = text.count { !it.isWhitespace() }
        if ('\n' !in text && lineEnds.size >= SQUEEZED_LINES && visible / lineEnds.size < SQUEEZED_CHARS) add(Kind.SQUEEZED)
    }
}
