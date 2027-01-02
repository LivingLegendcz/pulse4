package app.pulse4.ui

/**
 * Delší text rozdělený do krátkých bloků, aby na obrazovce nebyl jednolitý odstavec. Zápis v textu: prázdný řádek
 * dělí odstavce, řádek od „• “ je bod (popisek před dvojtečkou se zvýrazní) a řádek od „# “ je nadpis oddílu.
 */
object TextBlocks {
    enum class Kind { HEADING, PARAGRAPH, POINT }

    /** [label] je počet znaků od začátku [text], které se zvýrazní (popisek bodu i s dvojtečkou). */
    data class Block(val kind: Kind, val text: String, val label: Int = 0)

    /** Nejvíc znaků v jednom bloku vysvětlení. Delší se čte špatně, patří rozdělit. */
    const val READABLE = 190

    private const val POINT = "• "
    private const val HEADING = "# "
    private const val LABEL_CHARS = 45

    fun isStructured(text: String): Boolean =
        '\n' in text && ("\n\n" in text || "\n$POINT" in text || "\n$HEADING" in text || text.startsWith(POINT) || text.startsWith(HEADING))

    fun split(text: String): List<Block> = buildList {
        val paragraph = mutableListOf<String>()
        fun close() {
            if (paragraph.isNotEmpty()) add(Block(Kind.PARAGRAPH, paragraph.joinToString("\n")))
            paragraph.clear()
        }
        for (line in text.lines()) {
            val kind = when {
                line.startsWith(POINT) -> Kind.POINT
                line.startsWith(HEADING) -> Kind.HEADING
                else -> Kind.PARAGRAPH
            }
            if (kind == Kind.PARAGRAPH && line.isNotBlank()) paragraph += line.trim() else close()
            if (kind == Kind.POINT) line.removePrefix(POINT).trim().let { add(Block(kind, it, labelOf(it))) }
            if (kind == Kind.HEADING) add(Block(kind, line.removePrefix(HEADING).trim()))
        }
        close()
    }

    private fun labelOf(point: String): Int {
        val colon = point.indexOf(": ")
        return if (colon in 1..LABEL_CHARS && ". " !in point.substring(0, colon)) colon + 1 else 0
    }
}
