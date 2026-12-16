package app.pulse4.sync

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Does what the recipient sees converge to what the owner currently allows and has?
 *
 * The loop mirrors the app's planner plus a successful delivery: [ShareBuilder.plan] → [Receiver.receive] at the
 * recipient → the sent ledger is recorded.
 */
class SharedDataConvergenceTest {
    private val owner = "josef"
    private val bob = "bob"
    private val d1 = LocalDate.of(2026, 10, 19)
    private val d2 = LocalDate.of(2026, 10, 20)
    private var ids = 0

    private fun obs(
        t: MetricType,
        v: Double,
        ts: Long,
        date: LocalDate,
        provider: Provider = Provider.WITHINGS_API,
        id: String = "$provider-$t-$ts",
    ) = MetricObservation(id, provider, "a", id, t, ts, null, v, "Europe/Prague", date.toString())

    private class Ledger : SentLedger {
        val m = HashMap<String, SentRecord>()
        override fun last(recipient: String, objectKey: String) = m["$recipient|$objectKey"]
        override fun holders(objectKey: String) =
            m.filter { it.key.endsWith("|$objectKey") && SentMarkers.mayHoldCopy(it.value) }.keys.map { it.substringBefore('|') }
    }

    private val ledger = Ledger()
    private val stores = HashMap<String, MemReceiverStore>()
    private val receivers = HashMap<String, Receiver>()
    private val builder = ShareBuilder(owner, MessageBuilder(owner) { "ev${ids++}" })

    private fun storeOf(who: String) = stores.getOrPut(who) { MemReceiverStore(setOf(owner)) }
    private fun receiverOf(who: String) = receivers.getOrPut(who) {
        Receiver(who, storeOf(who), BuiltInHandlers.all(), AckSink { _, _ -> }, builder = MessageBuilder(who) { "ack${ids++}" })
    }

    private fun grant(
        fields: Set<Field>,
        sources: Set<Provider>? = null,
        recipients: Set<String> = setOf(bob),
        id: String = "g1",
        groupId: String? = null,
    ) = ShareGrant(
        id = id, ownerId = owner, recipients = recipients, fields = fields,
        scope = TimeScope.from(LocalDate.of(2026, 10, 1)), createdAtMs = 1, sources = sources, groupId = groupId,
    )

    /** One planner run plus pump with every recipient online. Returns the planned messages. */
    private fun syncRound(
        grants: List<ShareGrant>,
        dates: List<LocalDate>,
        observations: List<MetricObservation>,
        nowMs: Long,
        groups: Map<String, Group> = emptyMap(),
    ): List<PlannedSend> {
        val plan = builder.plan(grants, groups, dates, observations, ledger, nowMs)
        for (p in plan) {
            val e = p.message.envelope
            ledger.m["${e.recipient}|${p.objectKey}"] = SentRecord(e.objectVersion, p.contentHash)
            receiverOf(e.recipient).receive(owner, Wire.encode(p.message), nowMs)
        }
        return plan
    }

    private fun sees(who: String, date: LocalDate): Map<Field, String> {
        val payload = storeOf(who).objects["$owner|daily|$date"]?.second ?: return emptyMap()
        return Wire.json.decodeFromString(SharedProjection.serializer(), payload).fields.mapValues { it.value.toString() }
    }

    private fun bobSees(date: LocalDate) = sees(bob, date)

    @Test
    fun `narrowing a grant in place retracts the removed field on every day, not only on days that keep another field`() {
        val data = listOf(
            obs(MetricType.WEIGHT, 61.0, 1_000, d1), // d1: only a weighing
            obs(MetricType.WEIGHT, 61.5, 2_000, d2), // d2: weighing + sleep
            obs(MetricType.SLEEP_DURATION, 25_200.0, 2_100, d2, provider = Provider.GARMIN_PERSONAL),
        )
        syncRound(listOf(grant(setOf(Field.WEIGHT, Field.SLEEP_DURATION))), listOf(d1, d2), data, 10)
        assertEquals("61.0", bobSees(d1)[Field.WEIGHT])
        assertEquals("61.5", bobSees(d2)[Field.WEIGHT])

        // The owner unticks "Body composition" in the grant editor: same grant id, fields narrowed.
        val second = syncRound(listOf(grant(setOf(Field.SLEEP_DURATION))), listOf(d1, d2), data, 20)

        assertFalse(Field.WEIGHT in bobSees(d2), "d2 is re-sent without the weight")
        assertFalse(Field.WEIGHT in bobSees(d1), "d1 held only the weight: it must be removed at the recipient")
        assertEquals(setOf(Kinds.PROJECTION_REMOVE, Kinds.PROJECTION_UPSERT), second.map { it.message.envelope.kind }.toSet())
        assertTrue(syncRound(listOf(grant(setOf(Field.SLEEP_DURATION))), listOf(d1, d2), data, 30).isEmpty(), "converged: nothing more to send")
    }

    @Test
    fun `narrowing the source filter retracts days that only had data from the removed source`() {
        val data = listOf(
            obs(MetricType.SLEEP_DURATION, 27_000.0, 1_000, d1, provider = Provider.GARMIN_PERSONAL),
            obs(MetricType.WEIGHT, 70.0, 2_000, d2, provider = Provider.WITHINGS_API),
        )
        syncRound(listOf(grant(setOf(Field.WEIGHT, Field.SLEEP_DURATION))), listOf(d1, d2), data, 10)
        assertTrue(Field.SLEEP_DURATION in bobSees(d1))

        // "Withings only" in the grant editor: grant edited in place with sources = {WITHINGS_API}.
        syncRound(listOf(grant(setOf(Field.WEIGHT, Field.SLEEP_DURATION), sources = setOf(Provider.WITHINGS_API))), listOf(d1, d2), data, 20)

        assertFalse(Field.SLEEP_DURATION in bobSees(d1), "Garmin sleep of d1 must no longer be visible after 'Withings only'")
        assertEquals("70.0", bobSees(d2)[Field.WEIGHT])
    }

    @Test
    fun `a weighing marked as wrong is retracted at the recipient when it was the only shared value of the day`() {
        val guest = obs(MetricType.WEIGHT, 95.0, 1_000, d1) // somebody else stepped on the scale
        syncRound(listOf(grant(setOf(Field.WEIGHT))), listOf(d1), listOf(guest), 10)
        assertEquals("95.0", bobSees(d1)[Field.WEIGHT])

        // Marked as wrong: exclusion + observation.deleted = true.
        syncRound(listOf(grant(setOf(Field.WEIGHT))), listOf(d1), listOf(guest.copy(deleted = true)), 20)

        assertFalse(Field.WEIGHT in bobSees(d1), "the recipient must not keep the weighing the owner marked as wrong")
    }

    @Test
    fun `a value that comes back after a removal is sent again with a version above the removal`() {
        val weighing = obs(MetricType.WEIGHT, 70.0, 1_000, d1)
        syncRound(listOf(grant(setOf(Field.WEIGHT))), listOf(d1), listOf(weighing), 10)
        syncRound(listOf(grant(setOf(Field.WEIGHT))), listOf(d1), listOf(weighing.copy(deleted = true)), 20)
        assertTrue(bobSees(d1).isEmpty())

        val back = syncRound(listOf(grant(setOf(Field.WEIGHT))), listOf(d1), listOf(weighing), 30)

        assertEquals(listOf(3L), back.map { it.message.envelope.objectVersion })
        assertEquals("70.0", bobSees(d1)[Field.WEIGHT])
    }

    @Test
    fun `a recipient dropped from the grant is asked to remove what it holds while the others keep theirs`() {
        val data = listOf(obs(MetricType.WEIGHT, 70.0, 1_000, d1))
        syncRound(listOf(grant(setOf(Field.WEIGHT), recipients = setOf(bob, "eva"))), listOf(d1), data, 10)
        assertEquals("70.0", sees("eva", d1)[Field.WEIGHT])

        // Eva is removed from the grant (contact deleted, member removed from the circle): she is no longer planned for,
        // the ledger still lists her as a holder of the day.
        val second = syncRound(listOf(grant(setOf(Field.WEIGHT), recipients = setOf(bob))), listOf(d1), data, 20)

        assertEquals(listOf("eva" to Kinds.PROJECTION_REMOVE), second.map { it.message.envelope.recipient to it.message.envelope.kind })
        assertTrue(second.single().isRemoval)
        assertTrue(sees("eva", d1).isEmpty(), "Eva's copy is removed")
        assertEquals("70.0", bobSees(d1)[Field.WEIGHT], "Bob keeps his")
        assertTrue(syncRound(listOf(grant(setOf(Field.WEIGHT), recipients = setOf(bob))), listOf(d1), data, 30).isEmpty())
    }

    @Test
    fun `a member removed from the circle is asked to remove what it received`() {
        val data = listOf(obs(MetricType.SLEEP_DURATION, 27_000.0, 1_000, d1, provider = Provider.GARMIN_PERSONAL))
        val circle = Group("c1", "Rodina", owner, owner, setOf(owner, bob, "carol"), version = 1)
        val g = grant(setOf(Field.SLEEP_DURATION), recipients = setOf(bob, "carol"), groupId = "c1")
        syncRound(listOf(g), listOf(d1), data, 10, mapOf("c1" to circle))
        assertTrue(Field.SLEEP_DURATION in sees("carol", d1))

        // Another admin removed Carol: only the membership changed, the grant still names her.
        val without = circle.copy(members = setOf(owner, bob), version = 2)
        val second = syncRound(listOf(g), listOf(d1), data, 20, mapOf("c1" to without))

        assertEquals(listOf("carol" to Kinds.PROJECTION_REMOVE), second.map { it.message.envelope.recipient to it.message.envelope.kind })
        assertTrue(sees("carol", d1).isEmpty())
    }

    @Test
    fun `a revoked grant retracts through the same rule when the ledger still lists the recipient`() {
        val data = listOf(obs(MetricType.WEIGHT, 70.0, 1_000, d1))
        syncRound(listOf(grant(setOf(Field.WEIGHT))), listOf(d1), data, 10)

        val second = syncRound(listOf(grant(setOf(Field.WEIGHT)).copy(revokedAtMs = 15)), listOf(d1), data, 20)

        assertEquals(listOf(Kinds.PROJECTION_REMOVE), second.map { it.message.envelope.kind })
        assertTrue(bobSees(d1).isEmpty())
    }

    @Test
    fun `nothing is planned for a recipient the phone has no key for`() {
        val data = listOf(obs(MetricType.WEIGHT, 70.0, 1_000, d1))
        val circle = Group("c1", "Bezci", "bob", "bob", setOf(owner, bob, "dave"), version = 1)
        val g = grant(setOf(Field.WEIGHT), recipients = setOf(bob, "dave"), groupId = "c1")

        val plan = builder.plan(
            listOf(g), mapOf("c1" to circle), listOf(d1), data, ledger, 10,
            PlanContext(canSendTo = { it != "dave" }),
        )

        assertEquals(listOf(bob), plan.map { it.message.envelope.recipient })
    }

    @Test
    fun `a lost message is planned again and a delivered or travelling one is not`() {
        val data = listOf(obs(MetricType.WEIGHT, 70.0, 1_000, d1))
        val g = listOf(grant(setOf(Field.WEIGHT)))
        val first = builder.plan(g, emptyMap(), listOf(d1), data, ledger, 10).single()
        val key = "$bob|${first.objectKey}"

        // Queued, not yet confirmed, still in the outbox: wait.
        ledger.m[key] = SentRecord(1, first.contentHash, ackedVersion = 0)
        val travelling = PlanContext(inFlight = { r, k, v -> r == bob && k == first.objectKey && v == 1L })
        assertTrue(builder.plan(g, emptyMap(), listOf(d1), data, ledger, 20, travelling).isEmpty())

        // The item expired or was cancelled and its row is gone: the ledger alone must not claim delivery.
        val again = builder.plan(g, emptyMap(), listOf(d1), data, ledger, 30).single()
        assertEquals(2L, again.message.envelope.objectVersion)
        assertEquals(first.contentHash, again.contentHash)

        // ... unless the recipient has been silent for long: then nothing is regenerated for it.
        val silent = PlanContext(mayResendLost = { false })
        assertTrue(builder.plan(g, emptyMap(), listOf(d1), data, ledger, 40, silent).isEmpty())

        // Confirmed by the recipient: done.
        ledger.m[key] = SentRecord(2, first.contentHash, ackedVersion = 2)
        assertTrue(builder.plan(g, emptyMap(), listOf(d1), data, ledger, 50).isEmpty())
    }
}
