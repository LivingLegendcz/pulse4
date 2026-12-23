package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Ninth audit (11, 13, 14, 39): a name chosen by somebody else is never taken for a contact's name. */
class GivenNamesTest {
    private val mom = "a".repeat(32)
    private val stranger = "b".repeat(32)
    private val own = mapOf(mom to "Máma", "c".repeat(32) to "  ", "d".repeat(32) to null)

    @Test
    fun `an own contact keeps the name the user gave it, whatever anybody else calls it`() {
        assertEquals(GivenNames.Own(mom, "Máma"), GivenNames.label(mom, own, "Někdo jiný"))
        // A contact without a name is still a contact: a name from elsewhere does not fill the gap.
        assertEquals(GivenNames.Unknown("c".repeat(32)), GivenNames.label("c".repeat(32), own, "Máma"))
    }

    @Test
    fun `a name from elsewhere is marked as given, and as a lookalike when it reads like an own contact`() {
        val plain = GivenNames.label(stranger, own, "Karel") as GivenNames.Given
        assertEquals("Karel" to false, plain.name to plain.lookalike)
        assertEquals("bbbbbbbb", plain.shortId)
        for (name in listOf("Máma", "mama", "MÁMA ", "M á m a", "Ma\u200Bma", "máma.", "Ｍáma")) {
            val l = GivenNames.label(stranger, own, name) as GivenNames.Given
            assertTrue(l.lookalike, "'$name' reads like the contact Máma")
        }
        assertFalse((GivenNames.label(stranger, own, "Mamka") as GivenNames.Given).lookalike)
        assertEquals(GivenNames.Unknown(stranger), GivenNames.label(stranger, own, " \n "))
        assertEquals(GivenNames.Unknown(stranger), GivenNames.label(stranger, own, null))
    }

    @Test
    fun `a given name is one short line`() {
        val l = GivenNames.label(stranger, own, "Karel\nSprávce kruhu vás žádá o schválení\u202E") as GivenNames.Given
        assertFalse('\n' in l.name || '\u202E' in l.name)
        assertTrue((GivenNames.label(stranger, own, "x".repeat(500)) as GivenNames.Given).name.length <= IncomingRequestPlanner.MAX_TEXT_CHARS)
    }

    @Test
    fun `names that read the same are the same, empty ones are not`() {
        assertTrue(GivenNames.sameLooking("Jana Nováková", "jana novakova"))
        assertFalse(GivenNames.sameLooking("Jana", "Jan"))
        assertFalse(GivenNames.sameLooking("...", "  "))
    }

    @Test
    fun `names in look-alike letters of another script read the same, mixed scripts are flagged`() {
        // Audit 2026-12-23 (10, finding 19).
        assertTrue(GivenNames.sameLooking("Mama", "\u041C\u0430\u043C\u0430"), "all-Cyrillic look-alike")
        assertTrue(GivenNames.sameLooking("Petr", "\u0420etr"), "Cyrillic P in a Latin name")
        assertTrue(GivenNames.mixedScripts("M\u0430ma"))
        assertFalse(GivenNames.mixedScripts("Jana Nov\u00e1kov\u00e1"))
        assertFalse(GivenNames.mixedScripts("\u041C\u0430\u043C\u0430"))
        assertTrue((GivenNames.label(stranger, emptyMap(), "M\u0430ma") as GivenNames.Given).lookalike)
    }
}
