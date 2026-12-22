package app.pulse4.android.di

import app.pulse4.android.data.OutboxRow
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.Field
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Zúžení sdílení beze změny id (audit 2026-12, kola 7 a 8) nad evidencí odeslaného z dávky 1: evidence říká, co
 * příjemce může držet. Prázdný otisk v ní znamená „odebráno a potvrzeno“, takže se jím nesmí označovat ani odebrání,
 * které je teprve na cestě, ani obsah, který se má jen poslat znovu.
 */
class NarrowingInPlaceLedgerTest {
    private val phones = SharePhones()

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.grant(id: String, fields: Set<Field>, vararg recipients: String) =
        ShareGrant(id, self, recipients.toSet(), fields, scope = TimeScope.from(today.minusDays(30)), createdAtMs = 1)

    private fun SharePhone.sent(recipient: String, key: String) =
        assertNotNull(db.inbox().sent(recipient, key)).let { SentMarkers.decode(it.version, it.contentHash) }

    private fun OutboxRow.daily() = Wire.json.decodeFromString(SharedProjection.serializer(), Wire.decode(wire)!!.payload)
    private fun OutboxRow.activity() = Wire.json.decodeFromString(ActivityProjection.serializer(), Wire.decode(wire)!!.payload)

    @Test
    fun `the removal after dropping a recipient waits for its confirmation and is sent again when it got lost`() {
        val alice = phones.phone("alice", "bob", "carol")
        val now = System.currentTimeMillis()
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        val grant = alice.grant("g1", setOf(Field.WEIGHT), "bob", "carol")
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        assertEquals(2, alice.share.planAndEnqueue(now))
        alice.ackAllTo("bob", now)
        alice.ackAllTo("carol", now) // Carol holds the day

        // Same id, Carol dropped: the removal is queued at once.
        assertTrue(alice.share.saveGrantWithPolicy(grant.copy(recipients = setOf("bob"))).isSuccess)
        val removal = alice.openTo("carol").single { it.kind == Kinds.PROJECTION_REMOVE }
        val queued = alice.sent("carol", "daily/$day")
        assertEquals(SentMarkers.REMOVED, queued.contentHash)
        assertEquals(removal.objectVersion, queued.version)
        assertTrue(queued.ackedVersion < queued.version, "a removal that is still on its way reads as confirmed")
        assertEquals(0, alice.share.planAndEnqueue(now + 1_000), "the removal is on its way, nothing more to send")

        // The propagation node refuses the message and the queue cleanup drops it a week later.
        alice.outbox.onTransportResult(removal.eventId, TransportResult.Rejected(TransportResult.REJECTED_BY_NODE), now + 2_000)
        assertEquals(DeliveryState.FAILED_PERMANENT.name, alice.db.outbox().find(removal.eventId)!!.state)
        val dayMs = 86_400_000L
        alice.db.outbox().purgeFinished(now + 8 * dayMs - 7 * dayMs)
        assertNull(alice.db.outbox().find(removal.eventId))

        assertEquals(1, alice.share.planAndEnqueue(now + 8 * dayMs), "Carol still holds the day and the lost removal is not sent again")
        val again = alice.openTo("carol").single { it.kind == Kinds.PROJECTION_REMOVE }
        assertTrue(again.objectVersion > removal.objectVersion)

        alice.ackAllTo("carol", now + 8 * dayMs + 1_000)
        val confirmed = alice.sent("carol", "daily/$day")
        assertEquals(SentMarkers.REMOVED, confirmed.contentHash)
        assertEquals(confirmed.version, confirmed.ackedVersion)
        assertFalse(SentMarkers.mayHoldCopy(confirmed))
    }

    @Test
    fun `fewer fields under the same grant id withdraw what is queued and replace what was delivered`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val delivered = alice.today.minusDays(2)
        val waiting = alice.today.minusDays(1)
        alice.putWeights(
            alice.weight("w1", delivered, 61.0), alice.weight("f1", delivered, 21.0).copy(type = "BODY_FAT"),
            alice.weight("w2", waiting, 61.5), alice.weight("f2", waiting, 21.5).copy(type = "BODY_FAT"),
        )
        val grant = alice.grant("g1", setOf(Field.WEIGHT, Field.BODY_FAT), "bob")
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        assertEquals(2, alice.share.planAndEnqueue(now))
        val first = alice.rowsTo("bob").associateBy { it.objectId }
        assertTrue(first.values.all { Field.BODY_FAT in it.daily().fields }, "both days start with body fat")
        // Bob has the older day; the newer one is still in the queue.
        val deliveredRow = first.getValue(delivered.toString())
        alice.outbox.onTransportResult(deliveredRow.eventId, TransportResult.Handed, now)
        alice.outbox.onAck("bob", app.pulse4.sync.Ack(deliveredRow.eventId, app.pulse4.sync.Ack.Status.ACCEPTED, null), now)
        val deliveredHash = alice.sent("bob", "daily/$delivered").contentHash

        // Same id, body fat taken away.
        assertTrue(alice.share.saveGrantWithPolicy(grant.copy(fields = setOf(Field.WEIGHT))).isSuccess)

        val waitingRow = alice.db.outbox().find(first.getValue(waiting.toString()).eventId)!!
        assertEquals(DeliveryState.CANCELLED.name, waitingRow.state, "the queued day with body fat can still leave the phone")
        assertTrue(alice.openTo("bob").none { it.kind == Kinds.PROJECTION_REMOVE }, "Bob stays a recipient of both days")
        // Until the narrowed version is confirmed, the ledger keeps saying that Bob may hold a copy of each day.
        val stillHeld = alice.sent("bob", "daily/$delivered")
        assertEquals(deliveredHash, stillHeld.contentHash, "the delivered day was marked as removed although Bob holds it")
        assertTrue(SentMarkers.mayHoldCopy(stillHeld))
        assertTrue(SentMarkers.mayHoldCopy(alice.sent("bob", "daily/$waiting")))

        assertEquals(2, alice.share.planAndEnqueue(now + 1_000), "both days go out again without body fat")
        val open = alice.openTo("bob").filter { it.kind == Kinds.PROJECTION_UPSERT }.associateBy { it.objectId }
        assertEquals(setOf(delivered.toString(), waiting.toString()), open.keys)
        for ((dayId, row) in open) {
            assertEquals(setOf(Field.WEIGHT), row.daily().fields.keys, "day $dayId")
            assertTrue(row.objectVersion > first.getValue(dayId).objectVersion, "day $dayId must replace the older version")
        }
        alice.ackAllTo("bob", now + 2_000)
        assertEquals(0, alice.share.planAndEnqueue(now + 3_000))
    }

    @Test
    fun `a new privacy zone withdraws queued routes, replaces delivered ones and leaves pending removals alone`() {
        val alice = phones.phone("alice", "bob", "carol")
        val now = System.currentTimeMillis()
        val start = alice.today.minusDays(1).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
        // About 2.2 km straight north.
        val track = (0 until 200).map { TrackPoint(start + it * 5_000L, 50.0 + it * 1e-4, 14.0, speedMps = 2.2, elevationM = 200.0) }
        alice.putActivity("run-delivered", start, track)
        alice.putActivity("run-queued", start + 3 * 3_600_000L, track)
        val fields = setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g-bob", fields, "bob")).isSuccess)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g-carol", fields, "carol")).isSuccess)
        assertEquals(4, alice.share.planAndEnqueue(now))
        val firstToBob = alice.rowsTo("bob").associateBy { it.objectId }
        val deliveredRow = firstToBob.getValue("run-delivered")
        alice.outbox.onTransportResult(deliveredRow.eventId, TransportResult.Handed, now)
        alice.outbox.onAck("bob", app.pulse4.sync.Ack(deliveredRow.eventId, app.pulse4.sync.Ack.Status.ACCEPTED, null), now)
        // Carol got both runs, then her sharing was revoked: two removals are on their way to her.
        alice.ackAllTo("carol", now)
        assertNotNull(alice.share.revoke("g-carol", now + 1_000))
        val carolRemovals = alice.openTo("carol").filter { it.kind == Kinds.PROJECTION_REMOVE }
        assertEquals(setOf("run-delivered", "run-queued"), carolRemovals.map { it.objectId }.toSet())

        // A zone around the middle of the route.
        alice.settings.privacyZones = listOf(PrivacyZone(50.0 + 100 * 1e-4, 14.0, 300.0))
        val zones = alice.settings.privacyZones
        fun hidden(row: OutboxRow) = row.activity().route.orEmpty().count { p -> zones.any { it.contains(p.lat, p.lon) } }
        assertTrue(firstToBob.values.all { hidden(it) > 0 }, "the first versions carry the part of the route the zone now hides")

        assertEquals(2, alice.share.onPrivacyZonesChanged(now + 2_000))

        val queuedBefore = alice.db.outbox().find(firstToBob.getValue("run-queued").eventId)!!
        assertEquals(DeliveryState.CANCELLED.name, queuedBefore.state, "the queued run with the whole route can still leave the phone")
        val open = alice.openTo("bob").filter { it.kind == Kinds.PROJECTION_UPSERT }.associateBy { it.objectId }
        assertEquals(setOf("run-delivered", "run-queued"), open.keys)
        for ((id, row) in open) {
            assertTrue(row.objectVersion > firstToBob.getValue(id).objectVersion, "$id must replace the older version")
            assertTrue(row.activity().route.orEmpty().isNotEmpty(), "$id keeps the visible part of its route")
            assertEquals(0, hidden(row), "$id still shows points inside the zone")
        }
        // Carol's removals are still only on their way; the zone change must not record them as confirmed.
        assertEquals(carolRemovals.map { it.eventId }.toSet(), alice.openTo("carol").map { it.eventId }.toSet())
        for (id in listOf("run-delivered", "run-queued")) {
            val row = alice.sent("carol", "activity/$id")
            assertEquals(SentMarkers.REMOVED, row.contentHash)
            assertTrue(row.ackedVersion < row.version, "the removal of $id reads as confirmed before Carol confirmed it")
        }
    }
}
