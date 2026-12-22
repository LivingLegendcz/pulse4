package app.pulse4.android.di

import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.ContactHello
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 2026-12 (32, 42): deleting a contact while one of its messages is being received. Real databases and the
 * production handlers; the interleaving is forced at the two points where the receive path and the deletion can
 * cross, so the result does not depend on thread timing.
 */
class ContactRemovalRaceTest : ConsentWorld() {
    /** The receive transaction of [owner] starts only after [before] has run (once). */
    private fun receiverWhoseTransactionWaitsFor(owner: Party, before: () -> Unit): Receiver {
        val real = RoomReceiverStore(owner.db)
        var fired = false
        val store = object : ReceiverStore by real {
            override fun <T> inTransaction(block: () -> T): T {
                if (!fired) {
                    fired = true
                    before()
                }
                return real.inTransaction(block)
            }
        }
        return Receiver(
            selfId = owner.id,
            store = store,
            handlers = BuiltInHandlers.all() + buildGuardianConsentHandlers(owner.share),
            ackSink = AckSink { from, ack -> owner.outbox.onAck(from, ack) },
            builder = MessageBuilder(owner.id),
        )
    }

    /** Data access of a phone whose next transaction, once [ready] holds, is preceded by [inject] (once). */
    private class Interleaved(
        private val inner: PulseDataAccess,
        private val ready: () -> Boolean,
        private val inject: () -> Unit,
    ) : PulseDataAccess by inner {
        var fired = false
            private set

        override fun <T> inTransaction(block: () -> T): T {
            if (!fired && ready()) {
                fired = true
                inject()
            }
            return inner.inTransaction(block)
        }
    }

    private fun Party.shareOver(data: PulseDataAccess) = ShareService(
        data = data,
        settings = RealShareSettingsAccess(settings),
        outbox = outbox,
        sentLedger = RoomSentLedger(db),
        recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
        selfIdProvider = { id },
        signDetached = { E2eeCrypto.signDetached(priv, it) },
    )

    private fun pair(): Pair<Party, Party> {
        val alice = Party("alice", 1)
        val bob = Party("bob", 2)
        alice.knows(bob)
        bob.knows(alice)
        assertTrue(bob.share.declareAge(AgeState.ADULT, now))
        return alice to bob
    }

    private fun Party.linkRequestFor(child: Party): ByteArray {
        share.sendFamilyLinkRequest(child.id, AgeProfile.MINOR, now)
        return outbox.due(now + 1).single { it.recipient == child.id && it.kind == Kinds.FAMILY_LINK_REQUEST }.wire
    }

    private fun Party.upsertFor(recipient: Party): ByteArray =
        Wire.encode(MessageBuilder(id).build(recipient.id, Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 1, """{"d":1}""", now))

    private fun Party.requestsFrom(other: Party) = db.pendingRequests().allNow().filter { it.fromId == other.id }

    @Test
    fun `shared data whose contact was deleted before the receive transaction is not stored`() {
        val (alice, bob) = pair()
        val receiver = receiverWhoseTransactionWaitsFor(alice) { alice.share.deleteContact(bob.id, now + 2).getOrThrow() }

        val outcome = receiver.receive(bob.id, bob.upsertFor(alice), now + 2)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack, "a deleted contact gets no answer")
        assertTrue(alice.db.inbox().allReceivedNow().none { it.author == bob.id }, "data of the deleted contact was stored")
        assertNull(alice.db.inbox().lastReceived(bob.id), "a receipt was written for a message that was not applied")
    }

    @Test
    fun `a family link request whose contact was deleted before the receive transaction leaves nothing to answer`() {
        val (alice, bob) = pair()
        val wire = bob.linkRequestFor(alice)
        val receiver = receiverWhoseTransactionWaitsFor(alice) { alice.share.deleteContact(bob.id, now + 2).getOrThrow() }

        val outcome = receiver.receive(bob.id, wire, now + 2)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertTrue(alice.share.familyLinks().isEmpty(), "a link with the deleted contact: ${alice.share.familyLinks()}")
        assertTrue(alice.requestsFrom(bob).isEmpty(), "a request of the deleted contact waits for an answer")
    }

    @Test
    fun `a request received between the clean-up and the deletion of the contact row is cleaned up too`() {
        val (alice, bob) = pair()
        val wire = bob.linkRequestFor(alice)
        // Not a kept kind and not tied to a grant: it is cancelled only after the first clean-up pass has finished.
        alice.outbox.enqueue(ContactHello.message(alice.id, alice.pubB64, "Alice", bob.id, now))
        val firstPassDone = {
            alice.db.outbox().all().any { it.kind == Kinds.CONTACT_HELLO && it.recipient == bob.id && it.state == DeliveryState.CANCELLED.name }
        }
        var received: Outcome? = null
        val data = Interleaved(RoomPulseDataAccess(alice.db), firstPassDone) {
            assertEquals(1, alice.db.contacts().count(bob.id), "the injection must hit the window before the contact row is deleted")
            received = alice.receiver.receive(bob.id, wire, now + 2)
        }

        alice.shareOver(data).deleteContact(bob.id, now + 2).getOrThrow()

        assertTrue(data.fired, "the deletion never opened its transaction")
        assertIs<Outcome.Applied>(received, "the request arrived while its sender still was a contact")
        assertEquals(0, alice.db.contacts().count(bob.id))
        assertEquals(
            listOf(FamilyLinkStatus.REVOKED), alice.share.familyLinks().map { it.status },
            "the link request of the deleted contact is still open",
        )
        assertTrue(alice.requestsFrom(bob).none { it.status == "PENDING" }, "still actionable: ${alice.requestsFrom(bob)}")
    }

    @Test
    fun `shared data received between the clean-up and the deletion of the contact row is wiped with the rest`() {
        val (alice, bob) = pair()
        alice.outbox.enqueue(ContactHello.message(alice.id, alice.pubB64, "Alice", bob.id, now))
        val firstPassDone = {
            alice.db.outbox().all().any { it.kind == Kinds.CONTACT_HELLO && it.recipient == bob.id && it.state == DeliveryState.CANCELLED.name }
        }
        var received: Outcome? = null
        val data = Interleaved(RoomPulseDataAccess(alice.db), firstPassDone) {
            received = alice.receiver.receive(bob.id, bob.upsertFor(alice), now + 2)
        }

        alice.shareOver(data).deleteContact(bob.id, now + 2).getOrThrow()

        assertIs<Outcome.Applied>(received)
        assertTrue(alice.db.inbox().allReceivedNow().none { it.author == bob.id }, "data of the deleted contact survived")
    }

    @Test
    fun `an acknowledgement that crosses the deletion is still taken while removal requests wait`() {
        val (alice, bob) = pair()
        assertTrue(alice.share.declareAge(AgeState.ADULT, now))
        // Alice asked Bob for a family link; deleting Bob revokes it and the revocation has to reach him.
        alice.share.sendFamilyLinkRequest(bob.id, AgeProfile.ADULT, now)
        val request = alice.outbox.due(now + 1).single { it.recipient == bob.id && it.kind == Kinds.FAMILY_LINK_REQUEST }
        val ack = MessageBuilder(bob.id).build(
            alice.id, Kinds.ACK, "ack", "x", 0,
            Wire.json.encodeToString(app.pulse4.sync.Ack.serializer(), app.pulse4.sync.Ack("no-such-event", app.pulse4.sync.Ack.Status.ACCEPTED)),
            now + 2,
        )
        val receiver = receiverWhoseTransactionWaitsFor(alice) { alice.share.deleteContact(bob.id, now + 2).getOrThrow() }

        val outcome = receiver.receive(bob.id, Wire.encode(ack), now + 2)

        assertIs<Outcome.AckProcessed>(outcome, "the deletion and its clean-up marker must be one step for the receiver")
        assertTrue(
            alice.db.outbox().all().any { it.kind == Kinds.FAMILY_LINK_REVOKE && it.recipient == bob.id && it.state == DeliveryState.QUEUED.name },
            "the revocation for the deleted contact is not waiting: ${alice.db.outbox().all().map { it.kind to it.state }}",
        )
        assertEquals(DeliveryState.CANCELLED.name, alice.db.outbox().all().single { it.eventId == request.eventId }.state)
    }
}
