package app.pulse4.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.analytics.RunGoal
import app.pulse4.analytics.RunRecords
import app.pulse4.analytics.ThresholdEstimate
import app.pulse4.android.R
import app.pulse4.android.brand.sendWorkout
import app.pulse4.android.brand.signedIn
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.ProposalRow
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.TemplateRow
import app.pulse4.android.data.effectiveDurationS
import app.pulse4.android.di.GarminSyncFailures
import app.pulse4.android.di.OwnPlanEditor
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.ServiceMigrations
import app.pulse4.android.di.WatchWorkouts
import app.pulse4.android.work.BleSessions
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.Sport
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.ProviderError
import app.pulse4.sync.Wire
import app.pulse4.training.ExportOutcome
import app.pulse4.training.ExportRecord
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.SubmitResult
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.Labels
import app.pulse4.ui.PlanChanges
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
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

    /** Návrhy spolupracovníků, které čekají na rozhodnutí o plánu na této obrazovce (ne o jiném uloženém plánu). */
    val proposals: StateFlow<List<ProposalRow>> =
        combine(sl.db.plans().openProposals(), _planId) { rows, id -> rows.filter { it.planId == id } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _sending = MutableStateFlow<WatchSend?>(null)

    /** Jak dopadlo poslední odeslání do hodinek, ať začalo kdekoli; `null`, dokud se nic neposílalo. */
    val sending: StateFlow<WatchSend?> = _sending.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /** Úprava plánu právě běží: tlačítka plánu jsou vypnutá, dvojí klepnutí nic nezdvojí (H2-04). */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Vlastní šablony tréninků (tabulka workout_template), řazené podle názvu. */
    val templates: StateFlow<List<TemplateRow>> =
        sl.db.plans().templates().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Karty „Dnešní trénink“ a „Běžecký plán“; `null`, dokud se nespočítají. */
    internal val trainingDay: StateFlow<TrainingDay?> =
        DailyTrainingLoader.watch(sl.db, sl.settings, _head).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Uloží běžecký cíl, `null` ho zruší; karty se přepočítají samy. */
    fun setRunGoal(goal: RunGoal?) {
        sl.settings.runGoal = goal
    }

    /** Nejlepší úseky vlastních běhů pro rekordy; prázdné, dokud se nespočítají. */
    val runs: StateFlow<List<RunRecords.Run>> =
        RunRecordsLoader.watch(sl.db, sl.settings).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val manualThresholds = MutableStateFlow<Pair<Int?, Int?>>(null to null)

    /** Prahové tempo a výkon pro cíle předvoleb: ruční hodnota, jinak odhad z vlastních aktivit. */
    val thresholds: StateFlow<AthleteThresholds> =
        combine(sl.db.activities().allSummaries(), manualThresholds, runs, sl.settings.equipmentFlow) { rows, (pace, ftp), runs, equipment ->
            val measured = runs.associate { it.id to it.measured }
            AthleteThresholds.of(pace, ftp, rows.map { it.toThresholdSession(measured[it.id]) }, System.currentTimeMillis(), equipment)
        }.flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AthleteThresholds.NONE)

    /** Uloží ruční hodnoty; `null` vrátí odhad z aktivit. */
    fun setThresholds(paceSPerKm: Int?, ftpW: Int?) {
        manualThresholds.value = paceSPerKm to ftpW
        sl.settings.trainingThresholdPaceS = paceSPerKm
        sl.settings.trainingFtpW = ftpW
    }

    init {
        viewModelScope.launch {
            manualThresholds.value = withContext(Dispatchers.IO) {
                sl.settings.equipment // naplní tok uloženou hodnotou
                sl.settings.trainingThresholdPaceS to sl.settings.trainingFtpW
            }
        }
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
            val id = _planId.value ?: return@launch
            // Plán mění i zprávy spolupracovníků (právo upravovat) a kopie z cizího plánu: obrazovka se obnoví sama.
            sl.db.plans().headRevisionFlow(id).distinctUntilChanged().collect { reload() }
        }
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

    /** [onSaved] se zavolá, jen když trénink v plánu opravdu je; jinak zůstane otevřený i s důvodem. */
    fun saveToPlan(workout: Workout, date: String, onSaved: () -> Unit) = act { id ->
        val result = edit(id) { self -> listOf(PlanOp.Add(ScheduledWorkout(UUID.randomUUID().toString(), workout.copy(ownerId = self), self, date))) }
        if (result is SubmitResult.Accepted) withContext(Dispatchers.Main) { onSaved() }
        PlanMessages.saved(result).text(sl.context)
    }

    /** Zpráva o předchozí akci nepatří k právě otevřenému tréninku. */
    fun clearStatus() {
        _status.value = null
        _sending.update { s -> s.takeUnless { it.unsaved() != null } }
    }

    /** Přesune trénink vlastního plánu na jiný den; diváci plánu dostanou novou verzi. */
    fun moveWorkout(sw: ScheduledWorkout, date: LocalDate) {
        val op = PlanChanges.reschedule(sw, date) ?: return
        editPlan({ r -> PlanMessages.changed(r, R.string.plans_workout_moved) }) { listOf(op) }
    }

    private val _mobilityOnWatch = MutableStateFlow(sl.settings.mobilityOnWatch)
    val mobilityOnWatch: StateFlow<WorkoutKind?> get() = _mobilityOnWatch

    /** Mobilitu nemají všechny hodinky: kam ji uživatel pošle, tam půjde i příště. Jiné tréninky mají vždy svou aktivitu. */
    fun rememberActivity(w: Workout, kind: WorkoutKind) {
        if (w.kind != WorkoutKind.MOBILITY) return
        _mobilityOnWatch.value = kind.takeIf { it != WorkoutKind.MOBILITY }
        viewModelScope.launch(Dispatchers.IO) { sl.settings.mobilityOnWatch = _mobilityOnWatch.value }
    }

    /** Změní, ve které aktivitě se má trénink z plánu v hodinkách spustit; platí až po dalším odeslání. */
    fun watchActivity(sw: ScheduledWorkout, kind: WorkoutKind) {
        rememberActivity(sw.workout, kind)
        val op = PlanChanges.inWatchAs(sw, kind) ?: return
        editPlan({ r -> PlanMessages.changed(r, R.string.plans_workout_watch_activity) }) { listOf(op) }
    }

    /** Smaže trénink z vlastního plánu; diváci plánu dostanou novou verzi. */
    fun deleteWorkout(sw: ScheduledWorkout) {
        editPlan({ r -> PlanMessages.changed(r, R.string.plans_workout_deleted) }) { listOf(PlanOp.Remove(sw.id)) }
    }

    /**
     * Úprava vlastního plánu v jedné transakci s čtením jeho hlavy ([OwnPlanEditor]); nová verze se hned porovná
     * s tím, co mají diváci plánu, a rozdíl se zařadí k odeslání (A-02).
     */
    private fun editPlan(message: (SubmitResult) -> PlanMessage, ops: (self: String) -> List<PlanOp>) =
        act { id -> message(edit(id, ops)).text(sl.context) }

    private fun edit(planId: String, ops: (self: String) -> List<PlanOp>): SubmitResult {
        val self = sl.bridge.ensureStarted().deliveryHash
        val now = System.currentTimeMillis()
        return OwnPlanEditor.edit(sl.db, sl.planService, planId, self, ops(self), now)
            .also { if (it is SubmitResult.Accepted) sl.shareService.flushPlanNotifications(now) }
    }

    /** Jedna akce s plánem najednou: dvojí klepnutí nic nezdvojí. Výsledek [work] se ukáže v [into]. */
    private fun act(work: suspend (planId: String) -> String?) = act(_status, work)

    private fun <T> act(into: MutableStateFlow<T>, work: suspend (planId: String) -> T) {
        val id = _planId.value ?: return
        if (!_busy.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                into.value = withContext(Dispatchers.IO) { work(id) }
            } finally {
                _busy.value = false
            }
            reload()
        }
    }

    /** Uloží trénink z editoru jako vlastní šablonu. */
    fun saveTemplate(workout: Workout) {
        viewModelScope.launch {
            _status.value = withContext(Dispatchers.IO) {
                val row = templateRow(workout, UUID.randomUUID().toString(), sl.context.getString(R.string.plans_template_unnamed))
                sl.db.plans().putTemplate(row)
                sl.context.getString(R.string.plans_template_saved, row.name)
            }
        }
    }

    fun deleteTemplate(id: String) {
        viewModelScope.launch { withContext(Dispatchers.IO) { sl.db.plans().deleteTemplate(id) } }
    }

    /** Zápis do Garmin Connect s nejasným výsledkem: nejdřív ho jen ověří, pokračuje až podle toho. */
    fun recheck(sw: ScheduledWorkout) = act { id -> toAccount(id, sw).let { (_, text) -> text } }

    /** Uloží [workout] do plánu na [day], ohlásí to přes [onSaved] a pošle ho do hodinek. */
    fun send(workout: Workout, day: LocalDate, onSaved: () -> Unit = {}) = act(_sending) { id ->
        // Druhé klepnutí dřív, než se karta přepočítá, pošle trénink uložený prvním; nezaloží další.
        fun saved() = RoomPlanStore(sl.db).head(id)?.workouts?.firstOrNull { it.date == day.toString() && it.workout.signature() == workout.signature() }
        val result = if (saved() != null) null else edit(id) { self ->
            listOf(PlanOp.Add(ScheduledWorkout(UUID.randomUUID().toString(), workout.copy(ownerId = self), self, day.toString())))
        }
        saved()?.let {
            withContext(Dispatchers.Main) { onSaved() }
            deliver(id, it)
        }
            ?: result?.takeUnless { it is SubmitResult.Accepted }?.let { WatchSend.Failed(day.toString(), null, PlanMessages.saved(it).text(sl.context)) }
    }

    /** Pošle do hodinek trénink, který už v plánu je. */
    fun sendPlanned(sw: ScheduledWorkout) = act(_sending) { id -> deliver(id, sw) }

    /** Odpověď „ano“ na otázku, jestli trénink poslat přes Garmin Connect, když do hodinek neprošel. */
    fun sendViaAccount(sw: ScheduledWorkout) = act(_sending) { id -> viaAccount(id, sw) }

    /** Odpověď „teď ne“: neúspěch na kartě zůstane i s nabídkou, jen se už neptá. */
    fun declineAccount() = _sending.update { (it as? WatchSend.Failed)?.copy(ask = false) ?: it }

    /** Kam trénink jde: do Garminu, do Corosu, nebo když je připojené obojí, do obou. */
    private suspend fun deliver(planId: String, sw: ScheduledWorkout): WatchSend {
        val coros = sl.brandSources.of(SourceBrand.COROS)?.takeIf { it.signedIn } ?: return toGarmin(planId, sw)
        _sending.value = WatchSend.Running(sw, toWatch = false, toCoros = true)
        val (arrived, note) = coros.sendWorkout(sw.workout, LocalDate.parse(sw.date), LocalDate.now(ZoneId.of(sl.settings.zoneId)))
        if (arrived) sl.exportService.markInCoros(planId, sw)
        if (sl.garminDirect.canUpload || sl.garminExt.connected) return when (val garmin = toGarmin(planId, sw)) {
            is WatchSend.Done -> garmin.copy(corosNote = note)
            is WatchSend.Failed -> garmin.copy(corosNote = note)
            is WatchSend.Running -> garmin
        }
        return if (arrived) WatchSend.Done(sw, null, note) else WatchSend.Failed(sw.date, sw, note.orEmpty(), toWatch = false, toCoros = true)
    }

    /**
     * Pošle trénink rovnou do hodinek, když je telefon zná a den už se do nich vejde; jinak do účtu Garmin. Do účtu se zapíše i při přímém odeslání,
     * ale až po spojení s hodinkami: tak v nich zůstane i po synchronizaci Garmin Connect a při neúspěchu se jde zeptat.
     */
    private suspend fun toGarmin(planId: String, sw: ScheduledWorkout): WatchSend {
        if (!sl.garminDirect.canUpload || !WatchWorkouts.fits(LocalDate.parse(sw.date), LocalDate.now(ZoneId.of(sl.settings.zoneId)))) return viaAccount(planId, sw)
        _sending.value = WatchSend.Running(sw, toWatch = true)
        val connected = sl.garminExt.connected
        var account: Pair<Boolean, String>? = null
        return try {
            BleSessions.runWatchTask(sl.context, BleSessions.Kind.WATCH_UPLOAD) {
                sl.watchWorkouts.send(planId, sw) { if (connected) account = toAccount(planId, sw) }
            }
            WatchSend.Done(sw, account?.takeUnless { (done, _) -> done }?.second)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            val inAccount = account?.first == true
            WatchSend.Failed(sw.date, sw, GarminSyncFailures.uploadMessage(e) ?: throw e, inAccount = inAccount, canUseAccount = connected && !inAccount)
        }
    }

    private fun viaAccount(planId: String, sw: ScheduledWorkout): WatchSend {
        _sending.value = WatchSend.Running(sw, toWatch = false)
        val (done, text) = toAccount(planId, sw)
        return if (done) WatchSend.Done(sw, null) else WatchSend.Failed(sw.date, sw, text, toWatch = false)
    }

    private fun toAccount(planId: String, sw: ScheduledWorkout): Pair<Boolean, String> = try {
        val out = sl.exportService.run(planId, RoomPlanStore(sl.db).head(planId)?.revision ?: 0, sw.id, sw.date, sw.workout)
        (out is ExportOutcome.Finished) to PlanMessages.exported(out).text(sl.context)
    } catch (e: ProviderError) {
        false to Labels.error(e)
    }

    /**
     * Rozhodnutí o návrhu spolupracovníka. Výsledek se vlastníkovi vždy řekne: přijetí se nemusí povést (autor
     * mezitím přišel o právo, plán se změnil, změnu nejde použít) a návrh pak z čekajících zmizí jako zamítnutý.
     */
    fun decide(proposalId: String, accept: Boolean) = act {
        val now = System.currentTimeMillis()
        val result = OwnPlanEditor.decide(sl.db, sl.planService, proposalId, accept, sl.bridge.ensureStarted().deliveryHash, now)
        // Odpověď autorovi i nová verze pro diváky vzniknou ze stavu plánu (A-02).
        sl.shareService.flushPlanNotifications(now)
        PlanMessages.decided(result).text(sl.context)
    }

    companion object {
        /**
         * Řádek šablony z tréninku v editoru. Šablona nenese ničí identitu (ownerId se maže), vlastníka dostane
         * trénink až při uložení do plánu; přejmenování identity se jí proto netýká.
         */
        fun templateRow(workout: Workout, id: String, fallbackName: String): TemplateRow {
            val name = workout.name.ifBlank { fallbackName }
            return TemplateRow(id, name, Wire.json.encodeToString(Workout.serializer(), workout.copy(id = id, name = name, ownerId = "")))
        }

        /** Trénink uložený jako vlastní šablona; poškozený řádek se přeskočí. */
        fun templateWorkout(row: TemplateRow): Workout? =
            runCatchingCancellable { Wire.json.decodeFromString(Workout.serializer(), row.json) }.getOrNull()

        /** Stejná volba jako dřív v UI: první záznam pro daný trénink. */
        fun latestRecordPerWorkout(records: List<ExportRecord>): Map<String, ExportRecord> {
            val out = LinkedHashMap<String, ExportRecord>()
            for (r in records) out.putIfAbsent(r.scheduledWorkoutId, r)
            return out
        }
    }
}

/** [run] jsou nejlepší úseky uvnitř běhu z [RunRecordsLoader] a zda platí jeho vzdálenost; bez nich by prahové tempo jinde v aplikaci vyšlo jinak. */
internal fun ActivitySummaryRow.toThresholdSession(run: RunRecords.Measured?) = ThresholdEstimate.Session(
    sport = Sport.entries.firstOrNull { it.name == sport } ?: Sport.OTHER,
    startUtcMs = startUtcMs,
    distanceM = distanceM.takeUnless { distanceEstimated || run?.distanceWrong == true },
    movingTimeS = movingTimeS?.takeIf { it > 0.0 } ?: effectiveDurationS(),
    avgPowerW = avgPowerW,
    efforts = run?.efforts.orEmpty(),
)
