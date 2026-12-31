package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextFitTest {
    private fun shown(text: String) = TextFit.keepTogether(text).replace('\u00A0', '~')

    @Test
    fun `values, dates and one letter words stay with what follows`() {
        assertEquals("Váha 75,4~kg, tuk 18~%", shown("Váha 75,4 kg, tuk 18 %"))
        assertEquals("Naposledy 27.~12. 10:46", shown("Naposledy 27. 12. 10:46"))
        assertEquals("Od 1.~2.~2026 do 3.~2.", shown("Od 1. 2. 2026 do 3. 2."))
        assertEquals("Spánek 6~h~48~min · 51~ms – 60~ms", shown("Spánek 6 h 48 min · 51 ms – 60 ms"))
        assertEquals("29,1~km/h, 12~500 kroků", shown("29,1 km/h, 12 500 kroků"))
        assertEquals("Data v~telefonu a~v~hodinkách", shown("Data v telefonu a v hodinkách"))
        assertEquals("Kruhy a~QR~›", shown("Kruhy a QR ›"))
    }

    @Test
    fun `other spaces and the length do not change`() {
        for (text in listOf("Zapnout mapu", "3 členové kruhu", "5 minut", "", "7", "Krok 2 sekce")) assertEquals(text, TextFit.keepTogether(text))
        val long = "Od 1. 2. 2026 v 6 h 48 min"
        assertEquals(long.length, TextFit.keepTogether(long).length)
    }

    @Test
    fun `a unit with a slash does not break`() = assertEquals("18,4\u00A0d/\u2060min", TextFit.unbroken("18,4 d/min"))

    @Test
    fun `a break inside a word or a glued value is recognised`() {
        assertTrue(TextFit.breaksWord("Vzdálenost", listOf(7, 10)))
        assertTrue(TextFit.breaksWord("75,4\u00A0kg", listOf(5, 7)))
        assertFalse(TextFit.breaksWord("Tepová frekvence", listOf(7, 16)))
        assertFalse(TextFit.breaksWord("km/h", listOf(3, 4)))
        assertFalse(TextFit.breaksWord("Dnes", listOf(4)))
    }

    @Test
    fun rangeWritesTheSharedUnitOnce() {
        assertEquals("7 088 – 10 780 kroků", TextFit.range("7 088 kroků", "10 780 kroků"))
        assertEquals("1 krok – 5 kroků", TextFit.range("1 krok", "5 kroků"))
        assertEquals("6 h 40 min – 8 h 5 min", TextFit.range("6 h 40 min", "8 h 5 min"))
    }
}
