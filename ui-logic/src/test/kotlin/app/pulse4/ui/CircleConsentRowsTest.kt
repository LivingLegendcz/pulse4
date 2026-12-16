package app.pulse4.ui

import app.pulse4.sharing.Group
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CircleConsentRowsTest {
    private fun circle(id: String, members: Set<String>, version: Long = 1, dissolved: Boolean = false) =
        Group(id, "Kruh $id", "admin", "admin", members, version, admins = setOf("admin"), dissolved = dissolved)

    @Test
    fun `a circle with a waiting change is one row that asks about the newest copy`() {
        val stored = circle("c1", setOf("admin", "kid"))
        val head = circle("c1", setOf("admin", "kid", "coach"), version = 2)
        val rows = CircleConsentRows.build("kid", listOf(stored), listOf(CircleConsentRows.Waiting(head, "admin")), emptySet())
        assertEquals(1, rows.size)
        assertEquals(CircleConsentRows.Kind.CHANGE_WAITING, rows.single().kind)
        assertEquals(2L, rows.single().group.version)
        assertTrue(rows.single().canAsk)
    }

    @Test
    fun `an invitation shows its sender and a plain membership does not`() {
        val rows = CircleConsentRows.build(
            "kid",
            listOf(circle("c1", setOf("admin", "kid"))),
            listOf(CircleConsentRows.Waiting(circle("c2", setOf("admin", "kid")), "admin")),
            emptySet(),
        )
        assertEquals(listOf(CircleConsentRows.Kind.MEMBER, CircleConsentRows.Kind.INVITATION), rows.map { it.kind })
        assertEquals(listOf(null, "admin"), rows.map { it.inviterId })
    }

    @Test
    fun `a circle the guardian took away is shown without a request button and other left circles are hidden`() {
        val revoked = circle("c1", setOf("admin"))
        val leftByChoice = circle("c2", setOf("admin"))
        val gone = circle("c3", emptySet(), dissolved = true)
        val rows = CircleConsentRows.build("kid", listOf(revoked, leftByChoice, gone), emptyList(), setOf("c1", "c3"))
        assertEquals(listOf("c1"), rows.map { it.group.id })
        assertEquals(CircleConsentRows.Kind.LEFT, rows.single().kind)
        assertFalse(rows.single().canAsk)
    }

    @Test
    fun `a new invitation to a circle the child left is an invitation again`() {
        val left = circle("c1", setOf("admin"))
        val again = circle("c1", setOf("admin", "kid"), version = 2)
        val rows = CircleConsentRows.build("kid", listOf(left), listOf(CircleConsentRows.Waiting(again, "admin")), setOf("c1"))
        assertEquals(CircleConsentRows.Kind.INVITATION, rows.single().kind)
        assertEquals("admin", rows.single().inviterId)
    }
}
