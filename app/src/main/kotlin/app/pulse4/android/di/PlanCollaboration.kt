package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ProposalRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.PlanRight
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.EnqueueResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.OutgoingProposals
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanPublication
import app.pulse4.training.PlanRevision
import app.pulse4.training.PlanService
import app.pulse4.training.PlanWire
import app.pulse4.training.ProposalDecision
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.SubmitResult
import java.util.UUID
import kotlinx.serialization.Serializable

/**
 * Vlastní návrh odeslaný do plánu jiného člověka. Drží ho tabulka `proposal` pod ID [PlanCollaboration.rowId] se
 * stavem [PlanCollaboration.OUTGOING]; návrhy cizích lidí do vlastního plánu mají ID bez dvojtečky, takže se nepletou.
 */
@Serializable
data class OutgoingProposal(
    /** Vlastník plánu, kterému návrh odešel. */
    val ownerId: String,
    val proposal: ChangeProposal,
    /** Zpráva s návrhem ve frontě. */
    val eventId: String,
    /** Poslední zjištěný stav zprávy; položka fronty se po čase maže, stav doručení se tím neztratí. */
    val delivery: String? = null,
    val deliveryError: String? = null,
)

/** Kopie plánu, který s námi sdílí někdo jiný. */
data class SharedPlan(val ownerId: String, val replica: PlanWire.Replica) {
    val plan: PlanRevision get() = replica.revision
    val right: PlanRight? get() = replica.right
}

/** Vlastní návrh s aktuálním stavem pro obrazovku. */
data class OutgoingView(val proposal: OutgoingProposal, val decision: ProposalDecision?, val status: OutgoingStatus)

/**
 * Spolupráce na plánech ostatních (H2-04): kopie plánů, které s námi sdílejí, vlastní návrhy změn a jejich stav,
 * a kopírování tréninků do vlastního plánu. Návrh je jedna zpráva `plan.proposal` vlastníkovi; jeho odpověď
 * (`plan.decision`) i nová verze plánu (`plan.revision`) přijdou zpět jako objekty od vlastníka.
 */
class PlanCollaboration internal constructor(
    private val db: AppDatabase,
    private val outbox: OutboxManager,
    private val selfIdProvider: () -> String,
    /** Něco se zařadilo do fronty: naplánovat odeslání. */
    private val onQueued: () -> Unit = {},
) {
    private val json = Wire.json

    /** Plány, které s námi sdílejí ostatní (jen čitelné kopie od jejich vlastníků). */
    fun sharedPlans(): List<SharedPlan> = sharedPlansOf(db.inbox().objectsNow(PlanPublication.PLAN_OBJECT))

    /**
     * Pošle vlastníkovi plánu návrh změn [ops] vůči verzi, kterou vidíme. Selže, když nám vlastník navrhovat
     * nedovolil, návrh je prázdný nebo je fronta plná.
     */
    fun propose(plan: SharedPlan, ops: List<PlanOp>, note: String?, nowMs: Long): Result<ChangeProposal> {
        val self = selfIdProvider()
        val p = ChangeProposal(
            id = UUID.randomUUID().toString(), planId = plan.plan.planId, baseRevision = plan.plan.revision, authorId = self,
            ops = ops, createdAtMs = nowMs, note = note?.trim()?.take(MAX_NOTE_LENGTH)?.takeIf { it.isNotEmpty() },
        )
        val problem = if (plan.right != PlanRight.PROPOSE && plan.right != PlanRight.EDIT) {
            "Vlastník plánu vám návrhy nepovolil."
        } else {
            PlanService.invalidReason(p)
        }
        if (problem != null) return Result.failure(IllegalStateException(problem))
        val msg = MessageBuilder(self).build(
            plan.ownerId, Kinds.PLAN_PROPOSAL, PlanPublication.PROPOSAL_OBJECT, p.id, 1, json.encodeToString(ChangeProposal.serializer(), p), nowMs,
        )
        val e = msg.envelope
        val item = OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs)
        val result = db.runInTransaction<EnqueueResult> {
            outbox.enqueue(item).also {
                if (it is EnqueueResult.Queued) db.plans().putProposal(row(OutgoingProposal(plan.ownerId, p, e.eventId)))
            }
        }
        return if (result is EnqueueResult.Queued) {
            onQueued()
            Result.success(p)
        } else {
            Result.failure(IllegalStateException("Fronta odchozích zpráv je plná."))
        }
    }

    /**
     * Vlastní návrhy s aktuálním stavem, nejnovější první. Konečný stav zprávy ve frontě se u návrhu zapamatuje, aby
     * přežil úklid fronty.
     */
    fun outgoing(): List<OutgoingView> = db.plans().outgoingProposalsNow().mapNotNull(::decodeOutgoing).map { out ->
        val queued = db.outbox().find(out.eventId)
        val remembered = if (queued != null && (queued.state != out.delivery || queued.lastError != out.deliveryError)) {
            out.copy(delivery = queued.state, deliveryError = queued.lastError).also { db.plans().putProposal(row(it)) }
        } else {
            out
        }
        val decision = db.inbox().received(out.ownerId, PlanPublication.DECISION_OBJECT, out.proposal.id)?.let {
            runCatchingCancellable { json.decodeFromString(ProposalDecision.serializer(), it.payload) }.getOrNull()
        }
        val delivery = remembered.delivery?.let { s -> DeliveryState.entries.firstOrNull { it.name == s } }
        OutgoingView(remembered, decision, OutgoingProposals.status(decision, delivery, remembered.deliveryError))
    }.sortedByDescending { it.proposal.proposal.createdAtMs }

    /** Vyřízený návrh zmizí ze seznamu. */
    fun dismiss(proposalId: String) {
        db.plans().deleteProposal(rowId(proposalId))
    }

    /**
     * Zkopíruje trénink z cizího plánu do vlastního plánu [ownPlanId] na den [date] (vlastník to dovolil právem
     * „kopírovat“ a vyšším). Kopie je samostatná jednotka vlastního plánu; s originálem už nesouvisí.
     */
    fun copyToOwnPlan(plan: SharedPlan, workout: ScheduledWorkout, ownPlanId: String, date: String, planService: PlanService, nowMs: Long): SubmitResult {
        if (plan.right == null || plan.right == PlanRight.VIEW) return SubmitResult.Rejected("Vlastník plánu kopírování nepovolil")
        val self = selfIdProvider()
        val id = UUID.randomUUID().toString()
        val copy = ScheduledWorkout(id, workout.workout.copy(id = id, ownerId = self), self, date)
        return OwnPlanEditor.edit(db, planService, ownPlanId, self, listOf(PlanOp.Add(copy)), nowMs)
    }

    companion object {
        /** Stav řádku tabulky `proposal` pro vlastní odeslaný návrh. */
        const val OUTGOING = "OUTGOING"
        private const val ID_PREFIX = "out:"
        const val MAX_NOTE_LENGTH = 500

        fun rowId(proposalId: String): String = ID_PREFIX + proposalId

        private fun row(out: OutgoingProposal) =
            ProposalRow(rowId(out.proposal.id), out.proposal.planId, OUTGOING, Wire.json.encodeToString(OutgoingProposal.serializer(), out))

        private fun decodeOutgoing(row: ProposalRow): OutgoingProposal? =
            runCatchingCancellable { Wire.json.decodeFromString(OutgoingProposal.serializer(), row.json) }.getOrNull()

        /** Čitelné kopie plánů od jejich vlastníků, seřazené podle vlastníka a plánu. */
        fun sharedPlansOf(rows: List<ReceivedRow>): List<SharedPlan> = rows.asSequence()
            .filter { it.objectType == PlanPublication.PLAN_OBJECT }
            .mapNotNull { row -> PlanWire.decodeReplica(row.payload)?.takeIf { it.revision.ownerId == row.author }?.let { SharedPlan(row.author, it) } }
            .sortedWith(compareBy({ it.ownerId }, { it.plan.planId }))
            .toList()
    }
}

/**
 * Úpravy vlastního plánu (H2-04): přidání, přesun a smazání tréninku. Čtení hlavy plánu a zápis nové revize
 * proběhnou v jedné transakci, takže se úprava nemůže srazit s návrhem, který právě přišel.
 */
internal object OwnPlanEditor {
    fun edit(db: AppDatabase, planService: PlanService, planId: String, self: String, ops: List<PlanOp>, nowMs: Long): SubmitResult =
        db.runInTransaction<SubmitResult> {
            val store = RoomPlanStore(db)
            if (store.head(planId) == null) store.saveRevision(PlanRevision(planId, self, 1, null, self, nowMs, emptyList()))
            val head = requireNotNull(store.head(planId))
            planService.submit(ChangeProposal(UUID.randomUUID().toString(), planId, head.revision, self, ops, nowMs), nowMs)
        }

    /** Rozhodnutí vlastníka o návrhu, ve stejné transakci jako čtení a zápis plánu. */
    fun decide(db: AppDatabase, planService: PlanService, proposalId: String, accept: Boolean, self: String, nowMs: Long): SubmitResult =
        db.runInTransaction<SubmitResult> { planService.decide(proposalId, accept, nowMs, self) }
}
