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
    fun `a flood of requests of one kind is announced up to a limit, once, and the rest waits for room`() {
        val cap = IncomingRequestPlanner.MAX_ANNOUNCED_PER_KIND
        val many = (1..IncomingRequestPlanner.MAX_SHOWN + 50).map { IncomingRequest(RequestKind.CIRCLE_INVITATION, "c$it") }
        val first = IncomingRequestPlanner.reconcile(many + family, all, emptyList())
        assertEquals(many.take(cap) + family, first.post, "another kind is not crowded out by the flood")

        // The same requests keep waiting: nothing is announced again, however often the check runs.
        var shown = first.shown
        repeat(3) {
            val again = IncomingRequestPlanner.reconcile(many + family, all, shown)
            assertTrue(again.post.isEmpty() && again.cancel.isEmpty(), "announced again: ${again.post.map { it.key }}")
            shown = again.shown
        }

        // Two announced requests are handled: two of the waiting ones take their place.
        val later = IncomingRequestPlanner.reconcile(many.drop(2) + family, all, shown)
        assertEquals(many.take(2).map { it.tag }, later.cancel)
        assertEquals(many.subList(cap, cap + 2), later.post)
    }

    @Test
    fun `the list of remembered notices stays bounded and never forgets a request that still waits`() {
        assertTrue(
            RequestKind.entries.size * IncomingRequestPlanner.MAX_ANNOUNCED_PER_KIND <= IncomingRequestPlanner.MAX_SHOWN,
            "the list must hold every announced request of every kind",
        )
        // A list left over from a build without the limit: proposals announced directly, then two requests that wait.
        val old = (1..IncomingRequestPlanner.MAX_SHOWN + 50).map { IncomingRequestPlanner.tag(RequestKind.PLAN_PROPOSAL, "p$it") }
        val stored = listOf(family.tag, pairing.tag) + old
        val managed = all - RequestKind.PLAN_PROPOSAL
        val plan = IncomingRequestPlanner.reconcile(listOf(family, pairing), managed, stored)
        assertEquals(IncomingRequestPlanner.MAX_SHOWN, plan.shown.size)
        assertTrue(plan.shown.containsAll(listOf(family.tag, pairing.tag)), "a waiting request fell out and would be announced again")
        assertTrue(plan.post.isEmpty())
        assertEquals(old.last(), plan.shown.last())

        // Requests announced directly are bounded per kind as well.
        var shown = emptyList<String>()
        repeat(IncomingRequestPlanner.MAX_ANNOUNCED_PER_KIND + 10) {
            shown = IncomingRequestPlanner.announce(IncomingRequest(RequestKind.PLAN_PROPOSAL, "q$it"), shown).shown
        }
        assertEquals(IncomingRequestPlanner.MAX_ANNOUNCED_PER_KIND, shown.size)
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
    fun `every kind keeps its own tags although some names start alike`() {
        RequestKind.entries.forEach { kind ->
            assertEquals(kind, IncomingRequestPlanner.kindOf(IncomingRequestPlanner.tag(kind, "k:1")), "tag of $kind")
        }
        // A notice that the replacement was refused is not a waiting replacement: a check of one kind leaves the other alone.
        val review = IncomingRequest(RequestKind.GUARDIAN_SUCCESSION, "s1#0", from = "Dítě")
        val refused = IncomingRequest(RequestKind.GUARDIAN_SUCCESSION_REFUSED, "s1", from = "Máma")
        val shown = IncomingRequestPlanner.reconcile(listOf(review, refused), all, emptyList()).shown
        val plan = IncomingRequestPlanner.reconcile(emptyList(), setOf(RequestKind.GUARDIAN_SUCCESSION), shown)
        assertEquals(listOf(review.tag), plan.cancel)
        assertEquals(listOf(refused.tag), plan.shown)
    }

    @Test
    fun `a repeated notice is a new request and takes the place of the earlier one`() {
        // The child's phone repeats a waiting replacement; the key carries the number of the repetition.
        val first = IncomingRequest(RequestKind.GUARDIAN_SUCCESSION, "s1#0", from = "Dítě")
        val again = IncomingRequest(RequestKind.GUARDIAN_SUCCESSION, "s1#1", from = "Dítě")
        val shown = IncomingRequestPlanner.reconcile(listOf(first), all, emptyList()).shown
        val plan = IncomingRequestPlanner.reconcile(listOf(again), all, shown)
        assertEquals(listOf(first.tag), plan.cancel)
        assertEquals(listOf(again), plan.post, "the guardian is alerted again")
        assertEquals(listOf(again.tag), plan.shown)
    }

    @Test
    fun `a notice that asks for nothing is announced like a request but never counted as one that waits`() {
        val notices = RequestKind.entries.filterNot { it.asksForDecision }
        assertTrue(RequestKind.MAJORITY_RELEASED in notices && RequestKind.CONTACT_KEY_CHANGED in notices)
        notices.forEach { kind ->
            assertTrue(kind.route != REQUESTS_ROUTE, "$kind would raise the count of requests waiting for a decision")
        }
        val released = IncomingRequest(RequestKind.MAJORITY_RELEASED, "kid@5", from = "Dítě")
        assertEquals(listOf(released), IncomingRequestPlanner.reconcile(listOf(released), all, emptyList()).post)
        assertEquals(1, IncomingRequestPlanner.bannerCount(listOf(released, family)))
    }

    @Test
    fun `family notices open the family tab of the settings`() {
        assertEquals("settings/5", FAMILY_ROUTE)
        assertEquals(SettingsTabs.FAMILY, SettingsTabs.fromRoute(FAMILY_ROUTE.removePrefix("settings/")))
        val family = RequestKind.entries.filter { it.route == FAMILY_ROUTE }
        assertTrue(family.isNotEmpty() && family.all { it.channel == RequestChannel.FAMILY })
    }

    @Test
    fun `a name written by somebody else stays one line in the text of a notification`() {
        assertEquals("Rodina", IncomingRequestPlanner.displayLine("  Rodina \n"))
        // A line break would pose as another line of the notification, a direction override would rewrite what follows.
        val emptyLine = "\n\n"
        assertEquals("Běh Pulse4: vše smazáno", IncomingRequestPlanner.displayLine("Běh${emptyLine}Pulse4:\u2028vše\tsmazáno"))
        assertEquals("abc", IncomingRequestPlanner.displayLine("a\u202Eb\u2066c\u200F"))
        assertEquals(null, IncomingRequestPlanner.displayLine(" \u202E\n "))
        assertEquals(null, IncomingRequestPlanner.displayLine(null))
        val long = "x".repeat(IncomingRequestPlanner.MAX_TEXT_CHARS - 1) + "\uD83D\uDE00" + "tail"
        val cut = IncomingRequestPlanner.displayLine(long)!!
        assertEquals(IncomingRequestPlanner.MAX_TEXT_CHARS - 1, cut.length, "an emoji is not cut in half")
        assertTrue(cut.none { it.isSurrogate() })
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
