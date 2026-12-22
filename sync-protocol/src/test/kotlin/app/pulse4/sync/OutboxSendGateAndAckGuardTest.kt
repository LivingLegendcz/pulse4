package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Šestý bezpečnostní audit (2026-12-16), nálezy 11 a 21, a souběh „příjemce se ozval“ s položkou v letu.
 *
 * 11: odvolání sdílení nebo odebrání kontaktu nečeká na odesílací fázi synchronizace. Položku, kterou si fáze už
 * vybrala, dřív odeslala i po zrušení, protože [OutboxManager.markAttempt] o jejím stavu nic nevracel.
 * 21: potvrzení od příjemce měnilo i položky, které už na žádné nečekaly (zrušené, nahrazené, vypršelé).
 */
class OutboxSendGateAndAckGuardTest {
    private val josef = MessageBuilder("josef")

    /** Úložiště, které si pamatuje, co se zapsalo do evidence odeslaného. */
    private class RecordingStore(private val inner: InMemoryOutboxStore = InMemoryOutboxStore()) : OutboxStore by inner {
        val outcomes = mutableListOf<Pair<String, PeerOutcome>>()
        override val tracksPeerOutcomes: Boolean get() = true
        override fun onPeerOutcome(item: OutboxItem, outcome: PeerOutcome, nowMs: Long) {
            outcomes += item.eventId to outcome
        }
    }

    private fun OutboxManager.queue(
        objectId: String,
        version: Long = 1,
        kind: String = Kinds.PROJECTION_UPSERT,
        grantId: String? = "g1",
        recipient: String = "bob",
    ): String {
        val m = josef.build(recipient, kind, "daily", objectId, version, "{}", 0)
        val e = m.envelope
        enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, grantId, Wire.encode(m), 0))
        return e.eventId
    }

    // ---- nález 11 ----

    @Test
    fun `an item cancelled after the pump selected it is not handed to the transport`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val ofGrant = ob.queue("2026-12-15", grantId = "g1")
        val ofContact = ob.queue("2026-12-16", grantId = "g2", recipient = "carol")
        val untouched = ob.queue("2026-12-17", grantId = "g3", recipient = "dave")
        // Odesílací fáze si pořídila snímek ...
        val selected = ob.due(1_000L).map { it.eventId }
        assertEquals(listOf(ofGrant, ofContact, untouched), selected)
        // ... a teprve potom uživatel odvolal sdílení a odebral kontakt.
        ob.cancelForGrant("g1")
        ob.cancelForRecipient("carol")

        assertFalse(ob.markAttempt(ofGrant, 1_000L, 15_000L), "revoked grant: must not be sent")
        assertFalse(ob.markAttempt(ofContact, 1_000L, 15_000L), "removed contact: must not be sent")
        assertTrue(ob.markAttempt(untouched, 1_000L, 15_000L))
        assertEquals(DeliveryState.CANCELLED, store.find(ofGrant)!!.state)
        assertEquals(0L, store.find(ofGrant)!!.nextAttemptAtMs, "a refused attempt leaves the item as it was")
        assertFalse(ob.markAttempt("no-such-item", 1_000L, 15_000L))
    }

    @Test
    fun `an item replaced or hidden by a removal after the pump selected it is not handed to the transport`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val older = ob.queue("2026-12-15", version = 1)
        val sentOnce = ob.queue("2026-12-16", version = 1)
        ob.onTransportResult(sentOnce, TransportResult.Handed, 0L)
        val selected = ob.due(10L * 60_000L).map { it.eventId }
        assertEquals(setOf(older, sentOnce), selected.toSet())

        // Novější verze dne nahradí čekající starší; odebrání dne zakryje souhrn, který už jednou odešel.
        ob.queue("2026-12-15", version = 2)
        ob.queue("2026-12-16", version = 1, kind = Kinds.PROJECTION_REMOVE, grantId = null)

        assertFalse(ob.markAttempt(older, 10L * 60_000L, 15_000L), "superseded by a newer version")
        assertFalse(ob.markAttempt(sentOnce, 10L * 60_000L, 15_000L), "hidden by a newer removal of the same object")
        assertEquals(DeliveryState.HANDED_TO_TRANSPORT, store.find(sentOnce)!!.state)
    }

    // ---- nález 21 ----

    private val confirmations = listOf(Ack.Status.ACCEPTED to null, Ack.Status.DUPLICATE to null, Ack.Status.STALE to null)
    private val refusals = listOf(
        Ack.Status.NEED_SNAPSHOT to null,
        Ack.Status.REJECTED to "GAP",
        Ack.Status.REJECTED to RejectReason.NOT_PERMITTED.name,
        Ack.Status.REJECTED to RejectReason.UNKNOWN_SCHEMA.name,
    )

    /** Pošle [answers] k položce [id] a ověří, že se na ní nic nezměnilo. */
    private fun assertUnchangedBy(ob: OutboxManager, store: OutboxStore, id: String, answers: List<Pair<Ack.Status, String?>>, nowMs: Long) {
        val before = store.find(id)!!
        for ((status, reason) in answers) {
            assertTrue(ob.onAck("bob", Ack(id, status, reason), nowMs), "the ack still belongs to our item")
            val after = store.find(id)!!
            assertEquals(before.state, after.state, "${before.state} must survive $status/$reason")
            assertEquals(before.lastError, after.lastError)
            assertEquals(before.nextAttemptAtMs, after.nextAttemptAtMs)
        }
    }

    @Test
    fun `no answer changes a cancelled or an expired item`() {
        val store = RecordingStore()
        val denied = mutableListOf<String>()
        val ob = OutboxManager(store, onPermissionDenied = { _, key -> denied += key })
        // Položka už jednou odešla; potom uživatel sdílení odvolal.
        val cancelled = ob.queue("2026-12-10", grantId = "g1")
        ob.onTransportResult(cancelled, TransportResult.Handed, 0L)
        ob.cancelForGrant("g1")
        val expired = ob.queue("2026-12-12", grantId = "g3")
        ob.onTransportResult(expired, TransportResult.Handed, 0L)
        ob.expireStale(ProtocolLimits().unackedSummaryTtlMs + 1)
        assertEquals(DeliveryState.CANCELLED, store.find(cancelled)!!.state)
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(expired)!!.state)
        store.outcomes.clear()
        val later = ProtocolLimits().unackedSummaryTtlMs + 10

        for (id in listOf(cancelled, expired)) assertUnchangedBy(ob, store, id, confirmations + refusals, later)

        assertTrue(store.outcomes.isEmpty(), "the sent ledger is not rewritten: ${store.outcomes}")
        assertTrue(denied.isEmpty(), "no permission reset for a closed item: $denied")
        assertTrue(ob.expireStale(later).isEmpty(), "no snapshot is requested for a closed item")
    }

    @Test
    fun `a refusal changes nothing on a parked or a replaced item and a delivery confirmation closes it`() {
        val store = RecordingStore()
        val denied = mutableListOf<String>()
        val ob = OutboxManager(store, onPermissionDenied = { _, key -> denied += key })
        // Kopie došla přímo, potvrzení o předání se ztratilo a opakování přes uzel skončilo trvalým odmítnutím.
        val failed = ob.queue("2026-12-10")
        ob.onTransportResult(failed, TransportResult.Rejected("${TransportResult.TOO_LARGE}: 300 KB"), 0L)
        val refusedByPeer = ob.queue("2026-12-11")
        ob.onAck("bob", Ack(refusedByPeer, Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name), 0L)
        // Starší verze dne už je na uzlu; pak telefon opustila novější a starší se stáhla.
        val retired = ob.queue("2026-12-12", version = 1)
        ob.onTransportResult(retired, TransportResult.StoredInPropagation, 0L)
        val newer = ob.queue("2026-12-12", version = 2)
        ob.onTransportResult(newer, TransportResult.StoredInPropagation, 0L)
        assertEquals(DeliveryState.FAILED_PERMANENT, store.find(failed)!!.state)
        assertEquals(DeliveryState.REJECTED_BY_PEER, store.find(refusedByPeer)!!.state)
        assertEquals(DeliveryState.SUPERSEDED, store.find(retired)!!.state)
        store.outcomes.clear()

        for (id in listOf(failed, refusedByPeer, retired)) assertUnchangedBy(ob, store, id, refusals, 1L)
        assertTrue(store.outcomes.isEmpty() && denied.isEmpty(), "outcomes=${store.outcomes} denied=$denied")
        assertTrue(ob.expireStale(2L).isEmpty(), "no snapshot is requested for a closed item")
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(newer)!!.state)

        ob.onAck("bob", Ack(failed, Ack.Status.ACCEPTED), 3L)
        ob.onAck("bob", Ack(refusedByPeer, Ack.Status.DUPLICATE), 3L)
        ob.onAck("bob", Ack(retired, Ack.Status.ACCEPTED), 3L)
        for (id in listOf(failed, refusedByPeer, retired)) assertEquals(DeliveryState.ACKED, store.find(id)!!.state)
        assertEquals(listOf(failed, refusedByPeer, retired).map { it to PeerOutcome.CONFIRMED }, store.outcomes)
        // Potvrzená položka se po změně uzlu ani po aktualizaci příjemce už znovu neposílá.
        assertEquals(0, ob.requeuePermanentFailures(4L))
        assertEquals(0, ob.requeueRejectedByPeer("bob", setOf(Kinds.PROJECTION_UPSERT), 4L))
    }

    @Test
    fun `an open item still follows the recipient's answer`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val stored = ob.queue("2026-12-10")
        ob.onTransportResult(stored, TransportResult.StoredInPropagation, 0L)
        val handed = ob.queue("2026-12-11")
        ob.onTransportResult(handed, TransportResult.Handed, 0L)
        val queued = ob.queue("2026-12-12")

        ob.onAck("bob", Ack(stored, Ack.Status.ACCEPTED), 1L)
        ob.onAck("bob", Ack(handed, Ack.Status.NEED_SNAPSHOT), 1L)
        ob.onAck("bob", Ack(queued, Ack.Status.REJECTED, RejectReason.INVALID_PAYLOAD.name), 1L)
        assertEquals(DeliveryState.ACKED, store.find(stored)!!.state)
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(handed)!!.state)
        assertEquals(DeliveryState.REJECTED_BY_PEER, store.find(queued)!!.state)
        assertFalse(ob.onAck("mallory", Ack(stored, Ack.Status.REJECTED, "GAP"), 2L), "someone else's ack is not ours")
    }

    // ---- „příjemce se ozval“ a položka v letu ----

    @Test
    fun `an item the transport took a moment ago is not offered again when the recipient shows up`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val id = ob.queue("2026-12-16")
        val sentAt = 100_000L
        assertTrue(ob.markAttempt(id, sentAt, 15_000L))
        ob.onTransportResult(id, TransportResult.Handed, sentAt + 1_000L)
        assertEquals(DeliveryState.HANDED_TO_TRANSPORT, store.find(id)!!.state)

        // Link se právě navázal (nebo se příjemce objevil na Wi-Fi): potvrzení příjemce je teprve na cestě.
        assertEquals(0, ob.resumeRecipient("bob", sentAt + 3_000L))
        assertTrue(ob.due(sentAt + 3_000L).isEmpty(), "no duplicate while the recipient's ack is on its way")

        // Potvrzení nepřišlo a příjemce se ozval znovu: teď už se čekání zkracuje.
        val later = sentAt + 1_000L + OutboxManager.HANDED_ACK_GRACE_MS
        assertEquals(1, ob.resumeRecipient("bob", later))
        assertEquals(listOf(id), ob.due(later).map { it.eventId })
    }

    @Test
    fun `a failed attempt is retried as soon as the recipient shows up`() {
        val ob = OutboxManager(InMemoryOutboxStore())
        val id = ob.queue("2026-12-16")
        assertTrue(ob.markAttempt(id, 100_000L, 15_000L))
        ob.onTransportResult(id, TransportResult.Failed("no path"), 101_000L)
        assertTrue(ob.due(102_000L).isEmpty(), "backoff")
        assertEquals(1, ob.resumeRecipient("bob", 102_000L))
        assertEquals(listOf(id), ob.due(102_000L).map { it.eventId })
    }

    // ---- návrat zpráv po aktualizaci příjemce (I-09) ----

    @Test
    fun `only the newest version of an object returns to the queue after the recipient's update`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val unknown = RejectReason.UNKNOWN_SCHEMA.name
        fun parked(objectId: String, version: Long, kind: String = Kinds.PROJECTION_UPSERT): String {
            val id = ob.queue(objectId, version, kind)
            ob.onTransportResult(id, TransportResult.Handed, 0L)
            ob.onAck("bob", Ack(id, Ack.Status.REJECTED, unknown), 0L)
            assertEquals(DeliveryState.REJECTED_BY_PEER, store.find(id)!!.state)
            return id
        }
        // Plánovač nabízí odmítnutý obsah po týdnu znovu: za měsíc čekají tři verze téhož dne.
        val v1 = parked("2026-12-10", 1)
        val v2 = parked("2026-12-10", 2)
        val v3 = parked("2026-12-10", 3)
        val otherDay = parked("2026-12-11", 1)
        // Zprávy, které se neslučují (zde návrhy k plánu), se vracejí všechny a ve svém pořadí.
        val prop1 = parked("proposal", 1, Kinds.PLAN_PROPOSAL)
        val prop2 = parked("proposal", 2, Kinds.PLAN_PROPOSAL)
        // Kopie plánu nese celý stav plánu (A-02), takže se chová jako souhrn dne: vrací se jen nejnovější.
        val rev1 = parked("plan", 1, Kinds.PLAN_REVISION)
        val rev2 = parked("plan", 2, Kinds.PLAN_REVISION)
        // Den, ke kterému mezitím čeká novější verze ve frontě.
        val stale = parked("2026-12-12", 1)
        val fresh = ob.queue("2026-12-12", 5)

        val kinds = setOf(Kinds.PROJECTION_UPSERT, Kinds.PLAN_REVISION, Kinds.PLAN_PROPOSAL)
        assertEquals(5, ob.requeueRejectedByPeer("bob", kinds, 1_000L))

        assertEquals(DeliveryState.SUPERSEDED, store.find(v1)!!.state)
        assertEquals(DeliveryState.SUPERSEDED, store.find(v2)!!.state)
        assertEquals(DeliveryState.SUPERSEDED, store.find(rev1)!!.state)
        assertEquals(DeliveryState.SUPERSEDED, store.find(stale)!!.state)
        assertEquals(setOf(v3, otherDay, prop1, prop2, rev2, fresh), ob.due(1_000L).map { it.eventId }.toSet())
    }
}
