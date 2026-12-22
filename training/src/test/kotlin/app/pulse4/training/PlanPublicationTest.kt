package app.pulse4.training

import app.pulse4.domain.Sport
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.AckSink
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import java.time.LocalDate
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val tempo = Workout("w1", "Tempo", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), "josef")

private fun unit(id: String, date: String = "2026-11-02") = ScheduledWorkout(id, tempo.copy(id = id), "josef", date)

private fun planGrant(id: String, recipients: Set<String>, right: PlanRight, plan: String = "p1", revoked: Long? = null) = ShareGrant(
    id = id, ownerId = "josef", recipients = recipients, fields = emptySet(), planRights = mapOf(plan to right),
    scope = TimeScope.continuousFrom(LocalDate.parse("2026-11-01")), createdAtMs = 0, revokedAtMs = revoked,
)

/** Receiver store v paměti (stejný jako v testech příjmu). */
private class MemoryReceiverStore(val contacts: Set<String>) : ReceiverStore {
    val receipts = HashMap<String, String>()
    val objs = HashMap<String, Pair<Long, String>>()
    override fun <T> inTransaction(block: () -> T) = block()
    override fun isVerifiedContact(identity: String) = identity in contacts
    override fun receiptHash(eventId: String) = receipts[eventId]
    override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) { receipts[eventId] = contentHash }
    override fun objectVersion(author: String, objectType: String, objectId: String) = objs["$author|$objectType|$objectId"]?.first
    override fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String) {
        objs["$author|$objectType|$objectId"] = version to payload
    }
    override fun removeObject(author: String, objectType: String, objectId: String, version: Long) { objs.remove("$author|$objectType|$objectId") }
    override fun group(groupId: String): Group? = null
    override fun putGroup(group: Group) = Unit
}

/** Co má vlastník plánu u koho mít: kopie pro diváky a odpovědi autorům návrhů (A-02). */
class PlanPublicationTest {
    private val head = PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a")))

    private fun desired(st: PlanStore, grants: List<ShareGrant>) =
        PlanPublication.desired("josef", st, listOf("p1"), grants) { it.recipients }

    private fun List<PlanPublication.Desired>.replicaFor(who: String) =
        single { it.recipient == who && it.kind == Kinds.PLAN_REVISION }.let { assertNotNull(PlanWire.decodeReplica(it.payload)) }

    private fun List<PlanPublication.Desired>.decisionFor(who: String, proposalId: String) =
        single { it.recipient == who && it.kind == Kinds.PLAN_DECISION && it.objectId == proposalId }
            .let { Wire.json.decodeFromString(ProposalDecision.serializer(), it.payload) }

    @Test
    fun `owner accepting a pending proposal produces a decision for the proposer and a revision for viewers`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val grants = listOf(planGrant("g-eva", setOf("eva"), PlanRight.PROPOSE))
        val service = PlanService(st)
        val rx = Receiver("josef", MemoryReceiverStore(setOf("eva")), PlanSyncHandlers(service).handlers(), AckSink { _, _ -> })
        val proposal = ChangeProposal("c1", "p1", 1, "eva", listOf(PlanOp.Add(unit("b", "2026-11-04"))), 10)
        val msg = MessageBuilder("eva") { "e1" }.build(
            "josef", Kinds.PLAN_PROPOSAL, PlanPublication.PROPOSAL_OBJECT, "c1", 1,
            Wire.json.encodeToString(ChangeProposal.serializer(), proposal), 10,
        )
        assertIs<Outcome.Applied>(rx.receive("eva", Wire.encode(msg), 10))
        val before = desired(st, grants)
        assertEquals(ProposalStatus.PENDING, before.decisionFor("eva", "c1").status, "eva vidí „čeká na rozhodnutí“")
        assertEquals(1L, before.replicaFor("eva").revision.revision)

        assertIs<SubmitResult.Accepted>(service.decide("c1", true, 20, "josef"))
        val after = desired(st, grants)
        val decision = after.decisionFor("eva", "c1")
        assertEquals(ProposalStatus.ACCEPTED, decision.status)
        assertEquals(2L, decision.newRevision)
        val replica = after.replicaFor("eva")
        assertEquals(2L, replica.revision.revision)
        assertEquals(setOf("a", "b"), replica.revision.workouts.map { it.id }.toSet())
        assertEquals(PlanRight.PROPOSE, replica.right)
        assertEquals(listOf("g-eva"), after.single { it.kind == Kinds.PLAN_REVISION }.grantIds, "kopie nese grant, jehož odvolání ji zruší")
        assertEquals(emptyList(), after.single { it.kind == Kinds.PLAN_DECISION }.grantIds, "odpověď na vlastní návrh ke grantu nepatří")
    }

    @Test
    fun `owner's own edit of a shared plan produces a revision for the plan's viewers`() {
        val st = InMemoryPlanStore(head)
        val grants = listOf(planGrant("g-eva", setOf("eva"), PlanRight.VIEW))
        val service = PlanService(st)
        assertIs<SubmitResult.Accepted>(
            service.submit(ChangeProposal("own1", "p1", 1, "josef", listOf(PlanOp.Add(unit("c", "2026-11-05"))), 30), 30),
        )
        assertEquals(2L, st.head("p1")!!.revision)
        val out = desired(st, grants)
        assertEquals(2L, out.replicaFor("eva").revision.revision)
        assertTrue(out.none { it.kind == Kinds.PLAN_DECISION }, "vlastní úprava není návrh a nikomu se na ni neodpovídá")
        assertNull(st.proposal("own1"), "vlastní úpravy se jako návrhy neukládají")
    }

    @Test
    fun `viewer gets the highest right of all grants and revoked grants or the owner get nothing`() {
        val st = InMemoryPlanStore(head)
        val grants = listOf(
            planGrant("g1", setOf("eva", "tom"), PlanRight.VIEW),
            planGrant("g2", setOf("eva", "josef"), PlanRight.EDIT),
            planGrant("g3", setOf("ann"), PlanRight.EDIT, revoked = 5),
            planGrant("g4", setOf("bob"), PlanRight.EDIT, plan = "other"),
        )
        val viewers = PlanPublication.viewers("p1", grants) { it.recipients }
        assertEquals(setOf("eva", "tom"), viewers.keys)
        assertEquals(PlanRight.EDIT, viewers.getValue("eva").right)
        assertEquals(listOf("g1", "g2"), viewers.getValue("eva").grantIds)
        assertEquals(PlanRight.VIEW, viewers.getValue("tom").right)
        assertEquals(setOf("eva", "tom"), desired(st, grants).map { it.recipient }.toSet())
    }

    @Test
    fun `plan that belongs to someone else publishes nothing`() {
        val st = InMemoryPlanStore(head.copy(ownerId = "old-identity"))
        assertEquals(emptyList(), desired(st, listOf(planGrant("g", setOf("eva"), PlanRight.EDIT))))
    }

    @Test
    fun `rejected and conflicting proposals are answered with their state`() {
        val st = InMemoryPlanStore(PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a"), unit("b"))))
        st.grant("p1", "eva", PlanRight.PROPOSE); st.grant("p1", "tom", PlanRight.PROPOSE)
        val service = PlanService(st)
        service.submit(ChangeProposal("e1", "p1", 1, "eva", listOf(PlanOp.Remove("a")), 1), 1)
        service.submit(ChangeProposal("t1", "p1", 1, "tom", listOf(PlanOp.Replace(unit("a", "2026-11-09"))), 2), 2)
        service.submit(ChangeProposal("t2", "p1", 1, "tom", listOf(PlanOp.Remove("b")), 3), 3)
        assertIs<SubmitResult.Accepted>(service.decide("e1", true, 4, "josef"))
        assertIs<SubmitResult.Conflict>(service.decide("t1", true, 5, "josef"))
        assertIs<SubmitResult.Rejected>(service.decide("t2", false, 6, "josef"))
        val grants = listOf(planGrant("g", setOf("eva", "tom"), PlanRight.PROPOSE))
        val out = desired(st, grants)
        val conflict = out.decisionFor("tom", "t1")
        assertEquals(ProposalStatus.CONFLICT, conflict.status)
        assertEquals(setOf("a"), assertNotNull(conflict.diff).overlap)
        assertEquals(ProposalStatus.REJECTED, out.decisionFor("tom", "t2").status)
        assertEquals(ProposalStatus.ACCEPTED, out.decisionFor("eva", "e1").status)
    }

    @Test
    fun `decision still reaches a proposer whose right was revoked meanwhile`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        service.submit(ChangeProposal("c1", "p1", 1, "eva", listOf(PlanOp.Remove("a")), 1), 1)
        st.revoke("p1", "eva")
        assertIs<SubmitResult.Rejected>(service.decide("c1", false, 2, "josef"))
        val out = desired(st, emptyList())
        assertEquals(listOf(Kinds.PLAN_DECISION), out.map { it.kind }, "kopie plánu už ne, odpověď na vlastní návrh ano")
        assertEquals(emptyList(), out.single().grantIds)
    }

    @Test
    fun `replica carries the viewer's right and older readers still decode the plan`() {
        val payload = PlanWire.replicaPayload(head, PlanRight.COPY)
        assertEquals(head.copy(touchedIds = emptySet()), Wire.json.decodeFromString(PlanRevision.serializer(), payload))
        val replica = assertNotNull(PlanWire.decodeReplica(payload))
        assertEquals(PlanRight.COPY, replica.right)
        assertNull(replica.trimmedBefore)
        // Zpráva starší verze (čistá revize) se čte také, jen bez práva.
        val legacy = assertNotNull(PlanWire.decodeReplica(Wire.json.encodeToString(PlanRevision.serializer(), head)))
        assertNull(legacy.right)
        assertNull(PlanWire.decodeReplica("{\"planId\":1}"))
    }

    @Test
    fun `oversized plan keeps the newest workouts within the event budget`() {
        val start = LocalDate.parse("2026-01-01")
        val many = (0 until 900).map { i -> unit("u$i", start.plusDays(i / 2L).toString()) }
        val big = head.copy(workouts = many.shuffled(java.util.Random(7)))
        val payload = PlanWire.replicaPayload(big, PlanRight.VIEW)
        assertTrue(
            Wire.json.encodeToString(String.serializer(), payload).toByteArray().size <= PlanWire.REPLICA_BUDGET_BYTES,
            "kopie se vejde do limitu události",
        )
        val replica = assertNotNull(PlanWire.decodeReplica(payload))
        val trimmedBefore = assertNotNull(replica.trimmedBefore)
        assertTrue(replica.revision.workouts.size in 1 until many.size)
        assertTrue(replica.revision.workouts.all { it.date >= trimmedBefore })
        assertTrue(replica.revision.workouts.any { it.id == "u899" }, "nejnovější jednotka zůstává")
        assertEquals(payload, PlanWire.replicaPayload(big, PlanRight.VIEW), "stejná hlava = stejný obsah")
    }

    @Test
    fun `same state gives the same content so nothing is sent again`() {
        val st = InMemoryPlanStore(head)
        val grants = listOf(planGrant("g", setOf("eva"), PlanRight.VIEW))
        assertEquals(desired(st, grants).map { it.contentHash }, desired(st, grants).map { it.contentHash })
    }
}

/** Kopie plánu a odpovědi u příjemce (PLAN_REVISION / PLAN_DECISION) a návrhy u vlastníka. */
class PlanReplicaReceiveTest {
    private val head = PlanRevision("p1", "josef", 7, 6, "josef", 0, listOf(unit("a")))

    private fun receiver(store: MemoryReceiverStore, service: PlanService = PlanService(InMemoryPlanStore(head))) =
        Receiver("tom", store, PlanSyncHandlers(service).handlers(), AckSink { _, _ -> })

    @Test
    fun `replica order follows the envelope version not the revision number`() {
        val store = MemoryReceiverStore(setOf("josef"))
        val rx = receiver(store)
        val b = MessageBuilder("josef")
        val payload = PlanWire.replicaPayload(head, PlanRight.VIEW)
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(b.build("tom", Kinds.PLAN_REVISION, "plan", "p1", 1, payload, 1)), 1))
        val newer = PlanWire.replicaPayload(head.copy(revision = 8), PlanRight.EDIT)
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(b.build("tom", Kinds.PLAN_REVISION, "plan", "p1", 2, newer, 2)), 2))
        assertIs<Outcome.Stale>(rx.receive("josef", Wire.encode(b.build("tom", Kinds.PLAN_REVISION, "plan", "p1", 2, payload, 3)), 3))
        assertEquals(2L to newer, store.objs.getValue("josef|plan|p1"))
    }

    @Test
    fun `replica under another plan id or from a non owner is refused`() {
        val store = MemoryReceiverStore(setOf("josef", "eva"))
        val rx = receiver(store)
        val payload = PlanWire.replicaPayload(head, PlanRight.VIEW)
        val wrongId = MessageBuilder("josef").build("tom", Kinds.PLAN_REVISION, "plan", "p2", 1, payload, 1)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(rx.receive("josef", Wire.encode(wrongId), 1)).reason)
        val notOwner = MessageBuilder("eva").build("tom", Kinds.PLAN_REVISION, "plan", "p1", 1, payload, 2)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(rx.receive("eva", Wire.encode(notOwner), 2)).reason)
        assertTrue(store.objs.isEmpty())
    }

    @Test
    fun `decision must name the proposal it answers`() {
        val store = MemoryReceiverStore(setOf("josef"))
        val rx = receiver(store)
        val d = Wire.json.encodeToString(ProposalDecision.serializer(), ProposalDecision("c1", "p1", ProposalStatus.PENDING))
        val b = MessageBuilder("josef")
        val wrong = b.build("tom", Kinds.PLAN_DECISION, "decision", "c2", 1, d, 1)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(rx.receive("josef", Wire.encode(wrong), 1)).reason)
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(b.build("tom", Kinds.PLAN_DECISION, "decision", "c1", 1, d, 2)), 2))
        val accepted = Wire.json.encodeToString(ProposalDecision.serializer(), ProposalDecision("c1", "p1", ProposalStatus.ACCEPTED, 8))
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(b.build("tom", Kinds.PLAN_DECISION, "decision", "c1", 2, accepted, 3)), 3))
        assertIs<Outcome.Stale>(rx.receive("josef", Wire.encode(b.build("tom", Kinds.PLAN_DECISION, "decision", "c1", 1, d, 4)), 4))
        assertEquals(2L to accepted, store.objs.getValue("josef|decision|c1"))
    }

    @Test
    fun `invalid proposal from a collaborator is refused as invalid, not as missing permission`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val rx = Receiver("josef", MemoryReceiverStore(setOf("eva", "tom")), PlanSyncHandlers(PlanService(st)).handlers(), AckSink { _, _ -> })
        fun send(from: String, p: ChangeProposal, at: Long) = rx.receive(
            from,
            Wire.encode(MessageBuilder(from).build("josef", Kinds.PLAN_PROPOSAL, "proposal", p.id, 1, Wire.json.encodeToString(ChangeProposal.serializer(), p), at)),
            at,
        )
        val empty = send("eva", ChangeProposal("c1", "p1", 7, "eva", emptyList(), 1), 1)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(empty).reason)
        val noRight = send("tom", ChangeProposal("c2", "p1", 7, "tom", listOf(PlanOp.Remove("a")), 2), 2)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(noRight).reason)
        assertIs<Outcome.Applied>(send("eva", ChangeProposal("c3", "p1", 7, "eva", listOf(PlanOp.Remove("a")), 3), 3))
        // Tentýž návrh v nové zprávě se neuloží podruhé; cizí návrh se stejným ID nic nepřepíše.
        assertIs<Outcome.Applied>(send("eva", ChangeProposal("c3", "p1", 7, "eva", listOf(PlanOp.Remove("a")), 4), 4))
        st.grant("p1", "tom", PlanRight.PROPOSE)
        val hijack = send("tom", ChangeProposal("c3", "p1", 7, "tom", listOf(PlanOp.Add(unit("x"))), 5), 5)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(hijack).reason)
        assertEquals("eva", st.proposal("c3")!!.first.authorId)
        assertEquals(1, st.proposals("p1").size)
    }
}

/** Pravidla vlastníka plánu: idempotence návrhů, limity a bezpečný konflikt při zkrácené historii. */
class PlanServiceSafetyTest {
    private val head = PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a"), unit("b")))

    @Test
    fun `owner edit is rebased over a non overlapping accepted change but refused on overlap`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.EDIT)
        val service = PlanService(st)
        assertIs<SubmitResult.Accepted>(service.submit(ChangeProposal("e1", "p1", 1, "eva", listOf(PlanOp.Remove("a")), 1), 1))
        // Vlastník měl na obrazovce ještě revizi 1.
        val moved = assertIs<SubmitResult.Accepted>(
            service.submit(ChangeProposal("o1", "p1", 1, "josef", listOf(PlanOp.Replace(unit("b", "2026-11-20"))), 2), 2),
        )
        assertEquals(3L, moved.revision.revision)
        assertEquals("2026-11-20", moved.revision.workouts.single { it.id == "b" }.date)
        val clash = service.submit(ChangeProposal("o2", "p1", 2, "josef", listOf(PlanOp.Replace(unit("b", "2026-11-21"))), 3), 3)
        assertIs<SubmitResult.Rejected>(clash)
        assertEquals(3L, st.head("p1")!!.revision)
    }

    @Test
    fun `collaborator cannot flood the owner with open proposals`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        repeat(PlanService.MAX_OPEN_PER_AUTHOR) { i ->
            assertIs<SubmitResult.Pending>(service.submit(ChangeProposal("c$i", "p1", 1, "eva", listOf(PlanOp.Remove("a")), 1), 1))
        }
        assertIs<SubmitResult.Rejected>(service.submit(ChangeProposal("over", "p1", 1, "eva", listOf(PlanOp.Remove("a")), 1), 1))
        service.decide("c0", false, 2, "josef")
        assertIs<SubmitResult.Pending>(service.submit(ChangeProposal("next", "p1", 1, "eva", listOf(PlanOp.Remove("a")), 3), 3))
    }

    @Test
    fun `stale proposal whose history was pruned is never carried over silently`() {
        val st = PrunedStore(PlanRevision("p1", "josef", 50, 49, "josef", 0, listOf(unit("a"), unit("b"))), keepFrom = 45)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        service.submit(ChangeProposal("c1", "p1", 10, "eva", listOf(PlanOp.Remove("b")), 1), 1)
        val c = assertIs<SubmitResult.Conflict>(service.decide("c1", true, 2, "josef"))
        assertEquals(setOf("b"), c.diff.overlap, "revize 11–44 chybí: co návrh mění, bere se jako změněné")
        // Návrh z verze, jejíž následující revize jsou všechny k dispozici, se přenést dá.
        service.submit(ChangeProposal("c2", "p1", 46, "eva", listOf(PlanOp.Remove("b")), 3), 3)
        assertIs<SubmitResult.Accepted>(service.decide("c2", true, 4, "josef"))
    }

    @Test
    fun `history keeps a fixed number of revisions`() {
        assertEquals(31L, PlanHistory.oldestKept(50))
        assertEquals(PlanHistory.KEEP_REVISIONS.toLong(), 50L - PlanHistory.oldestKept(50) + 1)
    }

    /** Úložiště, ve kterém revize před [keepFrom] už byly smazány; hlava má číslo 50 a předchozí revize nic neměnily. */
    private class PrunedStore(head: PlanRevision, keepFrom: Long) : PlanStore {
        private val revs = (keepFrom until head.revision).map { head.copy(revision = it, parent = it - 1, touchedIds = emptySet()) } + head
        private val inner = InMemoryPlanStore(revs.first()).also { s -> revs.drop(1).forEach(s::saveRevision) }
        fun grant(planId: String, who: String, r: PlanRight) = inner.grant(planId, who, r)
        override fun head(planId: String) = inner.head(planId)
        override fun revisions(planId: String) = inner.revisions(planId)
        override fun saveRevision(r: PlanRevision) = inner.saveRevision(r)
        override fun saveProposal(p: ChangeProposal, status: ProposalStatus) = inner.saveProposal(p, status)
        override fun proposal(id: String) = inner.proposal(id)
        override fun rightOf(planId: String, authorId: String) = inner.rightOf(planId, authorId)
        override fun proposals(planId: String) = inner.proposals(planId)
    }
}
