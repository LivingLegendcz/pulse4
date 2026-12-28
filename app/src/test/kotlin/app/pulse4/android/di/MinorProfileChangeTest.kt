package app.pulse4.android.di

import app.pulse4.sharing.Category
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ShareGrant
import app.pulse4.ui.GrantEditor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A minor edits the global share profile (Settings). An edit is a new version of the same grant: what it takes away
 * applies at once, what it adds waits for the guardian, and the approval replaces the old grant instead of adding a
 * second one. The calls are the ones the sharing page of Settings makes (a fresh grant id on every save).
 */
class MinorProfileChangeTest : ConsentWorld() {
    private val a = "contact-a"
    private val b = "contact-b"
    private val both = setOf(Category.SLEEP, Category.HEART_RATE)

    private fun profile(child: Party, id: String, existing: List<ShareGrant>, categories: Set<Category>, to: Set<String>, at: Long) =
        GrantEditor.buildGlobalGrant(
            id = id, ownerId = child.id, existingDirectGrants = existing, selectedCategories = categories,
            selectedRecipients = to, today = today, nowMs = at,
        )!!

    private fun approvedFirstProfile(child: Party, guardian: Party): List<ShareGrant> {
        val p1 = profile(child, "p1", emptyList(), both, setOf(a), now)
        assertIs<ConsentPendingException>(child.share.saveGlobalDirectProfile(p1, emptyList(), now + 5).exceptionOrNull())
        approveAll(child, guardian, now + 6)
        return GrantEditor.directGrants(child.share.grants(), child.id).also { assertEquals(listOf("p1"), it.map { g -> g.id }) }
    }

    private fun sharesHeartRate(child: Party, at: Long) =
        child.share.effectiveGrants(at).any { g -> g.fields.any { it.category == Category.HEART_RATE } }

    @Test
    fun `an edit that adds a recipient and drops a category narrows at once and the approval replaces the grant`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        val direct1 = approvedFirstProfile(child, guardian)

        val p2 = profile(child, "p2", direct1, setOf(Category.SLEEP), setOf(a, b), now + 20)
        val asked = child.share.saveGlobalDirectProfile(p2, direct1, now + 20).exceptionOrNull()
        assertIs<ConsentPendingException>(asked)
        // the category the child switched off stops now, not after the guardian's answer
        assertFalse(sharesHeartRate(child, now + 21))
        assertEquals(setOf(a), child.share.effectiveGrants(now + 21).single().recipients)
        // the guardian is asked about a change of the same grant, with the approved terms as the baseline
        assertEquals("p1", asked.request.subjectId)
        assertNotNull(asked.request.baseline)
        assertEquals(2L, asked.request.permissionVersion)

        approveAll(child, guardian, now + 22)
        val direct2 = GrantEditor.directGrants(child.share.grants(), child.id)
        assertEquals(listOf("p1"), direct2.map { it.id })
        assertEquals(setOf(a, b), direct2.single().recipients)
        assertFalse(sharesHeartRate(child, now + 30))
        assertFalse(GrantEditor.hasIncompatibleDirectGrants(direct2), "the editor stays usable")
        assertEquals(listOf("p1"), child.share.effectiveGrants(now + 30).map { it.id })
    }

    @Test
    fun `a narrowing saved while a widening waits is not undone by a late approval`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        val direct1 = approvedFirstProfile(child, guardian)
        val p2 = profile(child, "p2", direct1, both, setOf(a, b), now + 20)
        assertIs<ConsentPendingException>(child.share.saveGlobalDirectProfile(p2, direct1, now + 20).exceptionOrNull())
        val p3 = profile(child, "p3", direct1, setOf(Category.SLEEP), setOf(a), now + 30)
        assertEquals("p1", child.share.saveGlobalDirectProfile(p3, direct1, now + 30).getOrThrow()?.id)
        assertEquals(0, child.share.consent.items(ConsentRole.CHILD_OUT).count { it.status == ConsentStatus.PENDING })
        approveAll(child, guardian, now + 40)
        assertFalse(sharesHeartRate(child, now + 50))
        assertEquals(setOf(a), child.share.effectiveGrants(now + 50).single().recipients)
    }

    @Test
    fun `saving the same widening twice keeps one request`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        val direct1 = approvedFirstProfile(child, guardian)
        val first = child.share.saveGlobalDirectProfile(profile(child, "p2", direct1, both, setOf(a, b), now + 20), direct1, now + 20)
        val second = child.share.saveGlobalDirectProfile(profile(child, "p3", direct1, both, setOf(a, b), now + 21), direct1, now + 21)
        assertEquals(
            (first.exceptionOrNull() as ConsentPendingException).request.requestId,
            (second.exceptionOrNull() as ConsentPendingException).request.requestId,
        )
        assertEquals(1, child.share.consent.items(ConsentRole.CHILD_OUT).count { it.status == ConsentStatus.PENDING })
    }

    @Test
    fun `a profile with nothing in common ends the old sharing now and asks for a new grant`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian)
        val direct1 = approvedFirstProfile(child, guardian)
        val p2 = profile(child, "p2", direct1, both, setOf(b), now + 20)
        val asked = child.share.saveGlobalDirectProfile(p2, direct1, now + 20).exceptionOrNull()
        assertIs<ConsentPendingException>(asked)
        child.share.drainPendingRevokes(now + 21)
        assertTrue(child.share.effectiveGrants(now + 22).isEmpty())
        assertEquals("p2", asked.request.subjectId)
        approveAll(child, guardian, now + 23)
        assertEquals(setOf(b), child.share.effectiveGrants(now + 30).single().recipients)
    }
}
