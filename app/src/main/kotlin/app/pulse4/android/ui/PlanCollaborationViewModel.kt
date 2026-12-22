package app.pulse4.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.android.R
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.OutgoingView
import app.pulse4.android.di.PlanActionException
import app.pulse4.android.di.PlanCollaboration
import app.pulse4.android.di.PlanProblem
import app.pulse4.android.di.PlanSharing
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.SharedPlan
import app.pulse4.domain.PLog
import app.pulse4.domain.TimeRules
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.Wire
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanPublication
import app.pulse4.training.PlanRejection
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.SubmitResult
import app.pulse4.ui.PlanShareEditor
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Jedno sdílení vlastního plánu pro obrazovku: komu (kontakty nebo kruh) a s jakým právem. */
data class PlanShareView(val grant: ShareGrant, val right: PlanRight, val recipients: List<String>, val circle: Group?)

/**
 * Spolupráce na tréninkových plánech na obrazovce Tréninky (H2-04): sdílení vlastního plánu, plány, které s námi
 * sdílejí ostatní, a vlastní návrhy změn do nich. Stav plánu vlastního plánu a jeho úpravy drží [TrainingViewModel].
 */
@Suppress("TooManyFunctions") // jedna funkce na akci obrazovky
class PlanCollaborationViewModel(private val sl: ServiceLocator) : ViewModel() {
    private val selfIdProvider = { sl.bridge.ensureStarted().deliveryHash }
    private val collaboration = PlanCollaboration(sl.db, sl.outbox, selfIdProvider, onQueued = { sl.shareService.scheduleShare() })
    private val sharing = PlanSharing(sl.shareService, selfIdProvider)

    private val _self = MutableStateFlow<String?>(null)
    private val ownPlanId = MutableStateFlow<String?>(null)

    private val _notice = MutableStateFlow<String?>(null)

    /** Výsledek poslední akce (sdílení, návrh, kopie) jako věta pro uživatele. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /** Akce právě běží: tlačítka jsou vypnutá, dvojí klepnutí nic nezdvojí. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    val contacts: StateFlow<List<ContactRow>> = sl.db.contacts().all().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Review H2-V01: členové společných kruhů, se kterými nejsme spárovaní, pod jménem, které předal správce kruhu.
     * Plán sdílený s kruhem dostávají i oni a mohou k němu posílat návrhy; obrazovka je podle toho pojmenuje.
     */
    val circleMemberNames: StateFlow<Map<String, String>> = sl.db.settings().observe(listOf(CircleMemberKeys.KEY))
        .map { rows -> CircleMemberKeys.decode(rows.firstOrNull()?.value).associate { it.identity to it.name } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val groups = sl.db.grants().groups().map { rows ->
        rows.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }
    }.flowOn(Dispatchers.IO)

    /** Kruhy, ve kterých jsme potvrzeným členem: s nimi lze plán sdílet. */
    val circles: StateFlow<List<Group>> = combine(groups, _self) { all, self ->
        all.filter { self != null && !it.dissolved && self in it.activeMembers }.sortedBy { it.name.lowercase() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Aktivní sdílení vlastního plánu, nejstarší první. */
    val shares: StateFlow<List<PlanShareView>> = combine(sl.db.grants().all(), groups, _self, ownPlanId) { rows, all, self, planId ->
        if (self == null || planId == null) return@combine emptyList()
        val grants = rows.filter { !it.revoked }.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
        val byId = all.associateBy { it.id }
        PlanShareEditor.sharesOf(planId, grants, self).mapNotNull { g ->
            g.planRight(planId)?.let { right -> PlanShareView(g, right, g.recipients.sorted(), g.groupId?.let(byId::get)) }
        }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Plány, které s námi sdílejí ostatní. */
    val sharedPlans: StateFlow<List<SharedPlan>> = sl.db.inbox().objects(PlanPublication.PLAN_OBJECT)
        .map { PlanCollaboration.sharedPlansOf(it) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Vlastní návrhy do cizích plánů se stavem; mění se s odpovědí vlastníka i se stavem zprávy ve frontě. */
    val outgoing: StateFlow<List<OutgoingView>> =
        combine(sl.db.plans().outgoingProposals(), sl.db.inbox().objects(PlanPublication.DECISION_OBJECT), sl.db.outbox().recent()) { _, _, _ -> }
            .map { collaboration.outgoing() }
            .flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            _self.value = withContext(Dispatchers.IO) {
                runCatchingCancellable { selfIdProvider() }.onFailure { PLog.w("PlanCollaboration", it) { "Own identity unavailable" } }.getOrNull()
            }
        }
    }

    /** Vlastní plán, ke kterému se vztahuje sdílení (ID z [TrainingViewModel.planId]). */
    fun bindOwnPlan(planId: String?) {
        ownPlanId.value = planId
    }

    fun clearNotice() {
        _notice.value = null
    }

    fun shareWithContacts(recipients: Set<String>, right: PlanRight) = ownerAction(R.string.plans_share_saved) { planId, now ->
        sharing.shareWith(planId, recipients, right, TimeRules.localDate(now, sl.settings.zoneId), now)
    }

    fun shareWithCircle(groupId: String, right: PlanRight) = ownerAction(R.string.plans_share_saved) { planId, now ->
        sharing.shareWithCircle(planId, groupId, right, TimeRules.localDate(now, sl.settings.zoneId), now)
    }

    fun changeRight(grantId: String, right: PlanRight) = ownerAction(R.string.plans_share_right_changed) { planId, now ->
        sharing.changeRight(grantId, planId, right, now)
    }

    fun stopSharing(grantId: String) = ownerAction(R.string.plans_share_stopped) { _, now ->
        sharing.stop(grantId, now)
        Result.success(Unit)
    }

    /** Návrh změn [ops] do plánu [plan]; vlastník ho přijme nebo zamítne (s právem „upravovat“ se použije hned). */
    fun propose(plan: SharedPlan, ops: List<PlanOp>, note: String?) = perform(R.string.plans_proposal_sent) { now ->
        collaboration.propose(plan, ops, note, now)
    }

    /** Zkopíruje trénink z cizího plánu do vlastního plánu na den [date]. */
    fun copyToOwnPlan(plan: SharedPlan, workout: ScheduledWorkout, date: LocalDate) = perform(R.string.plans_copied) { now ->
        val planId = ownPlanId.value ?: return@perform Result.failure<Unit>(PlanActionException(PlanProblem.OwnPlanMissing))
        when (val r = collaboration.copyToOwnPlan(plan, workout, planId, date.toString(), sl.planService, now)) {
            is SubmitResult.Accepted -> Result.success(Unit).also { sl.shareService.flushPlanNotifications(now) }
            is SubmitResult.Rejected -> Result.failure<Unit>(
                PlanActionException(if (r.why == PlanRejection.NO_RIGHT) PlanProblem.CopyNotAllowed else PlanProblem.Refused(r.why)),
            )
            else -> Result.success(Unit)
        }
    }

    /** Vyřízený návrh zmizí ze seznamu „Moje návrhy“. */
    fun dismiss(proposalId: String) {
        viewModelScope.launch { withContext(Dispatchers.IO) { collaboration.dismiss(proposalId) } }
    }

    /** Všechny vyřízené návrhy zmizí ze seznamu najednou. */
    fun dismissFinished() {
        viewModelScope.launch { withContext(Dispatchers.IO) { collaboration.dismissFinished() } }
    }

    private fun ownerAction(okRes: Int, block: (planId: String, nowMs: Long) -> Result<*>) = perform(okRes) { now ->
        val planId = ownPlanId.value ?: return@perform Result.failure<Unit>(PlanActionException(PlanProblem.OwnPlanMissing))
        block(planId, now)
    }

    private fun perform(okRes: Int, block: (nowMs: Long) -> Result<*>) {
        if (!_busy.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                _notice.value = withContext(Dispatchers.IO) {
                    val result = runCatchingCancellable { block(System.currentTimeMillis()).getOrThrow() }
                    result.fold(
                        onSuccess = { sl.context.getString(okRes) },
                        onFailure = { e ->
                            // Uživatel dostane větu z prostředků podle druhu neúspěchu; text nečekané výjimky patří do logu.
                            val message = PlanMessages.failure(e)
                            if (message.res == R.string.plans_action_failed) PLog.w("PlanCollaboration", e) { "Plan action failed" }
                            message.text(sl.context)
                        },
                    )
                }
            } finally {
                _busy.value = false
            }
        }
    }
}
