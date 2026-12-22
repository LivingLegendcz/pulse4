package app.pulse4.android.di

import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.TransportResult
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Evidence odeslaného říká, co příjemce opravdu má: „zařazeno“ ještě není „doručeno“. Zpráva, která se ztratila,
 * byla zrušena nebo ji příjemce odmítl, se nepovažuje za doručenou, a příjemce, který o svou kopii přišel, ji
 * dostane znovu.
 */
class SentLedgerTruthTest {
    private val phones = SharePhones()

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.weightGrant(vararg recipients: String, groupId: String? = null) = ShareGrant(
        "g1", self, recipients.toSet(), setOf(Field.WEIGHT),
        scope = TimeScope.from(today.minusDays(30)), groupId = groupId, createdAtMs = 1,
    )

    private fun SharePhone.shareOneDayWith(recipient: String, nowMs: Long): String {
        val day = today.minusDays(1)
        putWeights(weight("w1", day, 61.0))
        assertTrue(share.saveGrantWithPolicy(weightGrant(recipient)).isSuccess)
        assertEquals(1, share.planAndEnqueue(nowMs))
        return day.toString()
    }

    @Test
    fun `a queued day is recorded as waiting and as confirmed only after the recipient acknowledged it`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val day = alice.shareOneDayWith("bob", now)

        val queued = assertNotNull(alice.db.inbox().sent("bob", "daily/$day"))
        assertTrue(queued.contentHash.startsWith(SentMarkers.PENDING_PREFIX), "a queued version must not read as delivered")
        assertEquals(0, alice.share.planAndEnqueue(now + 1_000), "the same version is still on its way")

        alice.ackAllTo("bob", now + 2_000)

        val confirmed = assertNotNull(alice.db.inbox().sent("bob", "daily/$day"))
        assertEquals(64, confirmed.contentHash.length, "after the ACK the ledger holds the plain content hash")
        assertEquals(0, alice.share.planAndEnqueue(now + 3_000))
    }

    @Test
    fun `a member added back to a circle gets the days that were still queued when the member was removed`() {
        val alice = phones.phone("alice", "bob", "carol")
        val group = Group("grp", "Rodina", "alice", "alice", setOf("alice", "bob", "carol"), 1)
        alice.share.saveGroup(group)
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob", "carol", groupId = "grp")).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(2, alice.share.planAndEnqueue(now))
        alice.ackAllTo("carol", now) // Bob je offline: jeho zpráva zůstává ve frontě

        val without = alice.share.removeMemberFromGroup(group, "bob").getOrThrow()
        val cancelled = alice.rowsTo("bob").filter { it.kind == Kinds.PROJECTION_UPSERT }
        assertTrue(cancelled.isNotEmpty() && cancelled.all { it.state == DeliveryState.CANCELLED.name }, "Bob's message never left the phone")

        // Správce Boba vrátí a vlastník potvrdí rozšíření sdílení.
        alice.share.saveAndBroadcastGroup(without.copy(members = without.members + "bob", version = without.version + 1))
        val narrowed = alice.share.grants().single { it.id == "g1" }
        assertTrue(alice.share.saveGrantWithPolicy(narrowed.copy(recipients = narrowed.recipients + "bob")).isSuccess)
        alice.share.planAndEnqueue(now + 60_000)

        val open = alice.openTo("bob").filter { it.kind == Kinds.PROJECTION_UPSERT && it.objectId == day.toString() }
        assertTrue(open.isNotEmpty(), "Bob is a recipient again and never received $day, but nothing is queued")
    }

    @Test
    fun `a day whose only message failed permanently and was purged is planned again`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        alice.shareOneDayWith("bob", now)
        val item = alice.outbox.due(now, recipient = "bob").single()
        // Propagation uzel vklad odmítl.
        alice.outbox.onTransportResult(item.eventId, TransportResult.Rejected(TransportResult.REJECTED_BY_NODE), now)
        assertEquals(DeliveryState.FAILED_PERMANENT.name, alice.db.outbox().find(item.eventId)!!.state)

        // Osm dní běhů na pozadí: žádná změna uzlu ani ruční synchronizace, nic položku nevrátí do fronty ...
        val dayMs = 86_400_000L
        for (d in 1..8) assertEquals(0, alice.share.planAndEnqueue(now + d * dayMs), "a parked failure is not duplicated")
        // ... a úklid fronty ji sedm dní po vzniku smaže.
        alice.db.outbox().purgeFinished(now + 8 * dayMs - 7 * dayMs)
        assertEquals(null, alice.db.outbox().find(item.eventId))

        assertEquals(1, alice.share.planAndEnqueue(now + 8 * dayMs + 1), "the only message was never delivered and is gone, yet nothing is planned")
    }

    @Test
    fun `a snapshot asked for by the recipient is sent even when the app was restarted in between`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val day = alice.shareOneDayWith("bob", now)
        alice.ackAllTo("bob", now, status = Ack.Status.NEED_SNAPSHOT)

        // Proces skončil dřív, než proběhlo další plánování.
        val afterRestart = phones.restarted(alice)
        assertEquals(1, afterRestart.share.planAndEnqueue(now + 60_000), "the recipient's request for a snapshot was lost with the process")
        assertEquals(2L, afterRestart.openTo("bob").single { it.objectId == day }.objectVersion)
    }

    @Test
    fun `content the recipient's app rejected is not offered again until it changes`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val day = alice.shareOneDayWith("bob", now)
        alice.ackAllTo("bob", now, status = Ack.Status.REJECTED, reason = RejectReason.UNKNOWN_SCHEMA.name)
        assertEquals(DeliveryState.REJECTED_BY_PEER.name, alice.rowsTo("bob", day).single().state)

        val hourMs = 3_600_000L
        for (h in 1..48) assertEquals(0, alice.share.planAndEnqueue(now + h * hourMs), "the same content is sent again and again")

        alice.putWeights(alice.weight("w1", alice.today.minusDays(1), 62.5))
        assertEquals(1, alice.share.planAndEnqueue(now + 49 * hourMs), "changed content is worth another try")
    }

    @Test
    fun `content the recipient may not take is not offered again every day`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val day = alice.shareOneDayWith("bob", now)
        alice.ackAllTo("bob", now, status = Ack.Status.REJECTED, reason = RejectReason.NOT_PERMITTED.name)
        assertEquals(DeliveryState.CANCELLED.name, alice.rowsTo("bob", day).single().state)

        val hourMs = 3_600_000L
        for (h in 1..72) assertEquals(0, alice.share.planAndEnqueue(now + h * hourMs), "refused again and again, hour $h")
        // after a week it is worth another try (the recipient may have changed its mind and lost its request on the way)
        assertEquals(1, alice.share.planAndEnqueue(now + 8 * 24 * hourMs))
    }

    @Test
    fun `when the recipient already holds a higher version the next one is numbered above it`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val day = alice.shareOneDayWith("bob", now)
        // Příjemce má u dne vyšší verzi, než jakou evidujeme (např. evidence obnovená ze starší zálohy).
        alice.ackAllTo("bob", now + 1_000, status = Ack.Status.STALE)

        assertEquals(1, alice.share.planAndEnqueue(now + 60_000))

        val resent = alice.openTo("bob").single { it.objectId == day }
        assertTrue(resent.objectVersion > now, "version ${resent.objectVersion} would be dropped as stale again")
    }

    @Test
    fun `a recipient that answers stale even to a clock version is not sent the same content in every cycle`() {
        val alice = phones.phone("alice", "bob")
        val now = System.currentTimeMillis()
        val day = alice.shareOneDayWith("bob", now)
        alice.ackAllTo("bob", now + 1_000, status = Ack.Status.STALE)
        assertEquals(1, alice.share.planAndEnqueue(now + 60_000), "one more try with a version above the clock")
        // Příjemce odpoví stejně i na verzi podle hodin (kopie s časem z budoucnosti, nebo aplikace, která řadí jinak).
        alice.ackAllTo("bob", now + 61_000, status = Ack.Status.STALE)

        val hourMs = 3_600_000L
        for (h in 1..48) assertEquals(0, alice.share.planAndEnqueue(now + h * hourMs), "the same content is sent again and again")

        alice.putWeights(alice.weight("w1", alice.today.minusDays(1), 62.5))
        assertEquals(1, alice.share.planAndEnqueue(now + 49 * hourMs), "changed content is worth another try")
        assertEquals(day, alice.openTo("bob").single().objectId)
    }

    @Test
    fun `a recipient that deleted the contact and paired again gets the shared history back`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        val days = (1L..5L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 60.0 + i) }.toTypedArray())
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob")).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(5, alice.share.planAndEnqueue(now))
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(5, bob.receivedFrom("alice").size)

        // Bob kontakt odebere (jeho přijatá data se smažou) a později se oba spárují znovu.
        bob.share.deleteContact("alice", now + 1_000).getOrThrow()
        assertEquals(0, bob.receivedFrom("alice").size)
        bob.pairWith("alice", verifiedAtMs = 2)
        alice.pairWith("bob", verifiedAtMs = 2)

        alice.putWeights(alice.weight("w-new", alice.today, 66.0))
        alice.share.planAndEnqueue(now + 60_000)
        exchange(alice, bob, now + 60_000)

        assertEquals((days + alice.today).map { it.toString() }.sorted(), bob.receivedFrom("alice"))
    }

    @Test
    fun `a recipient that paired again asks for the history when the owner did not scan anything`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        val days = (1L..5L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 60.0 + i) }.toTypedArray())
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob")).isSuccess)
        val now = System.currentTimeMillis()
        alice.share.planAndEnqueue(now)
        bob.share.planAndEnqueue(now)
        exchange(alice, bob, now)

        // Bob Alici odebere a znovu naskenuje její kód. Alice Boba mezi kontakty má dál a nic neskenuje.
        bob.share.deleteContact("alice", now + 1_000).getOrThrow()
        bob.pairWith("alice", verifiedAtMs = now + 2_000)
        bob.share.planAndEnqueue(now + 60_000)
        assertTrue(bob.openTo("alice").any { it.kind == Kinds.SNAPSHOT_REQUEST }, "Bob's app does not ask Alice to send the history again")

        assertTrue(exchange(bob, alice, now + 61_000).all { it is Outcome.Applied })
        assertEquals(5, alice.share.planAndEnqueue(now + 62_000))
        exchange(alice, bob, now + 63_000)

        assertEquals(days.map { it.toString() }.sorted(), bob.receivedFrom("alice"))
    }

    @Test
    fun `repeated snapshot requests from one contact do not make the owner send everything again and again`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob")).isSuccess)
        val now = System.currentTimeMillis()
        alice.share.planAndEnqueue(now)
        alice.ackAllTo("bob", now)

        alice.share.onProjectionSnapshotRequest("bob", now + 1_000)
        assertEquals(1, alice.share.planAndEnqueue(now + 2_000))
        alice.ackAllTo("bob", now + 3_000)

        alice.share.onProjectionSnapshotRequest("bob", now + 60_000)
        assertEquals(0, alice.share.planAndEnqueue(now + 61_000), "a second request within a few hours is not served")
    }

    @Test
    fun `sharing with a circle queues nothing for a member this phone has no key for, and starts once they pair`() {
        val alice = phones.phone("alice", "bob")
        // Kruh založil Bob a přidal své kontakty Alici a Davea; Alice a Dave se spolu nikdy nespárovali.
        val group = Group("grp", "Běžci", "bob", "bob", setOf("alice", "bob", "dave"), 1)
        alice.share.saveGroup(group)
        val days = (1L..10L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 60.0 + i) }.toTypedArray())
        val grant = alice.weightGrant(*(group.members - "alice").toTypedArray(), groupId = "grp")
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(10, alice.share.planAndEnqueue(now), "ten days for Bob only")

        assertTrue(alice.rowsTo("dave").isEmpty(), "projections are queued for 'dave', for whom this phone has no public key")
        assertEquals(listOf("dave"), alice.share.unpairedRecipients("grp"))

        alice.pairWith("dave", verifiedAtMs = now)
        assertEquals(10, alice.share.planAndEnqueue(now + 60_000), "after pairing Dave gets the shared days")
        assertTrue(alice.share.unpairedRecipients("grp").isEmpty())
    }
}
