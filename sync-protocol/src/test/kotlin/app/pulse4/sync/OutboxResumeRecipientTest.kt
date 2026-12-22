package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Odložení nedostupného příjemce (5 min) nesmí zablokovat odeslání, když se příjemce vzápětí objeví v síti:
 * objevení naplánuje odeslání a fronta pro něj musí být hned splatná.
 */
class OutboxResumeRecipientTest {
    private val josef = MessageBuilder("josef")
    private val fiveMinutes = 5L * 60_000L

    private fun OutboxManager.queue(recipient: String, objectId: String): String {
        val m = josef.build(recipient, Kinds.PROJECTION_UPSERT, "daily", objectId, 1, "{}", 0)
        val e = m.envelope
        enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, e.grantRef, Wire.encode(m), 0))
        return e.eventId
    }

    @Test
    fun aDiscoveredRecipientIsDueAgainRightAway() {
        val ob = OutboxManager(InMemoryOutboxStore())
        ob.queue("bob", "2026-12-15")
        ob.queue("bob", "2026-12-16")
        ob.queue("carol", "2026-12-16")
        val now = 10_000L

        // The pump found both offline and deferred their queues.
        ob.deferRecipient("bob", now, fiveMinutes)
        ob.deferRecipient("carol", now, fiveMinutes)
        assertTrue(ob.due(now + 1_000L).isEmpty())

        // Bob shows up on the local network a second later.
        assertEquals(2, ob.resumeRecipient("bob", now + 1_000L))

        assertEquals(listOf("bob", "bob"), ob.due(now + 1_000L).map { it.recipient })
    }

    @Test
    fun aMessageInFlightIsNotSentTwice() {
        val ob = OutboxManager(InMemoryOutboxStore())
        val inFlight = ob.queue("bob", "2026-12-16")
        val now = 10_000L
        ob.markAttempt(inFlight, now, waitMs = 30_000L)

        assertEquals(0, ob.resumeRecipient("bob", now + 1_000L))
        assertTrue(ob.due(now + 1_000L).isEmpty(), "the send in progress is not duplicated")
    }

    @Test
    fun finishedAndStoredItemsAreLeftAlone() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val stored = ob.queue("bob", "2026-12-15")
        val acked = ob.queue("bob", "2026-12-16")
        ob.onTransportResult(stored, TransportResult.StoredInPropagation, nowMs = 1_000L)
        ob.onAck("bob", Ack(acked, Ack.Status.ACCEPTED), nowMs = 1_000L)

        assertEquals(0, ob.resumeRecipient("bob", 2_000L))
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(stored)!!.state)
        assertEquals(DeliveryState.ACKED, store.find(acked)!!.state)
    }

    // ---- Sjednocení s párováním (H2-01): `resendInFlight` ----

    @Test
    fun aPeerWhoJustPairedUsGetsAlsoWhatLooksInFlight() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val sending = ob.queue("bob", "2026-12-14")
        val handed = ob.queue("bob", "2026-12-15")
        val backedOff = ob.queue("bob", "2026-12-16")
        val forCarol = ob.queue("carol", "2026-12-16")
        val now = 100_000L
        // Jedna se právě odesílá, druhou transport před chvílí převzal, třetí čeká po neúspěchu; Carol má svou.
        assertTrue(ob.markAttempt(sending, now, waitMs = 30_000L))
        assertTrue(ob.markAttempt(handed, now, waitMs = 30_000L))
        ob.onTransportResult(handed, TransportResult.Handed, now + 500L)
        assertTrue(ob.markAttempt(backedOff, now, waitMs = 30_000L))
        ob.onTransportResult(backedOff, TransportResult.Failed("no path"), now + 500L)
        assertTrue(ob.markAttempt(forCarol, now, waitMs = 30_000L))
        assertTrue(ob.due(now + 1_000L).isEmpty(), "precondition: nothing is due")

        // Bob se jen ozval: jde jen to, co po neúspěchu čekalo; položky na cestě se neduplikují.
        assertEquals(1, ob.resumeRecipient("bob", now + 1_000L))
        assertEquals(listOf(backedOff), ob.due(now + 1_000L).map { it.eventId })

        // Bob nás právě spároval: dřívější kopie zahodil, proto jde znovu i to, co vypadalo jako na cestě.
        assertEquals(2, ob.resumeRecipient("bob", now + 1_000L, resendInFlight = true))
        assertEquals(setOf(sending, handed, backedOff), ob.due(now + 1_000L).map { it.eventId }.toSet())
        assertEquals(DeliveryState.HANDED_TO_TRANSPORT, store.find(handed)!!.state, "the state says what happened, only the wait ends")
        assertTrue(ob.due(now + 1_000L).none { it.recipient == "carol" }, "other recipients keep waiting")
    }

    @Test
    fun resendInFlightLeavesStoredAndClosedItemsAlone() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val cancelled = ob.queue("bob", "2026-12-16")
        ob.cancelForRecipient("bob", keepKinds = emptySet())
        assertEquals(DeliveryState.CANCELLED, store.find(cancelled)!!.state)
        val stored = ob.queue("bob", "2026-12-14")
        val acked = ob.queue("bob", "2026-12-15")
        ob.onTransportResult(stored, TransportResult.StoredInPropagation, nowMs = 1_000L)
        ob.onAck("bob", Ack(acked, Ack.Status.ACCEPTED), nowMs = 1_000L)

        assertEquals(0, ob.resumeRecipient("bob", 2_000L, resendInFlight = true))

        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(stored)!!.state)
        assertEquals(DeliveryState.ACKED, store.find(acked)!!.state)
        assertEquals(DeliveryState.CANCELLED, store.find(cancelled)!!.state, "a cancelled item never comes back")
        assertTrue(ob.due(2_000L).isEmpty())
    }

    @Test
    fun anItemResentForAFreshPairingIsNotResentAgainWhileItIsOnItsWay() {
        val ob = OutboxManager(InMemoryOutboxStore())
        val id = ob.queue("bob", "2026-12-16")
        val now = 100_000L
        assertTrue(ob.markAttempt(id, now, waitMs = 30_000L))
        assertEquals(1, ob.resumeRecipient("bob", now + 1_000L, resendInFlight = true))
        // Pumpa ji vzala podruhé a transport ji převzal: další „ozval se“ ji do potvrzení znovu nenabídne.
        assertEquals(listOf(id), ob.due(now + 1_000L).map { it.eventId })
        assertTrue(ob.markAttempt(id, now + 1_000L, waitMs = 30_000L))
        ob.onTransportResult(id, TransportResult.Handed, now + 1_500L)
        assertEquals(0, ob.resumeRecipient("bob", now + 2_000L))
        assertTrue(ob.due(now + 2_000L).isEmpty())
    }
}
