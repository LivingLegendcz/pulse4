package app.pulse4.ui

import app.pulse4.ui.TextBlocks.Block
import app.pulse4.ui.TextBlocks.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextBlocksTest {
    @Test
    fun `paragraphs points and headings become separate blocks`() {
        assertEquals(
            listOf(
                Block(Kind.PARAGRAPH, "Úvod.\nDruhý řádek."),
                Block(Kind.HEADING, "Zóny"),
                Block(Kind.POINT, "Z1: lehce", label = 3),
                Block(Kind.POINT, "bez popisku"),
                Block(Kind.PARAGRAPH, "Závěr."),
            ),
            TextBlocks.split(listOf("Úvod.", "Druhý řádek.", "", "# Zóny", "• Z1: lehce", "• bez popisku", "Závěr.").joinToString("\n")),
        )
    }

    @Test
    fun `a colon later in a sentence is not a label`() {
        assertEquals(0, TextBlocks.split("• První věta. Druhá: konec").single().label)
        assertEquals(0, TextBlocks.split("• " + "dlouhý ".repeat(8) + "úvod: konec").single().label)
        assertEquals("1.0–1.9:".length, TextBlocks.split("• 1.0–1.9: regenerace").single().label)
    }

    @Test
    fun `plain texts and simple line breaks stay as they are`() {
        assertFalse(TextBlocks.isStructured("Jedna věta."))
        assertFalse(TextBlocks.isStructured("První řádek\ndruhý řádek"))
        assertTrue(TextBlocks.isStructured("První.\n\nDruhý."))
        assertTrue(TextBlocks.isStructured("Úvod:\n• bod"))
    }
}
