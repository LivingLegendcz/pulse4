package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OutboxDeliveryStateTest {
    private val josef = MessageBuilder("josef")

    private fun item(m: WireMessage, at: Long = 0) =
        OutboxItem(m.envelope.eventId, m.envelope.recipient, m.envelope.kind, m.envelope.objectType, m.envelope.objectId, m.envelope.objectVersion, m.envelope.grantRef, Wire.encode(m), at)

    @Test
    fun `STORED_IN_PROPAGATION retries after retry window and expires after TTL`() {
        val store = InMemoryOutboxStore()
        val limits = ProtocolLimits(
            unackedSummaryTtlMs = 7L * 24 * 3600 * 1000,
            storedPropagationRetryMs = 6L * 3600 * 1000,
            storedPropagationTtlMs = 14L * 24 * 3600 * 1000,
        )
        val ob = OutboxManager(store, limits)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-18", 1, "{}", 0)
        ob.enqueue(item(m, at = 0))

        ob.onTransportResult(m.envelope.eventId, TransportResult.StoredInPropagation, nowMs = 1_000L)
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(m.envelope.eventId)!!.state)
        assertTrue(ob.due(1_000L + 3600_000L).isEmpty())

        // After 6h retry window, item becomes due again so it never hangs forever
        assertEquals(1, ob.due(1_000L + limits.storedPropagationRetryMs).size)

        // At 8 days (existing test expectation), still STORED_IN_PROPAGATION
        assertTrue(ob.expireStale(8L * 24 * 3600 * 1000).isEmpty())
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(m.envelope.eventId)!!.state)

        // After 14 days TTL, expires for snapshot replacement
        assertEquals(listOf("bob" to "daily/2026-11-18"), ob.expireStale(15L * 24 * 3600 * 1000))
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(m.envelope.eventId)!!.state)
    }

    @Test
    fun `REJECTED ACK triggers snapshot reset in expireStale`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-18", 1, "{}", 0)
        ob.enqueue(item(m, at = 0))

        assertTrue(ob.onAck("bob", Ack(m.envelope.eventId, Ack.Status.REJECTED, "GAP")))
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(m.envelope.eventId)!!.state)

        // Next expireStale drains the reset so Services.kt resets sentLedger
        assertEquals(listOf("bob" to "daily/2026-11-18"), ob.expireStale(100L))
        assertTrue(ob.expireStale(200L).isEmpty())
    }

    @Test
    fun `N-2 enqueue supersedes pending PROJECTION_REMOVE when upsert follows and vice versa`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)

        // Verze na jednom objektu rostou napříč druhy: re-grant po odebrání dostane verzi odebrání + 1 (z evidence odeslaného).
        val rm1 = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-11-18", objectVersion = 1_000_000L, payload = "{}", nowMs = 1_000L)
        ob.enqueue(item(rm1, at = 1_000L))
        val up1 = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-18", objectVersion = 1_000_001L, payload = "{}", nowMs = 1_100L)
        val res1 = ob.enqueue(item(up1, at = 1_100L)) as EnqueueResult.Queued
        assertEquals(listOf(rm1.envelope.eventId), res1.superseded)
        assertEquals(DeliveryState.SUPERSEDED, store.find(rm1.envelope.eventId)!!.state)
        assertEquals(listOf(up1.envelope.eventId), ob.due(1_100L).map { it.eventId })

        val rm2 = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-11-18", objectVersion = 1_000_002L, payload = "{}", nowMs = 1_200L)
        val res2 = ob.enqueue(item(rm2, at = 1_200L)) as EnqueueResult.Queued
        assertEquals(listOf(up1.envelope.eventId), res2.superseded)
        assertEquals(DeliveryState.SUPERSEDED, store.find(up1.envelope.eventId)!!.state)
        assertEquals(listOf(rm2.envelope.eventId), ob.due(1_200L).map { it.eventId })
    }

    @Test
    fun `N-2 due masks older in-flight upsert when newer PROJECTION_REMOVE is queued`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)

        val oldUpsert = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-18", objectVersion = 1L, payload = "{}", nowMs = 1_000L)
        ob.enqueue(item(oldUpsert, at = 1_000L))
        ob.onTransportResult(oldUpsert.envelope.eventId, TransportResult.Handed, nowMs = 1_000L)

        val newerRemove = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-11-18", objectVersion = 2_000L, payload = "{}", nowMs = 2_000L)
        ob.enqueue(item(newerRemove, at = 2_000L))

        val dueIds = ob.due(100_000L).map { it.eventId }
        assertEquals(listOf(newerRemove.envelope.eventId), dueIds)
    }

    @Test
    fun `N-6 cancelForGrant cancels queued items referencing any contributing grantRef`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-18", 1L, "{}", 100L, grantRef = "g1")
        ob.enqueue(
            OutboxItem(
                m.envelope.eventId, "bob", m.envelope.kind, m.envelope.objectType, m.envelope.objectId,
                m.envelope.objectVersion, "g1", Wire.encode(m), 100L, grantRefs = listOf("g1", "g2"),
            )
        )

        val cancel = ob.cancelForGrant("g2")
        assertEquals(1, cancel.cancelled)
        assertEquals(DeliveryState.CANCELLED, store.find(m.envelope.eventId)!!.state)
    }

    @Test
    fun `RE-5 NOT_PERMITTED invokes onPermissionDenied callback without scheduling snapshot reset`() {
        val store = InMemoryOutboxStore()
        val denied = mutableListOf<Pair<String, String>>()
        val ob = OutboxManager(store, onPermissionDenied = { r, k -> denied += r to k })
        val m = josef.build("child", Kinds.PROJECTION_UPSERT, "own_weight", "w-1", 1_000L, "{}", 100L)
        ob.enqueue(item(m, at = 100L))

        assertTrue(ob.onAck("child", Ack(m.envelope.eventId, Ack.Status.REJECTED, RejectReason.NOT_PERMITTED.name)))
        assertEquals(DeliveryState.CANCELLED, store.find(m.envelope.eventId)!!.state)
        assertEquals(listOf("child" to "own_weight/w-1"), denied)
        assertTrue(ob.expireStale(200L).isEmpty())
    }

    @Test
    fun `R3-4 NOT_PERMITTED on family weight push keeps CANCELLED without invoking onPermissionDenied`() {
        val store = InMemoryOutboxStore()
        val denied = mutableListOf<Pair<String, String>>()
        val ob = OutboxManager(store, onPermissionDenied = { r, k -> denied += r to k })
        val m = josef.build("child", "family.weight.push", "own_weight", "w-1", 1L, "{}", 100L)
        ob.enqueue(item(m, at = 100L))

        assertTrue(ob.onAck("child", Ack(m.envelope.eventId, Ack.Status.REJECTED, RejectReason.NOT_PERMITTED.name)))
        assertEquals(DeliveryState.CANCELLED, store.find(m.envelope.eventId)!!.state)
        assertTrue(denied.isEmpty())
        assertTrue(ob.expireStale(200L).isEmpty())
    }

    @Test
    fun `a snapshot reset requested by a NEED_SNAPSHOT ack survives a process restart`() {
        val store = InMemoryOutboxStore()
        val before = OutboxManager(store)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-19", 3, "{}", nowMs = 1)
        before.enqueue(item(m, at = 1))
        before.onTransportResult(m.envelope.eventId, TransportResult.Handed, 2)
        assertTrue(before.onAck("bob", Ack(m.envelope.eventId, Ack.Status.NEED_SNAPSHOT)))
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(m.envelope.eventId)!!.state)

        // The ACK arrives in a pump; the planner (the only caller of expireStale) typically runs later in a new process.
        val afterRestart = OutboxManager(store)
        assertEquals(listOf("bob" to "daily/2026-10-19"), afterRestart.expireStale(3))
        assertTrue(afterRestart.expireStale(4).isEmpty(), "the request is handed over exactly once")
        assertTrue(OutboxManager(store).expireStale(5).isEmpty(), "and not again after another restart")
    }

    @Test
    fun `a deterministic rejection by the recipient is terminal and asks for no new snapshot`() {
        for (reason in OutboxManager.DETERMINISTIC_REJECTIONS) {
            val store = InMemoryOutboxStore()
            val ob = OutboxManager(store)
            val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 4, "{}", 1)
            ob.enqueue(item(m, at = 1))
            ob.onTransportResult(m.envelope.eventId, TransportResult.Handed, 2)

            // An older recipient: envelope version, kind or object type it does not know.
            assertTrue(ob.onAck("bob", Ack(m.envelope.eventId, Ack.Status.REJECTED, reason)))

            assertEquals(DeliveryState.REJECTED_BY_PEER, store.find(m.envelope.eventId)!!.state, reason)
            assertEquals(reason, store.find(m.envelope.eventId)!!.lastError)
            assertTrue(ob.expireStale(3).isEmpty(), "$reason must not start a regenerate-and-resend loop")
            assertTrue(ob.due(10L * 24 * 3600 * 1000).isEmpty(), "$reason: the same message is not retried")
            assertEquals(0, ob.requeuePermanentFailures(4), "$reason: a node change or manual sync does not bring it back")
        }
    }

    @Test
    fun `a re-grant queued after a removal is delivered even if the phone clock was moved back in between`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val t = 1_800_000_000_000L
        // Revoke while the clock is 1 h fast: the removal goes out with version max(now, v+1) and waits on the node.
        val rm = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-10-20", t, "{}", t)
        ob.enqueue(item(rm, at = t))
        ob.onTransportResult(rm.envelope.eventId, TransportResult.StoredInPropagation, t)
        // Clock corrected (-1 h), owner re-grants: the ledger gives version removeVersion + 1.
        val regrantAt = t - 3_600_000L
        val up = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", t + 1, "{}", regrantAt)
        ob.enqueue(item(up, at = regrantAt))

        assertTrue(ob.due(regrantAt).any { it.eventId == up.envelope.eventId }, "the newer upsert must not be masked by the older removal")

        ob.onAck("bob", Ack(rm.envelope.eventId, Ack.Status.ACCEPTED))
        assertEquals(DeliveryState.QUEUED, store.find(up.envelope.eventId)!!.state, "the ACK of the older removal must not supersede the re-grant")
    }

    @Test
    fun `a removal masks and supersedes an upsert of the same or a lower version only`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val older = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 5, "{}", 9_000L)
        ob.enqueue(item(older, at = 9_000L))
        ob.onTransportResult(older.envelope.eventId, TransportResult.Handed, 9_000L)
        // The removal is created "earlier" by the wall clock, but carries the higher version.
        val rm = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-10-20", 6, "{}", 1_000L)
        ob.enqueue(item(rm, at = 1_000L))

        assertEquals(listOf(rm.envelope.eventId), ob.due(10_000_000L).map { it.eventId })
        ob.onAck("bob", Ack(rm.envelope.eventId, Ack.Status.ACCEPTED))
        assertEquals(DeliveryState.SUPERSEDED, store.find(older.envelope.eventId)!!.state)
    }

    @Test
    fun `once a newer version left the phone the older open versions of the object are retired`() {
        val store = InMemoryOutboxStore()
        val cancelled = mutableListOf<String>()
        val ob = OutboxManager(store, onItemCancelled = { cancelled += it })
        // "Today" changes with every import while the recipient is away: every version is stored on the node.
        val ids = (1L..12L).map { v ->
            val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", v, "{\"v\":$v}", v * 1_000L)
            ob.enqueue(item(m, at = v * 1_000L))
            ob.onTransportResult(m.envelope.eventId, TransportResult.StoredInPropagation, v * 1_000L + 1)
            m.envelope.eventId
        }
        // Another object of the same recipient is not touched.
        val other = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-19", 1, "{}", 500L)
        ob.enqueue(item(other, at = 500L))
        ob.onTransportResult(other.envelope.eventId, TransportResult.StoredInPropagation, 501L)

        val open = store.all().filter { it.state in OPEN_STATES }.map { it.eventId }
        assertEquals(listOf(ids.last(), other.envelope.eventId).sorted(), open.sorted(), "one open message per object")
        assertEquals(ids.dropLast(1), cancelled, "the cached deposits of the retired versions are released")

        // A copy that was already on its way may still be confirmed; that is recorded, not ignored.
        assertTrue(ob.onAck("bob", Ack(ids.first(), Ack.Status.ACCEPTED)))
        assertEquals(DeliveryState.ACKED, store.find(ids.first())!!.state)
    }

    @Test
    fun `a message the node confirmed is not uploaded again before the node would drop it`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val day = 24L * 3600 * 1000
        val rm = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-10-20", 2, "{}", 0)
        ob.enqueue(item(rm, at = 0))
        ob.onTransportResult(rm.envelope.eventId, TransportResult.StoredInPropagation, 1_000L)

        assertTrue(ob.due(6L * 3600 * 1000 + 1_000L).isEmpty(), "no re-deposit after six hours")
        assertTrue(ob.due(29 * day).isEmpty(), "none for as long as the node keeps the message")

        // The user picked another propagation node: what waits on the old one is offered again at once.
        assertEquals(1, ob.redepositStored(10 * day))
        assertEquals(listOf(rm.envelope.eventId), ob.due(10 * day).map { it.eventId })
    }

    @Test
    fun `control messages nobody fetched are given up after their time limit without a snapshot request`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val day = 24L * 3600 * 1000
        val rm = josef.build("gone", Kinds.PROJECTION_REMOVE, "daily", "2026-10-20", 2, "{}", 0)
        val membership = josef.build("gone", Kinds.MEMBERSHIP_UPDATE, "group", "g1", 3, "{}", 0)
        val proposal = josef.build("gone", Kinds.PLAN_PROPOSAL, "proposal", "c1", 1, "{}", 0)
        listOf(rm, membership, proposal).forEach {
            ob.enqueue(item(it, at = 0))
            ob.onTransportResult(it.envelope.eventId, TransportResult.StoredInPropagation, 1_000L)
        }

        assertTrue(ob.expireStale(29 * day).isEmpty())
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(rm.envelope.eventId)!!.state)

        assertTrue(ob.expireStale(31 * day).isEmpty(), "an expired removal is re-created by the planner from the ledger, not by a snapshot request")
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(rm.envelope.eventId)!!.state)
        assertEquals(OutboxManager.CONTROL_TTL_EXPIRED, store.find(rm.envelope.eventId)!!.lastError)
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(membership.envelope.eventId)!!.state)
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(proposal.envelope.eventId)!!.state, "plan proposals keep waiting")
    }

    @Test
    fun `removing a contact keeps the control messages addressed to it`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val upsert = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-21", 1, "{}", 0)
        val remove = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-10-20", 2, "{}", 0)
        val revoke = josef.build("bob", Kinds.FAMILY_LINK_REVOKE, "family", "l1", 1, "{}", 0)
        val membership = josef.build("bob", Kinds.MEMBERSHIP_UPDATE, "group", "g1", 3, "{}", 0)
        listOf(upsert, remove, revoke, membership).forEach { ob.enqueue(item(it, at = 0)) }

        val result = ob.cancelForRecipient("bob", keepKinds = Kinds.control)

        assertEquals(1, result.cancelled)
        assertEquals(DeliveryState.CANCELLED, store.find(upsert.envelope.eventId)!!.state)
        listOf(remove, revoke, membership).forEach {
            assertEquals(DeliveryState.QUEUED, store.find(it.envelope.eventId)!!.state, it.envelope.kind)
        }
    }

    @Test
    fun `a full queue never drops a removal request`() {
        val store = InMemoryOutboxStore()
        val big = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-21", 1, """{"x":"${"a".repeat(300)}"}""", 0)
        val ob = OutboxManager(store, ProtocolLimits(maxQueueBytes = item(big).sizeBytes + 10L))
        assertTrue(ob.enqueue(item(big, at = 0)) is EnqueueResult.Queued)
        val next = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-22", 1, """{"x":"${"a".repeat(300)}"}""", 0)
        assertEquals(EnqueueResult.OverQuota, ob.enqueue(item(next, at = 0)))

        val remove = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-10-20", 2, "{}", 0)
        assertTrue(ob.enqueue(item(remove, at = 0)) is EnqueueResult.Queued)
    }

    @Test
    fun `enqueueing a removal reads only the open items of its own object, not the whole queue`() {
        val inner = InMemoryOutboxStore()
        var wholeQueueReads = 0
        val store = object : OutboxStore by inner {
            override fun all(): List<OutboxItem> = inner.all().also { wholeQueueReads++ }
            override fun openItems(): List<OutboxItem> = inner.openItems().also { wholeQueueReads++ }

            // Cílené čtení, jak ho databáze dělá dotazem na jeden objekt jednoho příjemce.
            override fun openFor(recipient: String, objectKey: String): List<OutboxItem> = inner.openFor(recipient, objectKey)
        }
        val ob = OutboxManager(store)
        val days = (1..20).map { "2026-10-%02d".format(it) }
        val upserts = days.associateWith { josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", it, 1, "{}", 0) }
        upserts.values.forEach { ob.enqueue(item(it)) }

        // Odvolané sdílení nebo odebraný kontakt: žádost o odebrání za každý den. Se čtením celé fronty při každém
        // zařazení to bylo N² přečtených zpráv.
        wholeQueueReads = 0
        days.forEach { assertTrue(ob.enqueue(item(josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", it, 2, "{}", 0))) is EnqueueResult.Queued) }

        assertEquals(0, wholeQueueReads)
        assertTrue(upserts.values.all { inner.find(it.envelope.eventId)!!.state == DeliveryState.SUPERSEDED }, "each removal still replaces the queued day")
        assertEquals(days.size, inner.openItems().count { it.kind == Kinds.PROJECTION_REMOVE && it.state == DeliveryState.QUEUED })
    }

    @Test
    fun `a batch is enqueued in one transaction under one hold of the queue lock and behaves like single enqueues`() {
        val inner = InMemoryOutboxStore()
        var transactions = 0
        var depth = 0
        val insertedUnder = mutableListOf<Pair<Boolean, Boolean>>()
        lateinit var ob: OutboxManager
        val store = object : OutboxStore by inner {
            override fun <T> inTransaction(block: () -> T): T {
                if (depth++ == 0) transactions++
                try { return block() } finally { depth-- }
            }

            override fun insert(item: OutboxItem) {
                insertedUnder += (depth > 0) to Thread.holdsLock(ob)
                inner.insert(item)
            }
        }
        val big = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-21", 1, """{"x":"${"a".repeat(300)}"}""", 0)
        ob = OutboxManager(store, ProtocolLimits(maxQueueBytes = item(big).sizeBytes + 10L))
        assertTrue(ob.enqueue(item(big, at = 0)) is EnqueueResult.Queued)
        transactions = 0
        insertedUnder.clear()

        val removal = josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-10-21", 2, "{}", 0)
        val overQuota = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-22", 1, """{"x":"${"a".repeat(300)}"}""", 0)
        val other = josef.build("bob", Kinds.PROJECTION_REMOVE, "activity", "a1", 5, "{}", 0)
        val results = ob.enqueueAll(listOf(item(removal), item(overQuota), item(other)))

        assertEquals(1, transactions, "one transaction for the whole batch")
        assertEquals(listOf(true to true, true to true), insertedUnder, "every insert inside the transaction and under the queue lock")
        // Stejné výsledky jako tři samostatná zařazení, ve stejném pořadí: odebrání nahradí den ve frontě, den přes
        // limit fronty se nezařadí, další odebrání ano.
        assertEquals(listOf(big.envelope.eventId), (results[0] as EnqueueResult.Queued).superseded)
        assertEquals(EnqueueResult.OverQuota, results[1])
        assertTrue(results[2] is EnqueueResult.Queued)
        assertEquals(DeliveryState.SUPERSEDED, inner.find(big.envelope.eventId)!!.state)
        assertEquals(null, inner.find(overQuota.envelope.eventId))
        assertTrue(ob.enqueueAll(emptyList()).isEmpty())
    }

    @Test
    fun `the store learns what the recipient answered in the same step as the state change`() {
        val outcomes = mutableListOf<Triple<String, PeerOutcome, Long>>()
        val store = object : OutboxStore by InMemoryOutboxStore() {
            override fun onPeerOutcome(item: OutboxItem, outcome: PeerOutcome, nowMs: Long) {
                outcomes += Triple(item.objectKey, outcome, item.objectVersion)
            }
        }
        val ob = OutboxManager(store)
        fun send(date: String, version: Long): String {
            val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", date, version, "{}", 0)
            ob.enqueue(item(m, at = 0))
            return m.envelope.eventId
        }
        ob.onAck("bob", Ack(send("2026-10-01", 1), Ack.Status.ACCEPTED), nowMs = 5)
        ob.onAck("bob", Ack(send("2026-10-02", 2), Ack.Status.STALE), nowMs = 5)
        ob.onAck("bob", Ack(send("2026-10-03", 3), Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name), nowMs = 5)
        ob.onAck("bob", Ack(send("2026-10-04", 4), Ack.Status.REJECTED, RejectReason.NOT_PERMITTED.name), nowMs = 5)
        ob.onAck("bob", Ack(send("2026-10-05", 5), Ack.Status.NEED_SNAPSHOT), nowMs = 5)

        assertEquals(
            listOf(
                Triple("daily/2026-10-01", PeerOutcome.CONFIRMED, 1L),
                Triple("daily/2026-10-02", PeerOutcome.STALE, 2L),
                Triple("daily/2026-10-03", PeerOutcome.REJECTED, 3L),
                Triple("daily/2026-10-04", PeerOutcome.NOT_PERMITTED, 4L),
                Triple("daily/2026-10-05", PeerOutcome.NEEDS_SNAPSHOT, 5L),
            ),
            outcomes,
        )
    }

    @Test
    fun `resetBackoffForManualSync makes deferred and backed-off items immediately due`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val mQueued = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-20", 1L, "{}", 1_000L)
        val mHanded = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-21", 1L, "{}", 1_010L)
        val mStored = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-19", 1L, "{}", 1_020L)
        ob.enqueue(item(mQueued, at = 1_000L))
        ob.enqueue(item(mHanded, at = 1_010L))
        ob.enqueue(item(mStored, at = 1_020L))

        ob.onTransportResult(mQueued.envelope.eventId, TransportResult.Failed("timeout"), nowMs = 2_000L)
        ob.deferRecipient("bob", nowMs = 2_000L, waitMs = 5 * 60_000L)
        ob.onTransportResult(mHanded.envelope.eventId, TransportResult.Handed, nowMs = 2_000L)
        ob.onTransportResult(mStored.envelope.eventId, TransportResult.StoredInPropagation, nowMs = 2_000L)

        // Before manual reset, nothing is due at t = 3_000L
        assertTrue(ob.due(3_000L).isEmpty())

        val reset = ob.resetBackoffForManualSync(nowMs = 3_000L)
        assertEquals(2, reset)
        val dueIds = ob.due(3_000L).map { it.eventId }
        assertEquals(listOf(mQueued.envelope.eventId, mHanded.envelope.eventId), dueIds)
        // STORED_IN_PROPAGATION stays untouched until PN retry or local Wi-Fi fast-track
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(mStored.envelope.eventId)!!.state)
    }
}
