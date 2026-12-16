package app.pulse4.android.di

import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Co příjemce podle aktuálních grantů, členství a dat už mít nemá, o to jeho aplikaci požádáme, aby to odebrala;
 * co se změnilo, dostane v nové verzi. Testy běží přes skutečnou ShareService, frontu a Room.
 */
class SharedDataRetractionTest {
    private val phones = SharePhones()

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.weightGrant(vararg recipients: String, fromDaysAgo: Long = 30, groupId: String? = null) = ShareGrant(
        "g1", self, recipients.toSet(), setOf(Field.WEIGHT),
        scope = TimeScope.from(today.minusDays(fromDaysAgo)), groupId = groupId, createdAtMs = 1,
    )

    @Test
    fun `a weighing marked as wrong is removed at a recipient that already received it`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("guest", day, 95.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob")).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(1, alice.share.planAndEnqueue(now))
        alice.ackAllTo("bob", now)

        // Označení vážení za chybné: měření se v téže transakci vyřadí a smaže.
        alice.db.observations().markDeleted(listOf("guest"))
        assertEquals(1, alice.share.planAndEnqueue(now + 60_000))

        val removal = alice.rowsTo("bob", day.toString()).single { it.kind == Kinds.PROJECTION_REMOVE }
        assertEquals(DeliveryState.QUEUED.name, removal.state)
        assertEquals(2L, removal.objectVersion, "the removal continues the version the recipient has")
    }

    @Test
    fun `a corrected value replaces the delivered one with a new version`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 95.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob")).isSuccess)
        val now = System.currentTimeMillis()
        alice.share.planAndEnqueue(now)
        alice.ackAllTo("bob", now)

        alice.putWeights(alice.weight("w1", day, 61.0))
        assertEquals(1, alice.share.planAndEnqueue(now + 60_000))

        val upserts = alice.rowsTo("bob", day.toString()).filter { it.kind == Kinds.PROJECTION_UPSERT }
        assertEquals(listOf(1L, 2L), upserts.map { it.objectVersion }.sorted())
    }

    @Test
    fun `unticking Activity in a grant removes the activities with routes already shared`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.today.minusDays(1)
        val start = day.atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
        val track = (0 until 50).map { TrackPoint(start + it * 1000L, 50.0 + it * 1e-4, 14.4 + it * 1e-4, heartRate = 140) }
        val act = alice.putActivity("garmin-1", start, track)
        alice.putWeights(alice.weight("w1", day, 61.0))
        val grant = alice.weightGrant("bob").copy(fields = setOf(Field.WEIGHT, Field.ACT_SUMMARY, Field.ACT_ROUTE))
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        alice.share.planAndEnqueue(now)
        assertTrue(alice.rowsTo("bob", act.id).any { it.kind == Kinds.PROJECTION_UPSERT }, "the activity with its route was shared")
        alice.ackAllTo("bob", now)

        // Úprava grantu ponechá id a vypustí pole aktivit.
        assertTrue(alice.share.saveGrantWithPolicy(grant.copy(fields = setOf(Field.WEIGHT))).isSuccess)
        alice.share.planAndEnqueue(now + 60_000)

        assertTrue(
            alice.rowsTo("bob", act.id).any { it.kind == Kinds.PROJECTION_REMOVE },
            "Bob keeps the activity and its GPS route after the owner stopped sharing activities",
        )
        assertTrue(
            alice.rowsTo("bob", day.toString()).none { it.kind == Kinds.PROJECTION_REMOVE },
            "the weight of that day is still shared and must stay",
        )
    }

    @Test
    fun `moving the start of a grant forward removes the older days even outside the new window`() {
        val alice = phones.phone("alice", "bob")
        val old = alice.today.minusDays(80)
        val recent = alice.today.minusDays(2)
        alice.putWeights(alice.weight("w-old", old, 60.0), alice.weight("w-new", recent, 61.0))
        val grant = alice.weightGrant("bob", fromDaysAgo = 90)
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(2, alice.share.planAndEnqueue(now))
        alice.ackAllTo("bob", now)

        assertTrue(alice.share.saveGrantWithPolicy(grant.copy(scope = TimeScope.from(alice.today.minusDays(10)))).isSuccess)
        alice.share.planAndEnqueue(now + 60_000)

        assertTrue(alice.rowsTo("bob", old.toString()).any { it.kind == Kinds.PROJECTION_REMOVE }, "the day before the new start stays at Bob")
        assertTrue(alice.rowsTo("bob", recent.toString()).none { it.kind == Kinds.PROJECTION_REMOVE })
    }

    @Test
    fun `a new privacy zone replaces the shared route with one that leaves the zone out`() {
        val alice = phones.phone("alice", "bob")
        val start = alice.today.minusDays(1).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
        val track = (0 until 200).map { TrackPoint(start + it * 1000L, 50.0 + it * 1e-4, 14.4, heartRate = 140) }
        val act = alice.putActivity("garmin-1", start, track)
        val grant = alice.weightGrant("bob").copy(fields = setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE))
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(1, alice.share.planAndEnqueue(now))
        alice.ackAllTo("bob", now)
        assertEquals(0, alice.share.planAndEnqueue(now + 1_000), "nothing changed, nothing is sent")

        alice.settings.privacyZones = listOf(PrivacyZone(50.0, 14.4, 300.0))
        assertEquals(1, alice.share.planAndEnqueue(now + 60_000))

        val versions = alice.rowsTo("bob", act.id).filter { it.kind == Kinds.PROJECTION_UPSERT }.map { it.objectVersion }.sorted()
        assertEquals(listOf(1L, 2L), versions, "the route that shows the start inside the zone was not replaced")
    }

    @Test
    fun `a removal is requested once and not repeated while it travels or after it is confirmed`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        val grant = alice.weightGrant("bob")
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        alice.share.planAndEnqueue(now)
        alice.ackAllTo("bob", now)
        alice.db.observations().markDeleted(listOf("w1"))
        assertEquals(1, alice.share.planAndEnqueue(now + 60_000))

        assertEquals(0, alice.share.planAndEnqueue(now + 120_000), "the removal is still queued")
        alice.ackAllTo("bob", now + 130_000)
        assertEquals(0, alice.share.planAndEnqueue(now + 180_000), "the removal was confirmed")
        assertEquals(1, alice.rowsTo("bob", day.toString()).count { it.kind == Kinds.PROJECTION_REMOVE })
        assertEquals("", alice.db.inbox().sent("bob", "daily/$day")?.contentHash, "the ledger records a confirmed removal")
    }

    @Test
    fun `removing a member from a circle asks the member's app to remove what it received`() {
        val alice = phones.phone("alice", "bob", "carol")
        val group = Group("grp", "Rodina", "alice", "alice", setOf("alice", "bob", "carol"), 1)
        alice.share.saveGroup(group)
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob", "carol", groupId = "grp")).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(2, alice.share.planAndEnqueue(now))
        alice.ackAllTo("bob", now)
        alice.ackAllTo("carol", now)

        alice.share.removeMemberFromGroup(group, "bob").getOrThrow()
        alice.share.planAndEnqueue(now + 60_000)

        val toBob = alice.rowsTo("bob", day.toString())
        assertTrue(
            toBob.any { it.kind == Kinds.PROJECTION_REMOVE },
            "Bob was removed from the circle and keeps the data: ${toBob.map { it.kind to it.state }}",
        )
        assertTrue(alice.rowsTo("carol", day.toString()).none { it.kind == Kinds.PROJECTION_REMOVE }, "Carol is still a member")
    }

    @Test
    fun `after the admin removes a member the other members' phones stop delivering to that member and ask for removal`() {
        val alice = phones.phone("alice", "bob", "carol") // správce
        val bob = phones.phone("bob", "alice", "carol")
        val group = Group("grp", "Rodina", "alice", "alice", setOf("alice", "bob", "carol"), 1)
        alice.share.saveGroup(group)
        bob.share.saveGroup(group)
        val days = (1L..3L).map { bob.today.minusDays(it) }
        bob.putWeights(*days.mapIndexed { i, d -> bob.weight("w$i", d, 70.0 + i) }.toTypedArray())
        val grant = ShareGrant(
            "gb", "bob", setOf("alice", "carol"), setOf(Field.WEIGHT),
            scope = TimeScope.from(bob.today.minusDays(30)), groupId = "grp", createdAtMs = 1,
        )
        assertTrue(bob.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(6, bob.share.planAndEnqueue(now)) // 3 dny × {alice, carol}
        // Jeden den už Carol dostala, zbylé dva na ni čekají ve frontě.
        val delivered = bob.openTo("carol").first()
        bob.outbox.onTransportResult(delivered.eventId, app.pulse4.sync.TransportResult.Handed, now)
        bob.outbox.onAck("carol", app.pulse4.sync.Ack(delivered.eventId, app.pulse4.sync.Ack.Status.ACCEPTED), now)

        // Správkyně Carol odebere; Bobův telefon změnu členství přijme a použije.
        alice.share.removeMemberFromGroup(group, "carol").getOrThrow()
        assertTrue(exchange(alice, bob, now + 1_000).any { it is Outcome.Applied })
        assertTrue("carol" !in bob.share.groups().getValue("grp").members)
        bob.share.planAndEnqueue(now + 60_000)

        val stillDue = bob.outbox.due(now + 3_600_000, recipient = "carol").filter { it.kind == Kinds.PROJECTION_UPSERT }
        assertTrue(stillDue.isEmpty(), "${stillDue.size} of Bob's projections addressed to the removed member are still due")
        val removal = bob.rowsTo("carol", delivered.objectId).filter { it.kind == Kinds.PROJECTION_REMOVE }
        assertEquals(1, removal.size, "Bob's phone does not ask Carol's app to remove the day she already has")
    }
}
