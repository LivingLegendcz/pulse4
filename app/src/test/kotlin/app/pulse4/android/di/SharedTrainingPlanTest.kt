package app.pulse4.android.di

import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.domain.Sport
import app.pulse4.sharing.PlanRight
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import app.pulse4.training.DurationSpec
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanService
import app.pulse4.training.PlanSyncHandlers
import app.pulse4.training.ProposalStatus
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.StepType
import app.pulse4.training.SubmitResult
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Telefon z [SharePhones] doplněný o příjem zpráv plánů a o spolupráci na plánech (zapojení jako v aplikaci). */
internal class PlanPhone(val phone: SharePhone) {
    val self: String get() = phone.self
    val service = PlanService(RoomPlanStore(phone.db) { phone.share.effectiveGrants() })
    val receiver = Receiver(
        selfId = phone.self,
        store = RoomReceiverStore(phone.db),
        handlers = BuiltInHandlers.all().withProjectionSnapshotRequests(phone.share) +
            PlanSyncHandlers(service) { owner, proposalId -> PlanCollaboration.awaitsDecision(phone.db, owner, proposalId) }.handlers(),
        ackSink = AckSink { from, ack -> phone.outbox.onAck(from, ack) },
    )
    val collaboration = PlanCollaboration(phone.db, phone.outbox, { phone.self })
    val sharing = PlanSharing(phone.share, { phone.self })

    fun edit(planId: String, nowMs: Long, vararg ops: PlanOp): SubmitResult =
        OwnPlanEditor.edit(phone.db, service, planId, self, ops.toList(), nowMs).also { phone.share.flushPlanNotifications(nowMs) }

    fun decide(proposalId: String, accept: Boolean, nowMs: Long): SubmitResult =
        OwnPlanEditor.decide(phone.db, service, proposalId, accept, self, nowMs).also { phone.share.flushPlanNotifications(nowMs) }

    fun plan(owner: String) = collaboration.sharedPlans().single { it.ownerId == owner }
}

/** Doručí vše splatné z [from] do [to] a potvrzení zpět, oběma směry přes skutečný příjem. */
internal fun deliver(from: PlanPhone, to: PlanPhone, nowMs: Long): List<Outcome> {
    val outcomes = mutableListOf<Outcome>()
    for (item in from.phone.outbox.due(nowMs, recipient = to.self)) {
        from.phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, nowMs)
        val outcome = to.receiver.receive(from.self, item.wire, nowMs)
        outcomes += outcome
        outcome.ack?.let { from.receiver.receive(to.self, Wire.encode(it), nowMs) }
    }
    return outcomes
}

private val tempo = Workout("t", "Tempo", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(1200))), "josef")

/** Trénink plánu vlastníka „josef“. */
internal fun unit(id: String, date: String) = ScheduledWorkout(id, tempo.copy(id = id), "josef", date)

/**
 * Společné tréninkové plány mezi dvěma a více telefony (A-02, H2-04): kopie plánu u diváků, návrhy spolupracovníků,
 * odpovědi vlastníka, odvolání práva a obnova po ztrátě kopie. Každý telefon má vlastní databázi a zprávy mezi nimi
 * jdou skutečnou frontou a skutečným příjmem.
 */
class SharedTrainingPlanTest {
    private val now = System.currentTimeMillis()
    private val today = LocalDate.now()
    private val plan = "plan-josef"

    @Test
    fun `shared plan reaches the viewer, follows the owner's edits and is not sent again`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))))
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.VIEW, today, now).getOrThrow()
        assertTrue(deliver(josef, eva, now).all { it is Outcome.Applied })
        val copy = eva.plan("josef")
        assertEquals(PlanRight.VIEW, copy.right)
        assertEquals(listOf("a"), copy.plan.workouts.map { it.id })

        assertEquals(0, josef.phone.share.planAndEnqueue(now + 1), "potvrzená kopie se znovu neposílá")
        assertEquals(0, josef.phone.share.flushPlanNotifications(now + 1))

        assertIs<SubmitResult.Accepted>(josef.edit(plan, now + 2, PlanOp.Replace(unit("a", "2026-12-22"))))
        deliver(josef, eva, now + 2)
        assertEquals("2026-12-22", eva.plan("josef").plan.workouts.single().date)
        assertIs<SubmitResult.Accepted>(josef.edit(plan, now + 3, PlanOp.Remove("a")))
        deliver(josef, eva, now + 3)
        assertEquals(emptyList(), eva.plan("josef").plan.workouts, "smazaný trénink zmizí i z kopie")
    }

    @Test
    fun `collaborator's proposal is answered and the accepted change reaches every viewer`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva", "tom"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        val tom = PlanPhone(phones.phone("tom", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.PROPOSE, today, now).getOrThrow()
        josef.sharing.shareWith(plan, setOf("tom"), PlanRight.VIEW, today, now).getOrThrow()
        deliver(josef, eva, now)
        deliver(josef, tom, now)

        val proposal = eva.collaboration.propose(
            eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-21"))), "Nemůžu v sobotu", now + 1,
        ).getOrThrow()
        assertEquals(OutgoingStatus.SENDING, eva.collaboration.outgoing().single().status)
        assertTrue(deliver(eva, josef, now + 1).single() is Outcome.Applied)
        assertEquals(OutgoingStatus.DELIVERED, eva.collaboration.outgoing().single().status)
        assertEquals(ProposalStatus.PENDING, RoomPlanStore(josef.phone.db).proposal(proposal.id)?.second)

        josef.phone.share.flushPlanNotifications(now + 2)
        deliver(josef, eva, now + 2)
        assertEquals(OutgoingStatus.PENDING, eva.collaboration.outgoing().single().status, "autor vidí, že návrh čeká")

        assertIs<SubmitResult.Accepted>(josef.decide(proposal.id, accept = true, nowMs = now + 3))
        deliver(josef, eva, now + 3)
        deliver(josef, tom, now + 3)
        val answered = eva.collaboration.outgoing().single()
        assertEquals(OutgoingStatus.ACCEPTED, answered.status)
        assertEquals(eva.plan("josef").plan.revision, assertNotNull(answered.decision).newRevision)
        assertEquals("2026-12-21", eva.plan("josef").plan.workouts.single().date)
        assertEquals("2026-12-21", tom.plan("josef").plan.workouts.single().date, "přijatá změna dorazí i ostatním divákům")
        assertEquals(0, josef.phone.share.planAndEnqueue(now + 4))
    }

    @Test
    fun `proposal received before the process died is still answered after restart`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.PROPOSE, today, now).getOrThrow()
        deliver(josef, eva, now)
        eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)

        // Aplikace vlastníka skončí hned po příjmu; po startu nic z paměti nezbylo.
        val restarted = PlanPhone(phones.restarted(josef.phone))
        assertEquals(1, restarted.phone.share.planAndEnqueue(now + 2))
        deliver(restarted, eva, now + 2)
        assertEquals(OutgoingStatus.PENDING, eva.collaboration.outgoing().single().status)
    }

    @Test
    fun `stopping the share removes the viewer's copy and nothing is sent afterwards`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        val grant = josef.sharing.shareWith(plan, setOf("eva"), PlanRight.COPY, today, now).getOrThrow()
        deliver(josef, eva, now)
        assertEquals(1, eva.collaboration.sharedPlans().size)

        josef.sharing.stop(grant.id, now + 1)
        val removal = josef.phone.openTo("eva").single()
        assertEquals(Kinds.PROJECTION_REMOVE, removal.kind)
        assertEquals("plan", removal.objectType)
        deliver(josef, eva, now + 1)
        assertEquals(emptyList(), eva.collaboration.sharedPlans())
        assertEquals(0, josef.phone.share.planAndEnqueue(now + 2))
        josef.edit(plan, now + 3, PlanOp.Add(unit("b", "2026-12-23")))
        assertEquals(emptyList(), josef.phone.openTo("eva"), "po zastavení sdílení nic dalšího neodchází")
    }

    @Test
    fun `changing the right reaches the viewer and a lower right is applied at once`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        val grant = josef.sharing.shareWith(plan, setOf("eva"), PlanRight.EDIT, today, now).getOrThrow()
        deliver(josef, eva, now)
        assertEquals(PlanRight.EDIT, eva.plan("josef").right)
        josef.sharing.changeRight(grant.id, plan, PlanRight.VIEW, now + 1).getOrThrow()
        deliver(josef, eva, now + 1)
        assertEquals(PlanRight.VIEW, eva.plan("josef").right)
        assertTrue(eva.collaboration.propose(eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 2).isFailure)
    }

    @Test
    fun `edit right applies a change at once and a second change from the old version is a visible conflict`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.EDIT, today, now).getOrThrow()
        deliver(josef, eva, now)
        val seen = eva.plan("josef")
        val first = eva.collaboration.propose(seen, listOf(PlanOp.Replace(unit("a", "2026-12-21"))), null, now + 1).getOrThrow()
        val second = eva.collaboration.propose(seen, listOf(PlanOp.Replace(unit("a", "2026-12-24"))), null, now + 1).getOrThrow()
        deliver(eva, josef, now + 1)
        josef.phone.share.flushPlanNotifications(now + 2)
        deliver(josef, eva, now + 2)
        val byId = eva.collaboration.outgoing().associateBy { it.proposal.proposal.id }
        assertEquals(OutgoingStatus.ACCEPTED, byId.getValue(first.id).status)
        assertEquals(OutgoingStatus.CONFLICT, byId.getValue(second.id).status)
        assertEquals(setOf("a"), assertNotNull(byId.getValue(second.id).decision?.diff).overlap)
        assertEquals("2026-12-21", eva.plan("josef").plan.workouts.single().date, "nic se tiše nepřepsalo")
    }

    @Test
    fun `viewer who lost the copy gets it again after asking for a snapshot`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.VIEW, today, now).getOrThrow()
        deliver(josef, eva, now)
        eva.phone.db.inbox().removeAllFrom("josef")
        assertEquals(emptyList(), eva.collaboration.sharedPlans())

        josef.phone.share.onProjectionSnapshotRequest("eva", now + 1)
        assertEquals(1, josef.phone.share.planAndEnqueue(now + 1))
        deliver(josef, eva, now + 1)
        assertEquals(listOf("a"), eva.plan("josef").plan.workouts.map { it.id })
    }

    @Test
    fun `copying a workout from a shared plan adds it to the own plan`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.COPY, today, now).getOrThrow()
        deliver(josef, eva, now)
        val shared = eva.plan("josef")
        val copied = eva.collaboration.copyToOwnPlan(shared, shared.plan.workouts.single(), "plan-eva", "2026-12-27", eva.service, now + 1)
        val own = assertIs<SubmitResult.Accepted>(copied).revision
        assertEquals("eva", own.ownerId)
        assertEquals("2026-12-27", own.workouts.single().date)
        assertEquals("eva", own.workouts.single().workout.ownerId)
        assertTrue(eva.phone.openTo("josef").none { it.kind == Kinds.PLAN_PROPOSAL }, "kopie do vlastního plánu nic neposílá")
    }
}
