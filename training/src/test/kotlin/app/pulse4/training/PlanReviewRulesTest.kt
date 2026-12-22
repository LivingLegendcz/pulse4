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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val DAY_MS = 24L * 3600 * 1000

private val easy = Workout("w", "Klus", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(1800))), "josef")

private fun unit(id: String, date: String = "2026-11-02", owner: String = "josef") = ScheduledWorkout(id, easy.copy(id = id, ownerId = owner), owner, date)

private fun proposal(id: String, who: String, base: Long, vararg ops: PlanOp, note: String? = null) =
    ChangeProposal(id, "p1", base, who, ops.toList(), 1, note)

private class Objects(val contacts: Set<String>) : ReceiverStore {
    val receipts = HashMap<String, String>()
    val objs = LinkedHashMap<Triple<String, String, String>, Pair<Long, String>>()
    override fun <T> inTransaction(block: () -> T) = block()
    override fun isVerifiedContact(identity: String) = identity in contacts
    override fun receiptHash(eventId: String) = receipts[eventId]
    override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) { receipts[eventId] = contentHash }
    override fun objectVersion(author: String, objectType: String, objectId: String) = objs[Triple(author, objectType, objectId)]?.first
    override fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String) {
        objs[Triple(author, objectType, objectId)] = version to payload
    }
    override fun removeObject(author: String, objectType: String, objectId: String, version: Long) { objs.remove(Triple(author, objectType, objectId)) }
    override fun objectIds(author: String, objectType: String) = objs.keys.filter { it.first == author && it.second == objectType }.map { it.third }
    override fun group(groupId: String): Group? = null
    override fun putGroup(group: Group) = Unit
}

/** Šestý audit, nález 23: návrh nesmí přežít právo svého autora. */
class PlanProposalRightTest {
    private val head = PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a"), unit("b")))

    @Test
    fun `pending proposal cannot be accepted after its author lost the right`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        assertIs<SubmitResult.Pending>(service.submit(proposal("c1", "eva", 1, PlanOp.Remove("a")), 1))
        st.revoke("p1", "eva")

        val r = assertIs<SubmitResult.Rejected>(service.decide("c1", true, 2, "josef"))
        assertEquals(PlanRejection.RIGHT_WITHDRAWN, r.why)
        assertEquals(1L, st.head("p1")!!.revision, "plán se nezměnil")
        assertEquals(ProposalStatus.REJECTED, st.proposal("c1")!!.second, "návrh je vyřízený, nezůstává k přijetí")
        assertEquals(PlanRejection.ALREADY_DECIDED, assertIs<SubmitResult.Rejected>(service.decide("c1", true, 3, "josef")).why)
    }

    @Test
    fun `right lowered to view counts as lost and a conflict proposal is not accepted either`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.EDIT)
        st.grant("p1", "tom", PlanRight.EDIT)
        val service = PlanService(st)
        assertIs<SubmitResult.Accepted>(service.submit(proposal("t1", "tom", 1, PlanOp.Remove("a")), 1))
        assertIs<SubmitResult.Conflict>(service.submit(proposal("e1", "eva", 1, PlanOp.Remove("b")), 2))
        st.grant("p1", "eva", PlanRight.VIEW)

        assertEquals(PlanRejection.RIGHT_WITHDRAWN, assertIs<SubmitResult.Rejected>(service.decide("e1", true, 3, "josef")).why)
        assertEquals(setOf("b"), st.head("p1")!!.workouts.map { it.id }.toSet())
    }

    @Test
    fun `upkeep rejects open proposals of authors without the right and tells them why`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        st.grant("p1", "tom", PlanRight.PROPOSE)
        val service = PlanService(st)
        service.submit(proposal("e1", "eva", 1, PlanOp.Remove("a")), 1)
        service.submit(proposal("e2", "eva", 1, PlanOp.Remove("b")), 2)
        service.submit(proposal("t1", "tom", 1, PlanOp.Remove("a")), 3)
        st.revoke("p1", "eva")

        val done = service.upkeep("p1", "josef", 10)
        assertEquals(listOf("e1", "e2"), done.withdrawn.sorted())
        assertEquals(ProposalStatus.REJECTED, st.proposal("e1")!!.second)
        assertEquals(ProposalStatus.PENDING, st.proposal("t1")!!.second, "tom právo má, jeho návrh čeká dál")
        assertEquals(0, st.openProposalCount("p1", "eva"))

        // Odpověď autorovi nese důvod jako kód; kopii plánu už nedostane.
        val grants = listOf(
            ShareGrant(
                id = "g-tom", ownerId = "josef", recipients = setOf("tom"), fields = emptySet(), planRights = mapOf("p1" to PlanRight.PROPOSE),
                scope = TimeScope.continuousFrom(LocalDate.parse("2026-11-01")), createdAtMs = 0,
            ),
        )
        val out = PlanPublication.desired("josef", st, listOf("p1"), grants) { it.recipients }
        val toEva = out.filter { it.recipient == "eva" }
        assertEquals(listOf(Kinds.PLAN_DECISION, Kinds.PLAN_DECISION), toEva.map { it.kind })
        val d = Wire.json.decodeFromString(ProposalDecision.serializer(), toEva.first().payload)
        assertEquals(ProposalStatus.REJECTED, d.status)
        assertEquals(PlanRejection.RIGHT_WITHDRAWN.name, d.reason)
        // Návrh zamítnutý vlastníkem důvod nenese.
        service.decide("t1", false, 11, "josef")
        val toTom = PlanPublication.desired("josef", st, listOf("p1"), grants) { it.recipients }.single { it.kind == Kinds.PLAN_DECISION && it.recipient == "tom" }
        assertNull(Wire.json.decodeFromString(ProposalDecision.serializer(), toTom.payload).reason)
        assertEquals(emptyList(), service.upkeep("p1", "josef", 12).withdrawn, "druhý běh už nic nemění")
    }

    @Test
    fun `upkeep leaves a plan of another owner alone`() {
        val st = InMemoryPlanStore(head.copy(ownerId = "old-identity"))
        st.saveProposal(proposal("c1", "eva", 1, PlanOp.Remove("a")), ProposalStatus.PENDING)
        assertEquals(PlanService.Upkeep(emptyList(), emptyList()), PlanService(st).upkeep("p1", "josef", 5))
        assertEquals(ProposalStatus.PENDING, st.proposal("c1")!!.second)
    }
}

/** Šestý audit, nález 22: návrhy u vlastníka nerostou bez omezení. */
class PlanProposalRetentionTest {
    private val head = PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a")))

    @Test
    fun `decided proposals are deleted after the retention time and open ones never`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        service.submit(proposal("old", "eva", 1, PlanOp.Add(unit("x"))), 1)
        service.submit(proposal("waiting", "eva", 1, PlanOp.Add(unit("y"))), 2)
        service.decide("old", false, 1_000, "josef")

        assertEquals(emptyList(), service.upkeep("p1", "josef", 1_000 + ProposalRetention.KEEP_DECIDED_MS - 1).deleted)
        assertNotNull(st.proposal("old"))
        assertEquals(listOf("old"), service.upkeep("p1", "josef", 1_000 + ProposalRetention.KEEP_DECIDED_MS).deleted)
        assertNull(st.proposal("old"))
        assertEquals(ProposalStatus.PENDING, st.proposal("waiting")!!.second, "čekající návrh se nemaže, ani když je starý")
    }

    @Test
    fun `only the newest decided proposals of each author are kept`() {
        val now = 100 * DAY_MS
        val evas = (1..ProposalRetention.KEEP_DECIDED_PER_AUTHOR + 3).map { ProposalRetention.Decided("e%03d".format(it), "eva", now - it) }
        val toms = listOf(ProposalRetention.Decided("t1", "tom", now - 5 * DAY_MS))
        val expired = ProposalRetention.expired(evas + toms, now)
        assertEquals(listOf("e051", "e052", "e053"), expired, "záplava od evy nevytlačí tomovu odpověď")
        // Čas z budoucnosti nedrží návrh navždy.
        val future = ProposalRetention.Decided("f", "ann", now + 365 * DAY_MS)
        assertEquals(emptyList(), ProposalRetention.expired(listOf(future), now))
        assertEquals(listOf("f"), ProposalRetention.expired(listOf(future), now + 366 * DAY_MS + ProposalRetention.KEEP_DECIDED_MS))
    }

    /**
     * Vyřízený návrh se po čase maže, takže ho vlastník podle ID už nepozná. Stará zpráva s návrhem, kterou někdo
     * doručí znovu po době, po kterou si příjem pamatuje doručené zprávy, proto nesmí projít jako nový návrh.
     */
    @Test
    fun `old proposal delivered again after it was forgotten is not taken as a new one`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        val sent = 10 * DAY_MS
        val old = ChangeProposal("c1", "p1", 1, "eva", listOf(PlanOp.Add(unit("x"))), sent)
        assertIs<SubmitResult.Pending>(service.submit(old, sent + 1))
        service.decide("c1", false, sent + 2, "josef")
        // Dokud vlastník návrh drží, je opakované doručení jen opakování, ať je jakkoli staré.
        val later = sent + PlanService.MAX_PROPOSAL_AGE_MS + DAY_MS
        assertEquals(PlanRejection.ALREADY_DECIDED, assertIs<SubmitResult.Rejected>(service.submit(old, later)).why)
        assertEquals(listOf("c1"), service.upkeep("p1", "josef", later).deleted)

        assertEquals(PlanRejection.BAD_TIME, assertIs<SubmitResult.Rejected>(service.submit(old, later)).why)
        assertNull(st.proposal("c1"), "zamítnutý návrh se znovu neobjeví ke schválení")
        assertEquals(emptyList(), st.proposals("p1"))
    }

    @Test
    fun `proposal is taken until the age limit and a small clock difference between phones does not matter`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        val now = 400 * DAY_MS
        fun sentAt(id: String, createdAtMs: Long) = service.submit(ChangeProposal(id, "p1", 1, "eva", listOf(PlanOp.Add(unit("x$id"))), createdAtMs), now)

        assertIs<SubmitResult.Pending>(sentAt("late", now - PlanService.MAX_PROPOSAL_AGE_MS))
        assertEquals(PlanRejection.BAD_TIME, assertIs<SubmitResult.Rejected>(sentAt("tooLate", now - PlanService.MAX_PROPOSAL_AGE_MS - 1)).why)
        assertIs<SubmitResult.Pending>(sentAt("ahead", now + PlanService.MAX_PROPOSAL_AHEAD_MS))
        // Čas daleko v budoucnosti by návrh držel přijatelný libovolně dlouho.
        assertEquals(PlanRejection.BAD_TIME, assertIs<SubmitResult.Rejected>(sentAt("future", now + PlanService.MAX_PROPOSAL_AHEAD_MS + 1)).why)
        // Vlastníka se limit netýká: jeho úprava se jako návrh neukládá a znovu doručit nejde.
        assertIs<SubmitResult.Accepted>(service.submit(ChangeProposal("own", "p1", 1, "josef", listOf(PlanOp.Add(unit("o"))), 0), now))
    }

    @Test
    fun `decided proposal without a known time is kept for the whole retention from now on`() {
        val st = InMemoryPlanStore(head)
        st.saveProposal(proposal("legacy", "eva", 1, PlanOp.Add(unit("x"))), ProposalStatus.ACCEPTED)
        val service = PlanService(st)
        val now = 500 * DAY_MS
        assertEquals(emptyList(), service.upkeep("p1", "josef", now).deleted)
        assertEquals(listOf("legacy"), service.upkeep("p1", "josef", now + ProposalRetention.KEEP_DECIDED_MS).deleted)
    }
}

/** Vlastník ověřuje vše, co mu spolupracovník pošle: limity a tvar platí u příjemce, ne jen u odesílatele. */
class PlanProposalValidationTest {
    private val head = PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a"), unit("b")))

    private fun owner(st: InMemoryPlanStore, self: String = "josef") =
        Receiver(self, Objects(setOf("eva", "tom")), PlanSyncHandlers(PlanService(st)).handlers(), AckSink { _, _ -> })

    private fun send(rx: Receiver, p: ChangeProposal, objectId: String = p.id, to: String = "josef", at: Long = 5): Outcome = rx.receive(
        p.authorId,
        Wire.encode(
            MessageBuilder(p.authorId).build(to, Kinds.PLAN_PROPOSAL, PlanPublication.PROPOSAL_OBJECT, objectId, 1, Wire.json.encodeToString(ChangeProposal.serializer(), p), at),
        ),
        at,
    )

    private fun refused(o: Outcome) = assertIs<Outcome.Rejected>(o).reason

    @Test
    fun `workout with a day that is not an ISO date is refused`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.EDIT)
        val rx = owner(st)
        for ((i, date) in listOf("zítra", "2026-13-01", "2026-11-2", "+12026-11-02", "2026-11-02T10:00", "").withIndex()) {
            assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(rx, proposal("d$i", "eva", 1, PlanOp.Add(unit("x$i", date))))), "den „$date“")
        }
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(rx, proposal("m1", "eva", 1, PlanOp.Replace(unit("a", "někdy"))))))
        assertEquals(1L, st.head("p1")!!.revision)
        assertIs<Outcome.Applied>(send(rx, proposal("ok", "eva", 1, PlanOp.Add(unit("x", "2026-11-30")))))
    }

    @Test
    fun `unit id that could not be a key and an overlong note are refused`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val rx = owner(st)
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(rx, proposal("i1", "eva", 1, PlanOp.Add(unit("x".repeat(200)))))))
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(rx, proposal("i2", "eva", 1, PlanOp.Add(unit("out:x"))))))
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(rx, proposal("i3", "eva", 1, PlanOp.Remove("")))))
        val long = proposal("n1", "eva", 1, PlanOp.Remove("a"), note = "x".repeat(PlanService.MAX_NOTE_LENGTH + 1))
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(rx, long)))
        assertIs<Outcome.Applied>(send(rx, proposal("n2", "eva", 1, PlanOp.Remove("a"), note = "x".repeat(PlanService.MAX_NOTE_LENGTH))))
        assertEquals(listOf("n2"), st.proposals("p1").map { it.first.id })
    }

    @Test
    fun `proposal must travel under its own id and only the plan owner takes it`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(owner(st), proposal("c1", "eva", 1, PlanOp.Remove("a")), objectId = "c2")))
        // Telefon, který plán jen drží (obnovený ze zálohy jiné identity), ho zvenčí měnit nenechá.
        val keeper = owner(st, self = "josef-new")
        assertEquals(RejectReason.INVALID_PAYLOAD, refused(send(keeper, proposal("c3", "eva", 1, PlanOp.Remove("a")), to = "josef-new")))
        assertTrue(st.proposals("p1").isEmpty())
    }

    @Test
    fun `collaborator cannot put another identity or another workout id into the plan`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.EDIT)
        val service = PlanService(st)
        val forged = ScheduledWorkout("x", easy.copy(id = "someone-elses-id", ownerId = "mallory"), "victim", "2026-11-20")
        assertIs<SubmitResult.Accepted>(service.submit(proposal("c1", "eva", 1, PlanOp.Add(forged)), 5))
        val added = st.head("p1")!!.workouts.single { it.id == "x" }
        assertEquals("josef", added.athleteId)
        assertEquals("josef", added.workout.ownerId)
        assertEquals("x", added.workout.id)

        val moved = ScheduledWorkout("a", easy.copy(id = "other", ownerId = "mallory", name = "Jiný"), "victim", "2026-11-21")
        assertIs<SubmitResult.Accepted>(service.submit(proposal("c2", "eva", 2, PlanOp.Replace(moved)), 6))
        val replaced = st.head("p1")!!.workouts.single { it.id == "a" }
        assertEquals(unit("a").copy(date = "2026-11-21", workout = unit("a").workout.copy(name = "Jiný")), replaced)
        // Vlastník si do svého plánu smí uložit, co chce (např. trénink pro svěřence).
        val own = ScheduledWorkout("o", easy.copy(id = "tpl", ownerId = "josef"), "svěřenec", "2026-11-22")
        assertIs<SubmitResult.Accepted>(service.submit(proposal("o1", "josef", 3, PlanOp.Add(own)), 7))
        assertEquals(own, st.head("p1")!!.workouts.single { it.id == "o" })
    }

    @Test
    fun `collaborator cannot grow the plan without limit`() {
        val full = head.copy(workouts = (0 until PlanService.MAX_WORKOUTS_FROM_OTHERS).map { unit("u$it") })
        val st = InMemoryPlanStore(full)
        st.grant("p1", "eva", PlanRight.EDIT)
        st.grant("p1", "tom", PlanRight.PROPOSE)
        val service = PlanService(st)
        assertEquals(PlanRejection.PLAN_FULL, assertIs<SubmitResult.Rejected>(service.submit(proposal("c1", "eva", 1, PlanOp.Add(unit("x"))), 5)).why)
        assertEquals(PlanRejection.PLAN_FULL, assertIs<SubmitResult.Rejected>(service.submit(proposal("c2", "tom", 1, PlanOp.Add(unit("y"))), 5)).why)
        // Výměna jednoho za jiný plán nezvětší a projde; vlastníka limit neomezuje.
        assertIs<SubmitResult.Accepted>(service.submit(proposal("c3", "eva", 1, PlanOp.Remove("u0"), PlanOp.Add(unit("x"))), 6))
        assertIs<SubmitResult.Accepted>(service.submit(proposal("o1", "josef", 2, PlanOp.Add(unit("z"))), 7))
        assertEquals(PlanService.MAX_WORKOUTS_FROM_OTHERS + 1, st.head("p1")!!.workouts.size)
    }

    @Test
    fun `proposal that can never be applied is refused at once or closed by the owner's attempt`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.PROPOSE)
        val service = PlanService(st)
        // Z aktuální verze: nesmysl se pozná hned a neuloží se.
        assertEquals(PlanRejection.NOT_APPLICABLE, assertIs<SubmitResult.Rejected>(service.submit(proposal("c1", "eva", 1, PlanOp.Remove("nope")), 5)).why)
        assertNull(st.proposal("c1"))
        // Ze starší verze se uloží; když ho vlastník zkusí přijmout a použít nejde, zamítne se a nezůstane viset.
        assertIs<SubmitResult.Accepted>(service.submit(proposal("o1", "josef", 1, PlanOp.Add(unit("c"))), 6))
        assertIs<SubmitResult.Pending>(service.submit(proposal("c2", "eva", 1, PlanOp.Remove("nope")), 7))
        assertEquals(PlanRejection.NOT_APPLICABLE, assertIs<SubmitResult.Rejected>(service.decide("c2", true, 8, "josef")).why)
        assertEquals(ProposalStatus.REJECTED, st.proposal("c2")!!.second)
        assertEquals(mapOf("c2" to PlanRejection.NOT_APPLICABLE), st.rejections("p1"))
    }
}

/** Co si spolupracovník od vlastníka uloží a co vlastník o ostatních prozradí. */
class PlanReplicaTrustTest {
    private val head = PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a")))

    @Test
    fun `plan copy does not tell viewers which collaborator made the last change`() {
        val st = InMemoryPlanStore(head)
        st.grant("p1", "eva", PlanRight.EDIT)
        assertIs<SubmitResult.Accepted>(PlanService(st).submit(proposal("c1", "eva", 1, PlanOp.Add(unit("b"))), 5))
        val stored = st.head("p1")!!
        assertEquals("eva", stored.authorId)
        assertEquals("c1", stored.proposalId)

        val payload = PlanWire.replicaPayload(stored, PlanRight.VIEW)
        val seen = assertNotNull(PlanWire.decodeReplica(payload)).revision
        assertEquals("josef", seen.authorId)
        assertNull(seen.proposalId)
        assertTrue("eva" !in payload && "c1" !in payload, "v kopii pro diváky není identita spolupracovníka ani jeho návrh")
        assertEquals(stored.workouts, seen.workouts)
    }

    @Test
    fun `decision for a proposal we did not send is acknowledged but not kept`() {
        val objects = Objects(setOf("josef", "mallory"))
        val sent = setOf("josef" to "mine")
        val handlers = PlanSyncHandlers(PlanService(InMemoryPlanStore(head))) { owner, id -> (owner to id) in sent }
        val rx = Receiver("eva", objects, handlers.handlers(), AckSink { _, _ -> })
        fun decision(from: String, id: String, version: Long) = rx.receive(
            from,
            Wire.encode(
                MessageBuilder(from).build(
                    "eva", Kinds.PLAN_DECISION, PlanPublication.DECISION_OBJECT, id, version,
                    Wire.json.encodeToString(ProposalDecision.serializer(), ProposalDecision(id, "p1", ProposalStatus.REJECTED)), version,
                ),
            ),
            version,
        )
        // Potvrzeno (žádné „zastaralé“, které by vlastníka nutilo posílat znovu), ale nic se neuložilo.
        repeat(3) { assertIs<Outcome.Applied>(decision("mallory", "flood$it", 1)) }
        assertIs<Outcome.Applied>(decision("mallory", "mine", 1))
        assertTrue(objects.objs.isEmpty())
        assertIs<Outcome.Applied>(decision("josef", "mine", 1))
        assertEquals(setOf(Triple("josef", "decision", "mine")), objects.objs.keys)
    }

    @Test
    fun `one contact cannot store an unlimited number of plans with us`() {
        val objects = Objects(setOf("josef"))
        val rx = Receiver("eva", objects, PlanSyncHandlers(PlanService(InMemoryPlanStore(head))).handlers(), AckSink { _, _ -> })
        fun copy(planId: String, version: Long) = rx.receive(
            "josef",
            Wire.encode(
                MessageBuilder("josef").build(
                    "eva", Kinds.PLAN_REVISION, PlanPublication.PLAN_OBJECT, planId, version,
                    PlanWire.replicaPayload(head.copy(planId = planId), PlanRight.VIEW), version,
                ),
            ),
            version,
        )
        repeat(PlanSyncHandlers.MAX_PLANS_PER_OWNER) { assertIs<Outcome.Applied>(copy("plan$it", 1)) }
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(copy("one-too-many", 1)).reason)
        // Nová verze plánu, který už držíme, projde dál.
        assertIs<Outcome.Applied>(copy("plan0", 2))
        assertEquals(PlanSyncHandlers.MAX_PLANS_PER_OWNER, objects.objs.size)
    }
}
