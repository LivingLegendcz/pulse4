package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** H2-12: rodič nezakládá další vazbu se stejným dítětem, když už jedna čeká nebo platí. */
class ParentRequestStateTest {
    private val parent = "parent"
    private val child = "child"

    private fun link(id: String, status: FamilyLinkStatus, initiator: String = parent, createdAtMs: Long = 1L) = FamilyLink(
        id = id, parentId = parent, childId = child, status = status, childAgeProfile = AgeProfile.MINOR,
        createdAtMs = createdAtMs, initiatorId = initiator,
    )

    @Test
    fun `without any link the request is new`() {
        assertEquals(ParentRequestState.NEW, FamilyLinkPolicy.parentRequestState(emptyList(), parent, child))
        assertNull(FamilyLinkPolicy.openLinkBetween(emptyList(), parent, child))
    }

    @Test
    fun `an ended or refused link does not block a new request`() {
        val links = listOf(link("a", FamilyLinkStatus.REJECTED), link("b", FamilyLinkStatus.REVOKED))
        assertEquals(ParentRequestState.NEW, FamilyLinkPolicy.parentRequestState(links, parent, child))
    }

    @Test
    fun `the own waiting request is sent again instead of a new one`() {
        val links = listOf(link("a", FamilyLinkStatus.PENDING))
        assertEquals(ParentRequestState.WAITING_FOR_THEM, FamilyLinkPolicy.parentRequestState(links, parent, child))
        assertEquals("a", FamilyLinkPolicy.openLinkBetween(links, parent, child)?.id)
    }

    @Test
    fun `a request the child already sent is confirmed, not answered with another request`() {
        val links = listOf(link("a", FamilyLinkStatus.PENDING, initiator = child))
        assertEquals(ParentRequestState.WAITING_FOR_ME, FamilyLinkPolicy.parentRequestState(links, parent, child))
    }

    @Test
    fun `a verified link wins over leftovers of earlier duplicate requests`() {
        val links = listOf(
            link("old-pending", FamilyLinkStatus.PENDING, createdAtMs = 5L),
            link("verified", FamilyLinkStatus.VERIFIED, createdAtMs = 1L),
        )
        assertEquals(ParentRequestState.LINKED, FamilyLinkPolicy.parentRequestState(links, parent, child))
        assertEquals("verified", FamilyLinkPolicy.openLinkBetween(links, parent, child)?.id)
    }

    @Test
    fun `links of other parents or children do not count`() {
        val other = listOf(
            link("x", FamilyLinkStatus.VERIFIED).copy(parentId = "someone-else"),
            link("y", FamilyLinkStatus.PENDING).copy(childId = "other-child"),
        )
        assertEquals(ParentRequestState.NEW, FamilyLinkPolicy.parentRequestState(other, parent, child))
    }
}
