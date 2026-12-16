package app.pulse4.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.android.data.ProposalRow
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.ServiceMigrations
import app.pulse4.provider.ProviderError
import app.pulse4.training.ChangeProposal
import app.pulse4.training.ExportOutcome
import app.pulse4.training.ExportRecord
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.SubmitResult
import app.pulse4.training.Workout
import app.pulse4.ui.Labels
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Stav a akce obrazovky Tréninky (bod 41 analýzy): obrazovka už nevolá ServiceLocator přímo,
 * stav plánu přežije rotaci (ViewModel patří k položce navigace) a práce s DB běží mimo hlavní vlákno.
 */
class TrainingViewModel(private val sl: ServiceLocator) : ViewModel() {
    private val _planId = MutableStateFlow<String?>(null)
    val planId: StateFlow<String?> = _planId.asStateFlow()

    private val _head = MutableStateFlow<PlanRevision?>(null)
    val head: StateFlow<PlanRevision?> = _head.asStateFlow()

    private val _records = MutableStateFlow<Map<String, ExportRecord>>(emptyMap())
    /** Poslední export pro každý naplánovaný trénink (klíč = scheduledWorkoutId). */
    val records: StateFlow<Map<String, ExportRecord>> = _records.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    val proposals: StateFlow<List<ProposalRow>> =
        sl.db.plans().openProposals().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            _planId.value = withContext(Dispatchers.IO) {
                try {
                    val info = sl.ensureBridgeStarted()
                    val (_, legacy) = ServiceMigrations.deriveDeliveryHashes(info.publicKeyB64)
                    app.pulse4.android.di.OwnPlan.open(sl.db, sl.settings, info.deliveryHash, legacy, System.currentTimeMillis())
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.pulse4.domain.PLog.w("TrainingViewModel", e) { "Plan id unavailable" }
                    null
                }
            }
            reload()
        }
    }

    fun clearStatus() {
        _status.value = null
    }

    /** Znovu načte hlavičku plánu a záznamy exportů. */
    fun reload() {
        val id = _planId.value ?: return
        viewModelScope.launch {
            val (h, recs) = withContext(Dispatchers.IO) {
                RoomPlanStore(sl.db).head(id) to sl.exportService.records(id)
            }
            _head.value = h
            _records.value = latestRecordPerWorkout(recs)
        }
    }

    fun saveToPlan(workout: Workout, date: String) {
        val id = _planId.value ?: return
        viewModelScope.launch {
            _status.value = withContext(Dispatchers.IO) {
                val self = sl.bridge.ensureStarted().deliveryHash
                val now = System.currentTimeMillis()
                val store = RoomPlanStore(sl.db)
                if (store.head(id) == null) store.saveRevision(PlanRevision(id, self, 1, null, self, now, emptyList()))
                val h = requireNotNull(store.head(id))
                val sw = ScheduledWorkout(UUID.randomUUID().toString(), workout.copy(ownerId = self), self, date)
                submitMessage(
                    sl.planService.submit(
                        ChangeProposal(UUID.randomUUID().toString(), id, h.revision, self, listOf(PlanOp.Add(sw)), now),
                        now,
                    ),
                )
            }
            reload()
        }
    }

    fun export(sw: ScheduledWorkout) {
        val id = _planId.value ?: return
        val revision = _head.value?.revision ?: return
        viewModelScope.launch {
            _status.value = withContext(Dispatchers.IO) {
                try {
                    exportMessage(sl.exportService.run(id, revision, sw.id, sw.date, sw.workout))
                } catch (e: ProviderError) {
                    Labels.error(e)
                }
            }
            reload()
        }
    }

    fun decide(proposalId: String, accept: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                sl.planService.decide(proposalId, accept, now, sl.bridge.ensureStarted().deliveryHash)
                // Odpověď autorovi i nová verze pro diváky vzniknou ze stavu plánu (A-02).
                sl.shareService.flushPlanNotifications(now)
            }
            reload()
        }
    }

    companion object {
        fun submitMessage(r: SubmitResult): String = when (r) {
            is SubmitResult.Accepted -> "Jednotka uložena do tréninkového plánu (revize ${r.revision.revision})"
            is SubmitResult.Rejected -> "Nelze přidat: ${r.reason}"
            else -> "Návrh čeká na schválení"
        }

        fun exportMessage(o: ExportOutcome): String = when (o) {
            is ExportOutcome.Finished -> "Export do Garmin Connect dokončen"
            is ExportOutcome.NeedsVerification -> "Nutno ověřit v Garmin Connect"
            is ExportOutcome.ExternalChange -> "Trénink byl v Garminu změněn mimo aplikaci – nepřepsáno"
            is ExportOutcome.Failed -> "Export selhal: ${o.record.message}"
        }

        /** Stejná volba jako dřív v UI: první záznam pro daný trénink. */
        fun latestRecordPerWorkout(records: List<ExportRecord>): Map<String, ExportRecord> {
            val out = LinkedHashMap<String, ExportRecord>()
            for (r in records) out.putIfAbsent(r.scheduledWorkoutId, r)
            return out
        }
    }
}
