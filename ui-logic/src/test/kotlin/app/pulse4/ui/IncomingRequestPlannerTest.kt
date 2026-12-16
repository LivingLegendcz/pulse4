package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** H2-03: oznámení o žádostech, které čekají na uživatele. Každá žádost se ohlásí jednou a zmizí, když se vyřídí. */
class IncomingRequestPlannerTest {
    private val family = IncomingRequest(RequestKind.FAMILY_LINK, "link-1", from = "Dítě")
    private val pairing = IncomingRequest(RequestKind.PAIRING, "abcd", from = "Anna")
    private val handover = IncomingRequest(RequestKind.ADMIN_HANDOVER, "circle-1@5", from = "Petr", subject = "Rodina")
    private val all = RequestKind.entries.toSet()

    @Test
    fun `a new request is announced once and not again on the next check`() {
        val first = IncomingRequestPlanner.reconcile(listOf(family, pairing), all, emptyList())
        assertEquals(listOf(family, pairing), first.post)
        assertTrue(first.cancel.isEmpty())

        val second = IncomingRequestPlanner.reconcile(listOf(family, pairing), all, first.shown)
        assertTrue(second.post.isEmpty(), "already announced: ${second.post}")
        assertEquals(first.shown, second.shown)
    }

    @Test
    fun `a request that was handled loses its notification`() {
        val shown = IncomingRequestPlanner.reconcile(listOf(family, pairing), all, emptyList()).shown
        val plan = IncomingRequestPlanner.reconcile(listOf(pairing), all, shown)
        assertEquals(listOf(family.tag), plan.cancel)
        assertEquals(listOf(pairing.tag), plan.shown)
    }

    @Test
    fun `a source that could not be read does not cancel the notifications of its kinds`() {
        val shown = IncomingRequestPlanner.reconcile(listOf(family, handover), all, emptyList()).shown
        // The circle source failed this time: only the family kinds are known.
        val plan = IncomingRequestPlanner.reconcile(listOf(family), setOf(RequestKind.FAMILY_LINK), shown)
        assertTrue(plan.cancel.isEmpty(), "handover notice was cancelled: ${plan.cancel}")
        assertEquals(shown, plan.shown)
    }

    @Test
    fun `a request the system did not show is announced on the next check`() {
        val plan = IncomingRequestPlanner.reconcile(listOf(family), all, emptyList())
        val shown = IncomingRequestPlanner.notPosted(plan, failed = listOf(family))
        assertTrue(shown.isEmpty())
        assertEquals(listOf(family), IncomingRequestPlanner.reconcile(listOf(family), all, shown).post)
    }

    @Test
    fun `a request announced directly is not announced twice and can be withdrawn`() {
        val proposal = IncomingRequest(RequestKind.PLAN_PROPOSAL, "proposal-7", from = "Trenér", subject = "Jaro")
        val first = IncomingRequestPlanner.announce(proposal, emptyList())
        assertEquals(listOf(proposal), first.post)
        assertTrue(IncomingRequestPlanner.announce(proposal, first.shown).post.isEmpty())
        // Plan proposals have no source here: a check of the other kinds leaves the notice alone.
        assertTrue(IncomingRequestPlanner.reconcile(emptyList(), all - RequestKind.PLAN_PROPOSAL, first.shown).cancel.isEmpty())

        val withdrawn = IncomingRequestPlanner.withdraw(RequestKind.PLAN_PROPOSAL, "proposal-7", first.shown)
        assertEquals(listOf(proposal.tag), withdrawn.cancel)
        assertTrue(withdrawn.shown.isEmpty())
    }

    @Test
    fun `the remembered notices survive a restart and junk in the stored value is ignored`() {
        val shown = IncomingRequestPlanner.reconcile(listOf(family, pairing, handover), all, emptyList()).shown
        val stored = IncomingRequestPlanner.encode(shown)
        assertEquals(shown, IncomingRequestPlanner.decode(stored))
        val junk = listOf("garbage", family.tag, "NOT_A_KIND:x", "").joinToString("\n")
        assertEquals(listOf(family.tag), IncomingRequestPlanner.decode(junk))
        assertTrue(IncomingRequestPlanner.decode(null).isEmpty())
    }

    @Test
    fun `the list of remembered notices stays bounded`() {
        val many = (1..IncomingRequestPlanner.MAX_SHOWN + 50).map { IncomingRequest(RequestKind.CIRCLE_INVITATION, "c$it") }
        val plan = IncomingRequestPlanner.reconcile(many, all, emptyList())
        assertEquals(IncomingRequestPlanner.MAX_SHOWN, plan.shown.size)
        assertEquals(many.last().tag, plan.shown.last())
    }

    @Test
    fun `a key cannot break the stored list or pose as another kind`() {
        val odd = IncomingRequest(RequestKind.PAIRING, "ab\ncd")
        assertEquals("PAIRING:abcd", odd.tag)
        assertEquals(RequestKind.PAIRING, IncomingRequestPlanner.kindOf(odd.tag))
        val shown = IncomingRequestPlanner.reconcile(listOf(odd), all, emptyList()).shown
        assertEquals(shown, IncomingRequestPlanner.decode(IncomingRequestPlanner.encode(shown)))
    }

    @Test
    fun `the banner counts what the requests tab shows, each request once`() {
        val invite = IncomingRequest(RequestKind.CIRCLE_INVITATION, "circle-2", subject = "Běh")
        val proposal = IncomingRequest(RequestKind.PLAN_PROPOSAL, "p1")
        // Invitations live in the circles screen and proposals in training: the banner opens the requests tab.
        assertEquals(3, IncomingRequestPlanner.bannerCount(listOf(family, pairing, handover, invite, proposal, family)))
        assertTrue(RequestKind.entries.filter { it.route == REQUESTS_ROUTE }.containsAll(listOf(RequestKind.FAMILY_LINK, RequestKind.PAIRING)))
    }
}
