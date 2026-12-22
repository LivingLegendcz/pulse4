package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.ProtocolLimits
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Eighth audit, finding 7, its second half: "there is no retry or resend path for a REVOKED link". The message that
 * ends a family link is sent once. When it never arrives (the child's phone was away for longer than the message is
 * kept, the contact was deleted and its key given up first, or the child restored an older backup), the child's
 * phone kept a guardian that refused everything, for good: its sharing stayed blocked and its requests kept going
 * to the former guardian. Now the guardian's phone says it again when the child turns to it.
 */
class EndedLinkReminderTest : ConsentWorld() {
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun revokes(from: Party, to: Party) =
        from.db.outbox().all().filter { it.kind == Kinds.FAMILY_LINK_REVOKE && it.recipient == to.id }.sortedBy { it.createdAtMs }

    private fun status(p: Party, l: FamilyLink) = p.share.familyLinks().single { it.id == l.id }.status

    private fun requests(child: Party) = child.share.consent.items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.SHARE_GRANT }

    /**
     * Hands the child's queued requests to the guardian's phone; the answers go back to the child's queue. Then the
     * guardian's phone does what its transport does after every message it answered (`afterReceive`).
     */
    private fun ask(child: Party, guardian: Party, at: Long): List<Outcome> =
        deliver(child, guardian, at).also { guardian.share.drainPendingRevokes(at) }

    /**
     * The guardian ended the link more than a month ago, while the child's phone was away, and the message was given
     * up unread after the time such messages are kept. The child's phone is back now.
     */
    private fun endedWhileTheChildWasAway(child: Party, guardian: Party): FamilyLink {
        val then = now - ProtocolLimits().controlTtlMs - 2 * day
        val l = link(child, guardian, then)
        guardian.share.revokeFamilyLink(l.id, then + 10).getOrThrow()
        guardian.outbox.expireStale(now - hour)
        assertEquals(
            listOf(DeliveryState.EXPIRED_NEEDS_SNAPSHOT.name to OutboxManager.CONTROL_TTL_EXPIRED),
            revokes(guardian, child).map { it.state to it.lastError }, "precondition: the message that ended the link was given up",
        )
        assertEquals(FamilyLinkStatus.REVOKED, status(guardian, l), "precondition")
        assertEquals(FamilyLinkStatus.VERIFIED, status(child, l), "precondition: the child's phone still counts on the guardian")
        return l
    }

    @Test
    fun `a child that still asks a guardian who ended the link is told again and lets the link go`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = endedWhileTheChildWasAway(child, guardian)
        val later = now + 1
        // The child wants to share something and its phone asks the guardian it still believes in.
        requestApproval(child, grant(child, "g1"))
        assertEquals(listOf(ConsentStatus.PENDING), requests(child).map { it.status }, "precondition")

        val answers = ask(child, guardian, later)

        assertEquals(listOf(RejectReason.NOT_PERMITTED), answers.map { assertIs<Outcome.Rejected>(it).reason }, "the request is refused as before")
        assertEquals(emptyList(), guardian.share.pendingGuardianInboxNow(), "the former guardian gets nothing to decide")
        val again = revokes(guardian, child).last()
        assertEquals(DeliveryState.QUEUED.name, again.state, "the end of the link is said once more: ${revokes(guardian, child).map { it.state }}")

        deliver(guardian, child, later + 1)

        assertEquals(FamilyLinkStatus.REVOKED, status(child, l), "the child's phone still counts on a guardian that refuses everything")
        assertEquals(DeliveryState.ACKED.name, revokes(guardian, child).last().state)
        assertEquals(listOf(ConsentStatus.REVOKED), requests(child).map { it.status }, "the request to the former guardian is not left waiting")
        // Nothing more goes to the former guardian, whatever the child's phone re-sends later.
        child.share.planAndEnqueue(later + 2 * hour)
        assertEquals(emptyList(), child.outbox.due(later + 2 * hour).filter { it.recipient == guardian.id }.map { it.kind })
    }

    @Test
    fun `the end of a link is not said twice while the first message is on its way`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        requestApproval(child, grant(child, "g1"))
        // The guardian ends the link; its message has not reached the child yet when the child's request arrives.
        guardian.share.revokeFamilyLink(l.id, now + 10).getOrThrow()

        val answers = ask(child, guardian, now + 11)

        assertIs<Outcome.Rejected>(answers.single())
        assertEquals(listOf(DeliveryState.QUEUED.name), revokes(guardian, child).map { it.state }, "one message says it; a second one would say nothing new")
        deliver(guardian, child, now + 12)
        assertEquals(FamilyLinkStatus.REVOKED, status(child, l))
    }

    /** The child's request once more under a new id, as a phone that never learnt about the end would send it. */
    private fun sameRequestAgain(child: Party, guardian: Party, wire: ByteArray, id: String, at: Long): Outcome {
        val copied = Wire.json.decodeFromString(GuardianConsentRequest.serializer(), Wire.decode(wire)!!.payload)
        val again = copied.copy(requestId = id, nonce = "%032x".format(id.hashCode().toLong() and 0xffffffffL))
        val msg = MessageBuilder(child.id).build(
            guardian.id, Kinds.GUARDIAN_CONSENT_REQUEST, "consent_request", again.requestId, again.permissionVersion,
            Wire.json.encodeToString(GuardianConsentRequest.serializer(), again), at,
        )
        return guardian.receiver.receive(child.id, Wire.encode(msg), at).also { guardian.share.drainPendingRevokes(at) }
    }

    @Test
    fun `a child that keeps asking does not get a pile of messages`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = endedWhileTheChildWasAway(child, guardian)
        val later = now + 1
        requestApproval(child, grant(child, "g1"))
        val request = child.outbox.due(later).single { it.recipient == guardian.id && it.kind == Kinds.GUARDIAN_CONSENT_REQUEST }.wire
        ask(child, guardian, later)
        assertEquals(2, revokes(guardian, child).size, "precondition: the first request was answered with the end of the link")

        // More requests arrive before that message left the guardian's phone.
        assertIs<Outcome.Rejected>(sameRequestAgain(child, guardian, request, "again-1", later + 60_000L))
        assertIs<Outcome.Rejected>(sameRequestAgain(child, guardian, request, "again-2", later + 120_000L))
        assertEquals(2, revokes(guardian, child).size, "one message is on its way; more of them would say nothing new")

        // The child's phone takes it. A request that crossed it on the way changes nothing.
        deliver(guardian, child, later + 180_000L)
        assertEquals(FamilyLinkStatus.REVOKED, status(child, l))
        assertIs<Outcome.Rejected>(sameRequestAgain(child, guardian, request, "again-3", later + 10 * 60_000L))
        assertEquals(2, revokes(guardian, child).size, "the child's phone has just confirmed it")

        // An hour later the child's phone asks again all the same (it went back to an older backup): it is told again.
        assertIs<Outcome.Rejected>(sameRequestAgain(child, guardian, request, "again-4", later + hour + 60_000L))
        assertEquals(3, revokes(guardian, child).size)
        assertEquals(DeliveryState.QUEUED.name, revokes(guardian, child).last().state)
    }

    @Test
    fun `a reminder that was lost as well does not stop the next one`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        val l = endedWhileTheChildWasAway(child, guardian)
        val later = now + 1
        requestApproval(child, grant(child, "g1"))
        ask(child, guardian, later)
        guardian.outbox.cancelForRecipient(child.id)
        assertEquals(DeliveryState.CANCELLED.name, revokes(guardian, child).last().state, "precondition: the reminder was given up")

        requestApproval(child, grant(child, "g2"))
        ask(child, guardian, later + 60_000L)

        assertEquals(DeliveryState.QUEUED.name, revokes(guardian, child).last().state)
        deliver(guardian, child, later + 120_000L)
        assertEquals(FamilyLinkStatus.REVOKED, status(child, l))
    }

    /**
     * The older case of the same kind: the child cancelled its request while the parent accepted it. The child's
     * phone refuses the acceptance and was meant to say again that it cancelled, in case its first message was lost.
     * It queued that message inside the transaction of the refusal, which is rolled back, so nothing ever went out
     * and the parent's phone kept a verified child.
     */
    @Test
    fun `a child's cancellation that was lost is said again when the parent's acceptance arrives`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        child.knows(guardian); guardian.knows(child)
        assertTrue(child.share.declareAge(AgeState.MINOR, now))
        val l = child.share.sendChildFamilyLinkRequest(guardian.contact(), now).getOrThrow()
        assertTrue(deliver(child, guardian, now).all { it is Outcome.Applied })
        // The child cancels; that message is lost. The guardian accepts meanwhile.
        assertTrue(child.share.revokeFamilyLink(l.id, now + 1).isSuccess)
        child.outbox.cancelForRecipient(guardian.id)
        assertEquals(listOf(DeliveryState.CANCELLED.name), revokes(child, guardian).map { it.state }, "precondition: the cancellation never left")
        assertNotNull(guardian.share.respondFamilyLink(l.id, accept = true, now + 1))
        assertEquals(FamilyLinkStatus.VERIFIED, status(guardian, l), "precondition: the parent's phone has a verified child")

        val answers = deliver(guardian, child, now + 2)
        child.share.drainPendingRevokes(now + 2)

        assertEquals(listOf(RejectReason.NOT_PERMITTED), answers.map { assertIs<Outcome.Rejected>(it).reason })
        assertEquals(DeliveryState.QUEUED.name, revokes(child, guardian).last().state, "the cancellation is not said again: ${revokes(child, guardian).map { it.state }}")
        assertTrue(deliver(child, guardian, now + 3).all { it is Outcome.Applied })
        assertEquals(FamilyLinkStatus.REVOKED, status(guardian, l), "the parent's phone kept a verified child that had cancelled")
        assertEquals(FamilyLinkStatus.REVOKED, status(child, l))
    }

    @Test
    fun `a contact that was never this phone's child gets no such message`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val stranger = Party("stranger", 3)
        endedWhileTheChildWasAway(child, guardian)
        val later = now + 1
        guardian.knows(stranger)
        requestApproval(child, grant(child, "g1"))
        // The stranger sends the same kind of request in its own name: it names this phone as its guardian.
        val real = child.outbox.due(later).single { it.recipient == guardian.id && it.kind == Kinds.GUARDIAN_CONSENT_REQUEST }
        val copied = Wire.json.decodeFromString(GuardianConsentRequest.serializer(), Wire.decode(real.wire)!!.payload)
        val forged = copied.copy(childId = stranger.id, requestId = "forged-1", nonce = "ab".repeat(16))
        val msg = MessageBuilder(stranger.id).build(
            guardian.id, Kinds.GUARDIAN_CONSENT_REQUEST, "consent_request", forged.requestId, forged.permissionVersion,
            Wire.json.encodeToString(GuardianConsentRequest.serializer(), forged), later,
        )

        val outcome = guardian.receiver.receive(stranger.id, Wire.encode(msg), later)
        guardian.share.drainPendingRevokes(later)

        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(outcome).reason)
        assertTrue(revokes(guardian, stranger).isEmpty(), "nothing about family links goes to somebody who never had one here")
        assertEquals(1, revokes(guardian, child).size, "and the stranger's request tells the real child nothing either")
    }
}
