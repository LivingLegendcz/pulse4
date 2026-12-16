package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLinkPolicy
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.ParentRequestState
import app.pulse4.sync.Kinds
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * H2-12: rodič, který klepne na „Odeslat žádost“ dvakrát nebo ji pošle znovu, protože dítě zatím neodpovědělo,
 * nezakládá další vazby se stejným dítětem. Skutečné databáze a skutečný příjemce na obou stranách.
 */
class FamilyLinkRequestOnceTest : ConsentWorld() {
    private fun Party.linksWith(other: Party) = share.familyLinks().filter { it.parentId == id && it.childId == other.id }

    private fun Party.requestsFrom(other: Party): List<String> =
        db.pendingRequests().allNow().filter { it.kind == "FAMILY_LINK_REQUEST" && it.fromId == other.id }.map { it.id }

    private fun parentAndChild(): Pair<Party, Party> {
        val parent = Party("parent", 1)
        val child = Party("child", 2)
        parent.knows(child)
        child.knows(parent)
        assertTrue(parent.share.declareAge(AgeState.ADULT, now))
        return parent to child
    }

    @Test
    fun `a parent who taps send twice makes one link and the child gets one request`() {
        val (parent, child) = parentAndChild()
        val first = parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now)
        val second = parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now + 1)

        assertEquals(first.id, second.id, "the second tap must not create another link")
        assertEquals(listOf(first.id), parent.linksWith(child).map { it.id })
        assertEquals(ParentRequestState.WAITING_FOR_THEM, FamilyLinkPolicy.parentRequestState(parent.share.familyLinks(), parent.id, child.id))

        deliver(parent, child, now + 2)
        assertEquals(listOf(first.id), child.requestsFrom(parent), "the child must see one request, not one per tap")
    }

    @Test
    fun `sending again later repeats the waiting request instead of adding a link`() {
        val (parent, child) = parentAndChild()
        val link = parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now)
        // The child has not answered for an hour; the parent opens the dialog again and sends.
        assertEquals(link.id, parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now + HOUR).id)
        val queued = parent.outbox.due(now + HOUR + 1).filter { it.recipient == child.id && it.kind == Kinds.FAMILY_LINK_REQUEST }
        assertTrue(queued.isNotEmpty() && queued.all { it.objectId == link.id }, "only the waiting request goes out: $queued")

        deliver(parent, child, now + HOUR + 1)
        assertEquals(listOf(link.id), child.requestsFrom(parent), "the child sees the one waiting request")
        assertEquals(1, parent.linksWith(child).size)
    }

    @Test
    fun `two taps at the same moment still make one link`() {
        val (parent, child) = parentAndChild()
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val ids = (1..2).map { i -> pool.submit<String> { start.await(); parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now + i).id } }
        start.countDown()
        val results = ids.map { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, results.toSet().size, "both taps must return the same link: $results")
        assertEquals(1, parent.linksWith(child).size)
    }

    @Test
    fun `a parent whose child already asked or who is already linked does not start another link`() {
        val (parent, child) = parentAndChild()
        assertTrue(child.share.declareAge(AgeState.MINOR, now))
        val childAsked = child.share.sendChildFamilyLinkRequest(parentContactOf(parent), now + 1).getOrThrow()
        deliver(child, parent, now + 2)
        assertEquals(ParentRequestState.WAITING_FOR_ME, FamilyLinkPolicy.parentRequestState(parent.share.familyLinks(), parent.id, child.id))

        assertEquals(childAsked.id, parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now + 3).id)
        assertEquals(1, parent.linksWith(child).size)
        assertTrue(parent.outbox.due(now + 4).none { it.kind == Kinds.FAMILY_LINK_REQUEST }, "the parent must not answer with its own request")

        assertNotNull(parent.share.respondFamilyLink(childAsked.id, accept = true, nowMs = now + 5))
        assertEquals(ParentRequestState.LINKED, FamilyLinkPolicy.parentRequestState(parent.share.familyLinks(), parent.id, child.id))
        assertEquals(childAsked.id, parent.share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now + 6).id)
        assertEquals(listOf(FamilyLinkStatus.VERIFIED), parent.linksWith(child).map { it.status })
    }

    private fun parentContactOf(parent: Party): ContactRow = parent.contact()

    private companion object {
        const val HOUR = 3_600_000L
    }
}
