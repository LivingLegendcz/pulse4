package app.pulse4.android.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.PersonalLoad
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.Readiness
import app.pulse4.analytics.RunGoal
import app.pulse4.analytics.RunPlan
import app.pulse4.analytics.SessionEffort
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.Settings
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ImportService
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.SyncArea
import app.pulse4.sync.Wire
import app.pulse4.ui.BirthDatePolicy
import app.pulse4.ui.ChoiceOrder
import app.pulse4.ui.DaySummaries
import app.pulse4.ui.WorkoutTraits
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

private const val ADULT_AGE = 18
private const val DAY_MS = 86_400_000L
/** Zdroj, ze kterého nic nepřišlo měsíc, už člověk nejspíš nepoužívá; platí pro něj jen uložené aktivity. */
private const val SOURCE_ABANDONED_DAYS = 30

/** Jak často se návrh přepočítá sám: „před 20 hodinami“ i datum se mění, i když nová data nepřijdou. */
private val REFRESH = 10.minutes
/** Stahování zapisuje po částech; přepočet počká, aby neběžel po každém řádku. */
private val WRITE_BURST = 1.seconds

/** Z čeho se počítá plán k běžeckému cíli; i náhled při jeho zadávání, aby se při každé změně nečetla databáze. */
internal data class RunPlanner(private val sessions: List<RatedSession>, val today: LocalDate, private val zone: ZoneId, val adult: Boolean) {
    fun plan(goal: RunGoal): RunPlan.Result? = RunPlan.of(goal, sessions, today, zone, adult)
}

/** Všechno, co obrazovka Tréninky potřebuje na dnešek. */
internal data class TrainingDay(val training: DailyTraining.Result, val planner: RunPlanner, val goal: RunGoal?, val plan: RunPlan.Result?)

/** Návrh na dnešní trénink z databáze pro obrazovku Tréninky. */
internal object DailyTrainingLoader {
    /** Návrh, který se obnoví po nových aktivitách, měřeních, stažení i změně plánu ([planChanges]). */
    fun watch(db: AppDatabase, settings: Settings, planChanges: Flow<*>): Flow<TrainingDay?> {
        val ticks = flow { while (true) { emit(Unit); delay(REFRESH) } }
        val changes = merge(ticks, changes(db, settings), planChanges)
        var first = true
        return changes.conflate().map {
            if (first) first = false else delay(WRITE_BURST)
            runCatchingCancellable { load(db, settings, ZoneId.of(settings.zoneId), System.currentTimeMillis()) }.getOrNull()
        }.flowOn(Dispatchers.IO)
    }

    /** Nová data a volby, které mění návrh i kartu „Váš den“; kromě vlastního plánu a času. */
    fun changes(db: AppDatabase, settings: Settings): Flow<*> = merge(
        db.activities().recentSummaries(1), db.observations().observeRevisionSince(DaySummaries.firstDay(LocalDate.now()).toString()),
        db.areaStates().all(), settings.zoneIdFlow, settings.trainingChoiceOrderFlow, settings.equipmentFlow, settings.illnessFlow, settings.runGoalFlow,
    )

    /** Volejte mimo hlavní vlákno. Stav po noci počítá stejně jako Připravenost a „Váš den“ na Dnes, aby si neodporovaly. */
    fun load(db: AppDatabase, settings: Settings, zone: ZoneId, nowMs: Long): TrainingDay {
        val birthDate = BirthDatePolicy.fromStored(settings.getRaw(KEY_BIRTH_DATE))
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val from = DaySummaries.firstDay(today).toString()
        val rows = (DaySummaries.TYPES + MetricType.STRESS).flatMap { db.observations().forTypeInRange(it.name, from, today.toString()) }.map { it.toDomain() }
        val hrMax = settings.hrMaxReference(today)?.bpm
        val resting = db.observations().latest(MetricType.RESTING_HEART_RATE.name)?.value?.roundToInt()
        val historyFrom = nowMs - DailyTraining.HISTORY_DAYS * DAY_MS
        fun rated(rows: List<ActivityRow>) = rated(rows, hrMax, resting)
        val sessions = rated(db.activities().since(historyFrom))
        // Kdo má za 60 dní málo aktivit, toho srovnáme i s jeho staršími; ostatním se starší ani nečtou.
        val older = if (sessions.count { it.sport != Sport.WALKING } > PersonalLoad.MIN_HISTORY) emptyList()
        else rated(db.activities().since(nowMs - DailyTraining.OLDER_DAYS * DAY_MS).filter { it.startUtcMs < historyFrom })
        val adult = birthDate != null && BirthDatePolicy.ageYears(birthDate, today) >= ADULT_AGE
        val planner = RunPlanner(sessions, today, zone, adult)
        val goal = settings.runGoal
        val plan = goal?.let(planner::plan)
        val result = DailyTraining.evaluate(
            DailyTraining.Input(
                nowMs = nowMs,
                zone = zone,
                sessions = sessions,
                older = older,
                hrMaxBpm = hrMax,
                restingBpm = resting,
                readiness = Readiness.evaluate(loadReadinessInputs(db, today)).verdict,
                nightBelow = (DaySummaries.of(rows, today).night as? NightDeviation.Result.Day)?.below,
                recovery = DaySummaries.recovery(rows, today),
                lastDataMs = dataMs(db).filter { it <= nowMs }.maxOrNull()?.takeIf { nowMs - it < SOURCE_ABANDONED_DAYS * DAY_MS },
                adult = adult,
                planned = planned(db, settings, today),
                illness = settings.illness,
                // Po odběhnutém běhu už plán dnešek neomezuje.
                plan = plan?.takeIf { it.on(today) !in it.done }?.let { DailyTraining.PlanDay(it.on(today)) },
            )
        )
        // Běh z plánu k cíli je první i při vlastním pořadí druhů.
        val sorted = (result as? DailyTraining.Result.Advice)?.let { a -> a.copy(options = ChoiceOrder.sort(a.options, settings.trainingChoiceOrder).sortedByDescending { it.planned != null }) }
        return TrainingDay(sorted ?: result, planner, goal, plan)
    }

    private fun rated(rows: List<ActivityRow>, hrMax: Int?, resting: Int?): List<RatedSession> = rows.mapNotNull { row ->
        val activity = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), row.json) }.getOrNull()
        activity?.takeUnless { isMultisportLeg(it) }?.let { a -> SessionEffort.rate(a, hrMax, resting)?.let { if (a.sport == Sport.STRENGTH) it.copy(trained = WorkoutTraits.trained(a.strengthSets)) else it } }
    }

    /** Dnešní aktivity pro kartu „Váš den“, každá jen jednou, i když ji hlásí víc zdrojů. */
    fun activitiesOf(db: AppDatabase, today: LocalDate, zone: ZoneId): List<RatedSession> =
        DailyTraining.distinct(rated(db.activities().since(today.atStartOfDay(zone).toInstant().toEpochMilli()), null, null)).sortedBy { it.startMs }

    /** Kdy naposledy přišla data ze zdrojů, které se stahují samy: stažení účtu a měření přečtená přímo z hodinek. */
    private fun dataMs(db: AppDatabase): List<Long> =
        TODAY_SERIES_TYPES.mapNotNull { t -> db.observations().latest(t.name)?.toDomain()?.let(WatchWindows::lastSample)?.let { it.endUtcMs ?: it.startUtcMs } } +
            SyncArea.entries.filter { it != SyncArea.WEIGHT }.mapNotNull { db.areaStates().get(it.name)?.lastSuccessMs }

    /** Úseky multisportu (triatlon) jsou uložené i zvlášť; počítá se jen celek. */
    private fun isMultisportLeg(a: Activity) =
        ImportService.isMultisportLegId(a.id) || "multisport-leg" in a.tags || a.tags.any { it.startsWith("parent:") }

    /** Trénink z vlastního plánu na dnešek; při více trénincích ten náročnější. Bez založeného plánu nic nevytváří. */
    private fun planned(db: AppDatabase, settings: Settings, today: LocalDate): DailyTraining.Planned? {
        val planId = settings.getRaw(Settings.KEY_OWN_PLAN_ID)?.takeIf { it.isNotBlank() }
        val workouts = planId?.let { runCatchingCancellable { RoomPlanStore(db).head(it) }.getOrNull() }?.workouts.orEmpty()
        return workouts.filter { it.date == today.toString() }
            .map { sw -> DailyTraining.Planned(sw.id, sw.workout.name, WorkoutTraits.isDemanding(sw.workout), WorkoutTraits.isGentle(sw.workout)) }
            .maxByOrNull { it.demanding }
    }
}
