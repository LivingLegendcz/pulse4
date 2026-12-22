package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Kopie sdíleného plánu a odpověď na návrh nesou celý stav objektu (A-02): ve frontě se chovají jako projekce
 * (novější nahradí starší, odebrání kopii předběhne) a příjemce kopii plánu odebere, když vlastník právo odvolá.
 */
class PlanReplicaDeliveryTest {
    private val josef = MessageBuilder("josef")
    private val day = 24L * 3600 * 1000

    private fun item(m: WireMessage, at: Long = 0) = OutboxItem(
        m.envelope.eventId, m.envelope.recipient, m.envelope.kind, m.envelope.objectType, m.envelope.objectId,
        m.envelope.objectVersion, "g1", Wire.encode(m), at,
    )

    private fun copy(version: Long) = josef.build("eva", Kinds.PLAN_REVISION, "plan", "p1", version, "{\"v\":$version}", version)
    private fun removal(version: Long) = josef.build("eva", Kinds.PROJECTION_REMOVE, "plan", "p1", version, "{}", version)

    @Test
    fun `queued plan copy and removal of the same plan replace each other by version`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val c1 = copy(1)
        ob.enqueue(item(c1))
        val rm = removal(2)
        assertEquals(listOf(c1.envelope.eventId), assertIs<EnqueueResult.Queued>(ob.enqueue(item(rm))).superseded)
        val c3 = copy(3)
        assertEquals(listOf(rm.envelope.eventId), assertIs<EnqueueResult.Queued>(ob.enqueue(item(c3))).superseded)
        assertEquals(listOf(c3.envelope.eventId), ob.due(10).map { it.eventId })
    }

    @Test
    fun `newer queued removal masks a plan copy that already left and retires it once acknowledged`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val c1 = copy(1)
        ob.enqueue(item(c1))
        ob.onTransportResult(c1.envelope.eventId, TransportResult.Handed, 1)
        val rm = removal(2)
        ob.enqueue(item(rm, at = 2))
        assertEquals(listOf(rm.envelope.eventId), ob.due(10 * day).map { it.eventId }, "kopie se po odvolání znovu neposílá")
        assertTrue(ob.onAck("eva", Ack(rm.envelope.eventId, Ack.Status.ACCEPTED)))
        assertEquals(DeliveryState.SUPERSEDED, store.find(c1.envelope.eventId)!!.state)
    }

    @Test
    fun `unacknowledged plan copy and decision expire and are rebuilt from the current state`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val decision = josef.build("eva", Kinds.PLAN_DECISION, "decision", "c1", 1, "{}", 0)
        ob.enqueue(item(copy(1)))
        ob.enqueue(item(decision))
        assertEquals(emptyList(), ob.expireStale(6 * day))
        assertEquals(setOf("eva" to "plan/p1", "eva" to "decision/c1"), ob.expireStale(8 * day).toSet())
    }

    @Test
    fun `owner can remove its plan copy at the recipient but nobody can remove another author's copy`() {
        val st = MemReceiverStore(setOf("josef", "mallory"))
        // Zjednodušená obsluha kopie plánu (skutečná je v modulu training): pořadí podle verze obálky.
        val replica = KindHandler { env, payload, s, _ ->
            val cur = s.objectVersion(env.author, env.objectType, env.objectId)
            if (cur != null && env.objectVersion <= cur) {
                HandlerResult.Stale
            } else {
                s.putObject(env.author, env.objectType, env.objectId, env.objectVersion, payload)
                HandlerResult.Applied
            }
        }
        val rx = Receiver("eva", st, BuiltInHandlers.all() + (Kinds.PLAN_REVISION to replica), AckSink { _, _ -> })
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(copy(1)), 1))
        val foreign = MessageBuilder("mallory").build("eva", Kinds.PROJECTION_REMOVE, "plan", "p1", 5, "{}", 2)
        assertIs<Outcome.Applied>(rx.receive("mallory", Wire.encode(foreign), 2))
        assertEquals(1L, st.objects["josef|plan|p1"]?.first, "odebrání od jiného autora se týká jen jeho vlastních objektů")
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(removal(2)), 3))
        assertNull(st.objects["josef|plan|p1"])
        assertIs<Outcome.Stale>(rx.receive("josef", Wire.encode(copy(1)), 4), "starší kopie se po odebrání nevrátí")
        val other = josef.build("eva", Kinds.PROJECTION_REMOVE, "decision", "c1", 1, "{}", 5)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(rx.receive("josef", Wire.encode(other), 5)).reason)
    }
}
