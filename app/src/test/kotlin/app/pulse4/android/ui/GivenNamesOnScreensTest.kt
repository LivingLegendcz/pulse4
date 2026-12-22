package app.pulse4.android.ui

import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.NoticedMember
import app.pulse4.ui.GivenNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Ninth audit (13, 14, 39): where a screen shows a name somebody else chose, it is never shown like the name of one
 * of this phone's contacts.
 */
class GivenNamesOnScreensTest {
    private val mom = "a".repeat(32)
    private val stranger = "b".repeat(32)
    private val other = "c".repeat(32)
    private val contacts = listOf(ContactRow(mom, "Máma", "key-mom", "fp-mom", 1L))
    private val words = PassedOnWords(marked = { "$it (člen kruhu, jméno předal správce)" }, withAddress = { n, id -> "$n (člen kruhu, jméno předal správce, adresa začíná $id)" })
    private fun passedOn(id: String, name: String) = CircleMemberKey(identity = id, publicKeyB64 = "a2V5", name = name, vouchedBy = mom, circleId = "c1")

    @Test
    fun `a member whose key an admin passed on is never listed like a contact (39)`() {
        val shown = withPassedOnMembers(contacts, listOf(passedOn(stranger, "Karel"), passedOn(mom, "Někdo")), words).associate { it.identity to it.displayName }
        assertEquals("Máma", shown[mom], "an own contact keeps its name; what the admin calls it is not used")
        assertEquals("Karel (člen kruhu, jméno předal správce)", shown[stranger])
        assertEquals(2, shown.size)
    }

    @Test
    fun `a passed-on name that reads like a contact's, or like another member's, comes with the start of the address (39)`() {
        val twin = withPassedOnMembers(contacts, listOf(passedOn(stranger, "mama")), words).single { it.identity == stranger }
        assertEquals("mama (člen kruhu, jméno předal správce, adresa začíná bbbbbbbb)", twin.displayName)
        val two = withPassedOnMembers(contacts, listOf(passedOn(stranger, "Karel"), passedOn(other, "KAREL")), words).associate { it.identity to it.displayName }
        assertTrue(two.getValue(stranger).endsWith("adresa začíná bbbbbbbb)") && two.getValue(other).endsWith("adresa začíná cccccccc)"), two.toString())
        // No name at all: the address, which nobody chose.
        assertEquals("bbbbbbbb", withPassedOnMembers(contacts, listOf(passedOn(stranger, " ")), words).single { it.identity == stranger }.displayName)
        // A name over several lines is one line.
        val lines = withPassedOnMembers(contacts, listOf(passedOn(stranger, "Karel\nMáma")), words).single { it.identity == stranger }.displayName
        assertTrue('\n' !in lines)
    }

    @Test
    fun `the guardian's notice about new circle members marks a name the circle's admin gave (13)`() {
        val labels = noticedMemberLabels(listOf(NoticedMember(mom, "Cizí"), NoticedMember(stranger, "Máma"), NoticedMember(other, null)), contacts)
        assertEquals(GivenNames.Own(mom, "Máma"), labels[0])
        val given = assertIs<GivenNames.Given>(labels[1], "the admin's name for a stranger is not the guardian's contact")
        assertEquals(Triple("Máma", "bbbbbbbb", true), Triple(given.name, given.shortId, given.lookalike))
        assertEquals(GivenNames.Unknown(other), labels[2])
    }

    @Test
    fun `the guardian's succession notice marks the names the child's phone wrote (14)`() {
        assertEquals(GivenNames.Own(mom, "Máma"), successionNameLabel(contacts, mom, "Babička"))
        val new = assertIs<GivenNames.Given>(successionNameLabel(contacts, stranger, "Máma"), "the child's name for an unknown identity is marked")
        assertEquals("Máma" to "bbbbbbbb", new.name to new.shortId)
        assertEquals(GivenNames.Unknown(stranger), successionNameLabel(contacts, stranger, ""))
    }
}
