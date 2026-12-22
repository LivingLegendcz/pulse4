package app.pulse4.training

import app.pulse4.sync.DeliveryState
import app.pulse4.sync.RejectReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Stav vlastního návrhu u autora (H2-04): odpověď vlastníka má přednost před stavem zprávy ve frontě. */
class OutgoingProposalStatusTest {
    private fun answer(status: ProposalStatus) = ProposalDecision("c1", "p1", status)

    @Test
    fun `owner's answer wins over the delivery state`() {
        assertEquals(OutgoingStatus.ACCEPTED, OutgoingProposals.status(answer(ProposalStatus.ACCEPTED), DeliveryState.QUEUED, null))
        assertEquals(OutgoingStatus.PENDING, OutgoingProposals.status(answer(ProposalStatus.PENDING), null, null))
        assertEquals(OutgoingStatus.REJECTED, OutgoingProposals.status(answer(ProposalStatus.REJECTED), DeliveryState.ACKED, null))
        assertEquals(OutgoingStatus.CONFLICT, OutgoingProposals.status(answer(ProposalStatus.CONFLICT), DeliveryState.ACKED, null))
    }

    @Test
    fun `without an answer the delivery state tells whether the proposal is on its way, delivered or lost`() {
        assertEquals(OutgoingStatus.SENDING, OutgoingProposals.status(null, DeliveryState.QUEUED, null))
        assertEquals(OutgoingStatus.SENDING, OutgoingProposals.status(null, DeliveryState.STORED_IN_PROPAGATION, null))
        assertEquals(OutgoingStatus.DELIVERED, OutgoingProposals.status(null, DeliveryState.ACKED, null))
        assertEquals(OutgoingStatus.UNDELIVERED, OutgoingProposals.status(null, DeliveryState.EXPIRED_NEEDS_SNAPSHOT, null))
        assertEquals(OutgoingStatus.UNDELIVERED, OutgoingProposals.status(null, DeliveryState.FAILED_PERMANENT, null))
        assertEquals(OutgoingStatus.UNKNOWN, OutgoingProposals.status(null, null, null))
    }

    @Test
    fun `refusal by the owner's app is told apart from a lost message`() {
        assertEquals(OutgoingStatus.REFUSED, OutgoingProposals.status(null, DeliveryState.REJECTED_BY_PEER, RejectReason.INVALID_PAYLOAD.name))
        assertEquals(OutgoingStatus.REFUSED, OutgoingProposals.status(null, DeliveryState.CANCELLED, RejectReason.NOT_PERMITTED.name))
        assertEquals(OutgoingStatus.UNDELIVERED, OutgoingProposals.status(null, DeliveryState.CANCELLED, null))
    }

    @Test
    fun `only answered or dead proposals count as finished`() {
        assertTrue(OutgoingStatus.ACCEPTED.finished)
        assertTrue(OutgoingStatus.UNDELIVERED.finished)
        assertFalse(OutgoingStatus.PENDING.finished)
        assertFalse(OutgoingStatus.CONFLICT.finished)
        assertFalse(OutgoingStatus.SENDING.finished)
    }

    @Test
    fun `finished proposal leaves the list a month after its final state was first seen, not after it was created`() {
        val day = 24L * 3600 * 1000
        val created = 1_000L
        val closed = created + 40 * day
        // Odpověď přišla až po čtyřiceti dnech: autor ji musí stihnout vidět.
        assertFalse(OutgoingProposals.expired(OutgoingStatus.ACCEPTED, created, closed, closed + 1))
        assertFalse(OutgoingProposals.expired(OutgoingStatus.ACCEPTED, created, closed, closed + OutgoingProposals.KEEP_FINISHED_MS - 1))
        assertTrue(OutgoingProposals.expired(OutgoingStatus.ACCEPTED, created, closed, closed + OutgoingProposals.KEEP_FINISHED_MS))
        assertTrue(OutgoingProposals.expired(OutgoingStatus.UNDELIVERED, created, closed, closed + OutgoingProposals.KEEP_FINISHED_MS))
        // Konečný stav ještě nikdo neviděl (čas chybí): doba uchování nezačala běžet.
        assertFalse(OutgoingProposals.expired(OutgoingStatus.REJECTED, created, null, created + 400 * day))
        // Hodiny posunuté zpět návrh nesmažou.
        assertFalse(OutgoingProposals.expired(OutgoingStatus.REJECTED, created, closed, closed - day))
    }

    @Test
    fun `unanswered proposal is kept for half a year and one that is still being sent for ever`() {
        val created = 1_000L
        for (waiting in listOf(OutgoingStatus.DELIVERED, OutgoingStatus.PENDING, OutgoingStatus.CONFLICT, OutgoingStatus.UNKNOWN)) {
            assertFalse(OutgoingProposals.expired(waiting, created, null, created + OutgoingProposals.KEEP_UNANSWERED_MS - 1), "$waiting")
            assertTrue(OutgoingProposals.expired(waiting, created, null, created + OutgoingProposals.KEEP_UNANSWERED_MS), "$waiting")
        }
        assertFalse(OutgoingProposals.expired(OutgoingStatus.SENDING, created, null, created + 10 * OutgoingProposals.KEEP_UNANSWERED_MS))
    }
}
