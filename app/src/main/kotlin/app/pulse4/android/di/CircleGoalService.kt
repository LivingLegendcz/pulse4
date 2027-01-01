package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.toDomain
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityDuration
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.domain.TimeRules
import app.pulse4.domain.durationS
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.OwnerDayAssembler
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sync.CircleGoal
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import app.pulse4.sync.CircleGoalSport
import app.pulse4.sync.CircleNote
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import app.pulse4.ui.CircleGoalProgress
import app.pulse4.ui.DayWindow
import app.pulse4.ui.GoalActivity
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * Společný cíl kruhu, třeba „dohromady 100 km za týden“.
 *
 * Mezi telefony putuje jen zadání cíle od správce ([Kinds.CIRCLE_GOAL]). Kolik je splněno, si každý telefon počítá sám
 * z aktivit nebo denních kroků, které od členů podle jejich sdílení má, a z vlastních, které uživatel v kruhu sdílí. Cíl
 * tak nikomu neprozradí nic, co by neviděl i bez něj. Když potřebuje data, o která kruh ještě nežádá, správce o ně
 * členy požádá ([askFor]); bez jejich potvrzení se nic nezačne sdílet.
 */
class CircleGoalService(
    private val db: () -> AppDatabase,
    private val settings: Settings,
    outbox: OutboxManager,
    selfId: () -> String,
    /** Vlastní sdílení, která právě platí (u dítěte jen schválená zástupcem). */
    private val effectiveGrants: () -> List<ShareGrant>,
    mayBroadcast: (self: String, group: Group, nowMs: Long) -> Boolean,
    onQueued: () -> Unit = {},
    /** Přidá druh dat do žádosti kruhu o sdílení ([CircleSharingService.alsoAsk]). */
    private val askFor: (circleId: String, category: Category) -> Unit = { _, _ -> },
) {
    private val notes = CircleBroadcast(TYPE, db, settings, outbox, selfId, mayBroadcast, onQueued)

    /** Platný cíl kruhu, nebo `null` (žádný není, nebo ho správce ukončil). */
    fun goalOf(circleId: String): CircleGoal? = notes.stored(circleId)?.note?.takeUnless { it.ended }

    /** Smí uživatel [self] cíl kruhu [group] nastavit, změnit a ukončit? */
    fun canManage(self: String, group: Group, nowMs: Long = System.currentTimeMillis()): Boolean = notes.canManage(self, group, nowMs)

    fun set(
        circleId: String,
        metric: CircleGoalMetric,
        sport: CircleGoalSport,
        period: CircleGoalPeriod,
        target: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<Unit> = notes.change(circleId, nowMs) { current ->
        CircleGoal(circleId, CircleNote.nextRev(current, nowMs), metric, sport.takeIf { metric.bySport } ?: CircleGoalSport.ALL, period, target, setOn = today(nowMs).toString())
    }.onSuccess { runCatchingCancellable { askFor(circleId, metric.source) } }

    fun end(circleId: String, nowMs: Long = System.currentTimeMillis()): Result<Unit> = notes.change(circleId, nowMs) { current ->
        current?.copy(rev = CircleNote.nextRev(current, nowMs), ended = true)
    }

    fun maintain(nowMs: Long = System.currentTimeMillis()) = notes.maintain(nowMs)

    fun handlers(): Map<String, KindHandler> = notes.handlers()

    internal fun receive(author: String, self: String, goal: CircleGoal, nowMs: Long): HandlerResult = notes.receive(author, self, goal, nowMs)

    private fun zone(): ZoneId = runCatchingCancellable { ZoneId.of(settings.zoneId) }.getOrDefault(ZoneOffset.UTC)

    private fun today(nowMs: Long): LocalDate = TimeRules.localDate(nowMs, zone().id)

    /**
     * Stav cíle kruhu [group] ke dni [today]; [received] jsou aktivity a denní souhrny přijaté od ostatních. `null`, když cíl není.
     * [self] předává obrazovka: každý přepočet by jinak kvůli vlastní identitě znovu zapínal spojení.
     */
    fun progress(self: String, group: Group, received: List<ReceivedRow>, today: LocalDate): CircleGoalProgress? {
        val goal = goalOf(group.id)?.takeIf { notes.takesPart(self, group) } ?: return null
        val from = CircleGoalProgress.neededFrom(goal.period, today)
        val steps = goal.metric == CircleGoalMetric.STEPS
        val byAuthor = received.filter { if (steps) it.objectType == DAILY else it.objectType == ACTIVITY && !ImportService.isMultisportLegId(it.objectId) }
            .groupBy { it.author }
        val others = (group.activeMembers - self).sorted().map { id -> id to byAuthor[id]?.let { if (steps) receivedSteps(it) else receivedActivities(it) } }
        val own = if (steps) ownSteps(group, self, from, today) else ownActivities(group, self, from)
        return CircleGoalProgress.of(goal, today, listOf(self to own) + others)
    }

    /** Přijaté aktivity se souhrnem; `null`, když člen souhrny nesdílí (třeba jen trasu), aby se neukázala nula. */
    private fun receivedActivities(rows: List<ReceivedRow>): List<GoalActivity>? = rows.mapNotNull { row ->
        val a = runCatchingCancellable { json.decodeFromString<ReceivedSummary>(row.payload) }.getOrNull() ?: return@mapNotNull null
        val day = DayWindow.parse(a.localDate) ?: return@mapNotNull null
        val time = ActivityDuration.of(row.objectId, a.totalTimeS, a.movingTimeS) ?: return@mapNotNull null
        GoalActivity(day, Sport.entries.firstOrNull { it.name == a.sport } ?: Sport.OTHER, a.distanceM, time, a.ascentM)
    }.takeIf { it.isNotEmpty() }

    /** Kroky z přijatých dnů; `null`, když je člen nesdílí nebo je jeho starší verze aplikace posílat neumí. */
    private fun receivedSteps(rows: List<ReceivedRow>): List<GoalActivity>? = rows.mapNotNull { row ->
        val p = runCatchingCancellable { Wire.json.decodeFromString(SharedProjection.serializer(), row.payload) }.getOrNull() ?: return@mapNotNull null
        val count = (p.fields[Field.STEPS_DAILY] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
        DayWindow.parse(p.date)?.let { stepsOf(it, count) }
    }.takeIf { it.isNotEmpty() }

    private fun stepsOf(day: LocalDate, count: Double) = GoalActivity(day, Sport.OTHER, distanceM = null, timeS = null, steps = count)

    /** Vlastní kroky ve dnech a ze zdrojů, které uživatel s kruhem sdílí; stejné číslo, jaké dostanou ostatní. */
    private fun ownSteps(group: Group, self: String, from: LocalDate, today: LocalDate): List<GoalActivity>? {
        val grants = grantsSeenBy(group, self, Field.STEPS_DAILY).ifEmpty { return null }
        return db().observations().forTypeInRange(MetricType.STEPS.name, from.toString(), today.toString()).map { it.toDomain() }.groupBy { it.localDate }
            .mapNotNull { (date, rows) ->
                val day = DayWindow.parse(date) ?: return@mapNotNull null
                val shared = rows.filter { row -> grants.any { it.allowsProvider(row.provider) && it.scope.covers(day) } }
                (OwnerDayAssembler.assemble(day, shared).values[Field.STEPS_DAILY] as? JsonPrimitive)?.doubleOrNull?.let { stepsOf(day, it) }
            }
    }

    /** Vlastní sdílení pole [field], která dostává aspoň jeden další člen kruhu. */
    private fun grantsSeenBy(group: Group, self: String, field: Field): List<ShareGrant> {
        val others = group.activeMembers - self
        return effectiveGrants().filter { grant ->
            val scopeGroup = grant.groupId?.let { if (it == group.id) group else notes.group(it) }
            grant.ownerId == self && grant.allows(field) && MembershipPolicy.effectiveRecipients(grant, scopeGroup).any { it in others }
        }
    }

    /**
     * Vlastní aktivity, jejichž souhrn od uživatele dostává aspoň jeden další člen kruhu. Ostatní se nezapočítají ani
     * na jeho telefonu, aby součet odpovídal tomu, co vidí kruh. `null`, když v kruhu aktivity nesdílí.
     */
    private fun ownActivities(group: Group, self: String, from: LocalDate): List<GoalActivity>? {
        val grants = grantsSeenBy(group, self, Field.ACT_SUMMARY).ifEmpty { return null }
        // O den dřív: den aktivity se bere v jejím časovém pásmu.
        val sinceMs = from.minusDays(1).atStartOfDay(zone()).toInstant().toEpochMilli()
        return db().activities().since(sinceMs).mapNotNull { row ->
            val a = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), row.json) }.getOrNull() ?: return@mapNotNull null
            val day = TimeRules.localDate(a.startUtcMs, a.zoneId)
            if (isMultisportChildActivity(a) || grants.none { it.allowsProvider(a.provider) && it.scope.covers(day) }) return@mapNotNull null
            GoalActivity(day, a.sport, a.distanceM, a.durationS, a.ascentM)
        }
    }

    /** Jen to, co cíl potřebuje; trasu a grafy z přijaté aktivity není proč skládat. */
    @Serializable
    private data class ReceivedSummary(
        val sport: String,
        val localDate: String,
        val totalTimeS: Double? = null,
        val movingTimeS: Double? = null,
        val distanceM: Double? = null,
        val ascentM: Double? = null,
    )

    companion object {
        /** Patří k identitě: jde do zálohy identity (ne nastavení) a při změně klíče člena ji upraví `IdentityRemap`. */
        const val KEY = "circles.goals"
        private const val ACTIVITY = "activity"
        private const val DAILY = "daily"
        private val json = Json { ignoreUnknownKeys = true }
        internal val TYPE = CircleNoteType(KEY, Kinds.CIRCLE_GOAL, CircleGoal.OBJECT_TYPE, CircleGoal.serializer(), CircleGoal::parse)
    }
}
