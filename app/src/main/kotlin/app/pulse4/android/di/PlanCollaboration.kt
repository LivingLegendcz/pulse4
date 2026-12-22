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
import app.pulse4.training.PlanRejection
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
    /**
     * Tréninky, kterých se návrh týká, tak jak je plán měl při odeslání. Seznam vlastních návrhů podle nich popisuje,
     * co se navrhlo, i poté, co vlastník návrh přijal a plán už vypadá jinak. Starší záznam pole nemá.
     */
    val before: List<ScheduledWorkout> = emptyList(),
    /**
     * Kdy jsme u návrhu poprvé viděli konečný stav (přijato, zamítnuto, nedoručeno). Od té doby běží doba, po které
     * se vyřízený návrh ze seznamu sám uklidí ([OutgoingProposals.expired]); `null`, dokud návrh vyřízený není.
     */
    val closedAtMs: Long? = null,
)

/** Proč akce spolupráce na plánu neproběhla. Větu pro uživatele z toho skládá obrazovka v jeho jazyce. */
sealed interface PlanProblem {
    /** Pravidla plánu změnu nepřipustila. */
    data class Refused(val why: PlanRejection) : PlanProblem

    /** Vlastník plánu nám návrhy nepovolil. */
    data object ProposalsNotAllowed : PlanProblem

    /** Vlastník plánu nám kopírování nepovolil. */
    data object CopyNotAllowed : PlanProblem
    data object QueueFull : PlanProblem
    data object NoRecipient : PlanProblem
    data object EmptyCircle : PlanProblem
    data object ShareNotFound : PlanProblem
    data object OwnPlanMissing : PlanProblem
}

/** Neúspěch akce spolupráce na plánu s důvodem jako kódem ([PlanProblem]); text zprávy je jen pro logy. */
class PlanActionException(val problem: PlanProblem) : IllegalStateException(problem.toString())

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
            PlanProblem.ProposalsNotAllowed
        } else {
            PlanService.invalidReason(p)?.let(PlanProblem::Refused)
        }
        if (problem != null) return Result.failure(PlanActionException(problem))
        val msg = MessageBuilder(self).build(
            plan.ownerId, Kinds.PLAN_PROPOSAL, PlanPublication.PROPOSAL_OBJECT, p.id, 1, json.encodeToString(ChangeProposal.serializer(), p), nowMs,
        )
        val e = msg.envelope
        val item = OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs)
        val targets = ops.mapTo(HashSet()) { it.targetId }
        val out = OutgoingProposal(plan.ownerId, p, e.eventId, before = plan.plan.workouts.filter { it.id in targets })
        val result = db.runInTransaction<EnqueueResult> {
            outbox.enqueue(item).also { if (it is EnqueueResult.Queued) db.plans().putProposal(row(out)) }
        }
        return if (result is EnqueueResult.Queued) {
            onQueued()
            Result.success(p)
        } else {
            Result.failure(PlanActionException(PlanProblem.QueueFull))
        }
    }

    /**
     * Vlastní návrhy s aktuálním stavem, nejnovější první. Konečný stav zprávy ve frontě se u návrhu zapamatuje, aby
     * přežil úklid fronty, a s ním i čas, kdy jsme návrh poprvé viděli vyřízený. Návrhy, kterým uplynula doba
     * uchování ([OutgoingProposals.expired]), se při tom uklidí i s odpovědí vlastníka: seznam jinak jen roste
     * (každá úprava cizího plánu je jeden návrh) a skrýt šel jen ručně po jednom.
     */
    fun outgoing(nowMs: Long = System.currentTimeMillis()): List<OutgoingView> {
        val (gone, kept) = db.plans().outgoingProposalsNow().mapNotNull(::decodeOutgoing).map { view(it, nowMs) }.partition { v ->
            OutgoingProposals.expired(v.status, v.proposal.proposal.createdAtMs, v.proposal.closedAtMs, nowMs)
        }
        gone.forEach { dismiss(it.proposal.proposal.id) }
        return kept.sortedByDescending { it.proposal.proposal.createdAtMs }
    }

    private fun view(out: OutgoingProposal, nowMs: Long): OutgoingView {
        val queued = db.outbox().find(out.eventId)
        val seen = if (queued != null) out.copy(delivery = queued.state, deliveryError = queued.lastError) else out
        val decision = db.inbox().received(out.ownerId, PlanPublication.DECISION_OBJECT, out.proposal.id)?.let {
            runCatchingCancellable { json.decodeFromString(ProposalDecision.serializer(), it.payload) }.getOrNull()
        }
        val delivery = seen.delivery?.let { s -> DeliveryState.entries.firstOrNull { it.name == s } }
        val status = OutgoingProposals.status(decision, delivery, seen.deliveryError)
        // Zpráva, kterou uživatel poslal znovu, už vyřízená není: doba uchování poběží až od nového konečného stavu.
        val remembered = seen.copy(closedAtMs = if (status.finished) seen.closedAtMs ?: nowMs else null)
        // Jen úprava existujícího řádku: návrh, který uživatel mezitím skryl, se tím nevrátí.
        if (remembered != out) db.plans().updateOutgoing(rowId(out.proposal.id), encode(remembered))
        return OutgoingView(remembered, decision, status)
    }

    /**
     * Návrh zmizí ze seznamu i s odpovědí vlastníka, kterou jsme k němu dostali. Další odpověď na skrytý návrh se už
     * neuloží ([awaitsDecision]).
     */
    fun dismiss(proposalId: String) {
        db.runInTransaction {
            val owner = db.plans().proposal(rowId(proposalId))?.let(::decodeOutgoing)?.ownerId
            db.plans().deleteProposal(rowId(proposalId))
            if (owner != null) db.inbox().removeObject(owner, PlanPublication.DECISION_OBJECT, proposalId)
        }
    }

    /** Skryje najednou všechny vyřízené návrhy (přijaté, zamítnuté, nedoručené). Vrací, kolik jich bylo. */
    fun dismissFinished(nowMs: Long = System.currentTimeMillis()): Int {
        val finished = outgoing(nowMs).filter { it.status.finished }
        finished.forEach { dismiss(it.proposal.proposal.id) }
        return finished.size
    }

    /**
     * Zkopíruje trénink z cizího plánu do vlastního plánu [ownPlanId] na den [date] (vlastník to dovolil právem
     * „kopírovat“ a vyšším). Kopie je samostatná jednotka vlastního plánu; s originálem už nesouvisí.
     */
    fun copyToOwnPlan(plan: SharedPlan, workout: ScheduledWorkout, ownPlanId: String, date: String, planService: PlanService, nowMs: Long): SubmitResult {
        if (plan.right == null || plan.right == PlanRight.VIEW) return SubmitResult.Rejected(PlanRejection.NO_RIGHT)
        val self = selfIdProvider()
        val id = UUID.randomUUID().toString()
        val copy = ScheduledWorkout(id, workout.workout.copy(id = id, ownerId = self), self, date)
        return OwnPlanEditor.edit(db, planService, ownPlanId, self, listOf(PlanOp.Add(copy)), nowMs)
    }

    companion object {
        /** Stav řádku tabulky `proposal` pro vlastní odeslaný návrh. */
        const val OUTGOING = "OUTGOING"
        private const val ID_PREFIX = "out:"
        const val MAX_NOTE_LENGTH = PlanService.MAX_NOTE_LENGTH

        fun rowId(proposalId: String): String = ID_PREFIX + proposalId

        private fun encode(out: OutgoingProposal) = Wire.json.encodeToString(OutgoingProposal.serializer(), out)

        private fun row(out: OutgoingProposal) = ProposalRow(rowId(out.proposal.id), out.proposal.planId, OUTGOING, encode(out))

        internal fun decodeOutgoing(row: ProposalRow): OutgoingProposal? = row.takeIf { it.status == OUTGOING }?.let {
            runCatchingCancellable { Wire.json.decodeFromString(OutgoingProposal.serializer(), it.json) }.getOrNull()
        }

        /**
         * Čekáme od vlastníka [owner] odpověď na návrh [proposalId]? Jen na návrh, který jsme mu sami poslali a ještě
         * ho neskryli; odpovědi na cokoli jiného se neukládají ([app.pulse4.training.PlanSyncHandlers]).
         */
        fun awaitsDecision(db: AppDatabase, owner: String, proposalId: String): Boolean =
            db.plans().proposal(rowId(proposalId))?.let(::decodeOutgoing)?.ownerId == owner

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
