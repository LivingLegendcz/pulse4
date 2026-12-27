package app.pulse4.android.debug

import app.pulse4.android.debug.TextBreaks.Kind
import kotlin.test.Test
import kotlin.test.assertEquals

class TextBreaksTest {
    private fun find(vararg lines: String): Set<Kind> {
        var end = 0
        return TextBreaks.find(lines.joinToString(""), lines.map { end += it.length; end })
    }

    @Test
    fun `words, dates and values must stay on one line`() {
        assertEquals(setOf(Kind.SPLIT_WORD), find("Synchroni", "zovat"))
        assertEquals(setOf(Kind.SPLIT_DATE), find("Naposledy 27. ", "12. 10:46"))
        assertEquals(setOf(Kind.SPLIT_UNIT), find("Váha 75,4 ", "kg dnes"))
        assertEquals(setOf(Kind.SPLIT_UNIT), find("Tuk 18 ", "%"))
    }

    @Test
    fun `ordinary paragraphs pass and a column of short lines does not`() {
        assertEquals(emptySet(), find("Data přijdou, když ", "si je vezme telefon."))
        assertEquals(emptySet(), find("Hotovo.\n", "12 aktivit"))
        assertEquals(setOf(Kind.SQUEEZED), find("Číst ", "vedle ", "účtu ", "teď"))
    }
}
