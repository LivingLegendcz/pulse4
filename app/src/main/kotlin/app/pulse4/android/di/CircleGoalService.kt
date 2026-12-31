package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.Settings
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityDuration
import app.pulse4.domain.Sport
import app.pulse4.domain.TimeRules
import app.pulse4.domain.durationS
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.CircleGoal
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import app.pulse4.sync.CircleGoalSport
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import app.pulse4.ui.CircleGoalProgress
import app.pulse4.ui.DayWindow
import app.pulse4.ui.GoalActivity
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Společný cíl kruhu, třeba „dohromady 100 km za týden“.
 *
 * Mezi telefony putuje jen zadání cíle od správce ([Kinds.CIRCLE_GOAL]). Kolik je splněno, si každý telefon počítá sám
 * z aktivit, které od členů podle jejich sdílení už má, a z vlastních aktivit, které uživatel v kruhu sdílí. Cíl tak
 * nikomu neprozradí nic, co by neviděl i bez něj, a nic se kvůli němu nezačne sdílet.
 */
@Suppress("TooManyFunctions") // jedna funkce celá: uložení, rozeslání, příjem a výpočet, aby šla vcelku odebrat
class CircleGoalService(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val selfId: () -> String,
    /** Vlastní sdílení, která právě platí (u dítěte jen schválená zástupcem). */
    private val effectiveGrants: () -> List<ShareGrant>,
    /** Smí z tohoto telefonu odejít zpráva o kruhu? (`GuardianConsentService.mayBroadcastGroup`) */
    private val mayBroadcast: (self: String, group: Group, nowMs: Long) -> Boolean,
    /** Zprávy pro členy čekají na odeslání. */
    private val onQueued: () -> Unit = {},
) {
    @Serializable
    internal data class Sent(val rev: Long, val eventId: String, val atMs: Long, val done: Boolean = false)

    /** @property from správce, od kterého cíl přišel; `null` = rozesílá ho tento telefon */
    @Serializable
    internal data class Stored(val goal: CircleGoal, val from: String? = null, val sent: Map<String, Sent> = emptyMap())

    @Serializable
    internal data class State(val goals: Map<String, Stored> = emptyMap())

    private val lock = Any()

    /** Stejné pořadí jako v [ContactMailboxService]: nejdřív transakce, potom zámek (příjem běží uvnitř transakce). */
    private fun <T> exclusively(block: () -> T): T =
        db().runInTransaction(java.util.concurrent.Callable { synchronized(lock) { block() } })

    private fun load(): State = decode(settings.getRaw(KEY)) ?: State()

    private fun save(state: State) = settings.put(KEY, json.encodeToString(state))

    private fun group(circleId: String): Group? = db().grants().group(circleId)?.json?.let { raw ->
        runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), raw) }.getOrNull()
    }

    /** Platný cíl kruhu, nebo `null` (žádný není, nebo ho správce ukončil). */
    fun goalOf(circleId: String): CircleGoal? = load().goals[circleId]?.goal?.takeUnless { it.ended }

    /** Smí uživatel [self] cíl kruhu [group] nastavit, změnit a ukončit? */
    fun canManage(self: String, group: Group, nowMs: Long = System.currentTimeMillis()): Boolean =
        takesPart(self, group) && CircleAdminPolicy.hasAuthority(group, self) && mayBroadcast(self, group, nowMs)

    private fun takesPart(self: String, group: Group): Boolean = !group.dissolved && self in group.activeMembers

    fun set(
        circleId: String,
        metric: CircleGoalMetric,
        sport: CircleGoalSport,
        period: CircleGoalPeriod,
        target: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<Unit> = change(circleId, nowMs) { current ->
        CircleGoal(circleId, CircleGoal.nextRev(current, nowMs), metric, sport, period, target, setOn = today(nowMs).toString())
    }

    fun end(circleId: String, nowMs: Long = System.currentTimeMillis()): Result<Unit> = change(circleId, nowMs) { current ->
        current?.copy(rev = CircleGoal.nextRev(current, nowMs), ended = true)
    }

    private fun change(circleId: String, nowMs: Long, next: (CircleGoal?) -> CircleGoal?): Result<Unit> = runCatchingCancellable {
        val self = selfId()
        val group = requireNotNull(group(circleId)) { "Unknown circle" }
        check(canManage(self, group, nowMs)) { "Only an admin may change the goal" }
        exclusively {
            val state = load()
            val goal = next(state.goals[circleId]?.goal) ?: return@exclusively
            require(goal.isValid) { "Invalid goal" }
            save(state.copy(goals = state.goals + (circleId to Stored(goal))))
        }
        maintain(nowMs)
        // Cíl je uložený, i když se odeslání nepodaří naplánovat; pak odejde při nejbližší synchronizaci.
        runCatchingCancellable { onQueued() }
    }

    /**
     * Spouští se před každou synchronizací: zapomene cíle kruhů, do kterých uživatel už nepatří, a členům, kteří ještě
     * nemají platné znění, ho zařadí do fronty. Tak ho dostane i člen přidaný nebo vrácený později.
     */
    fun maintain(nowMs: Long = System.currentTimeMillis()) {
        if (load().goals.isEmpty()) return
        val self = selfId()
        val reachable = db().contacts().allNow().mapTo(HashSet()) { it.identity }
        CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).mapTo(reachable) { it.identity }
        val messages = exclusively {
            val before = load()
            val queued = ArrayList<OutboxItem>()
            val goals = LinkedHashMap<String, Stored>()
            for ((circleId, stored) in before.goals) {
                val row = db().grants().group(circleId) ?: continue
                val group = runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), row.json) }.getOrNull()
                when {
                    // Nečitelný řádek kruhu není důvod cíl zapomenout.
                    group == null -> goals[circleId] = stored
                    !takesPart(self, group) -> Unit
                    !distributes(stored, group) || !canManage(self, group, nowMs) -> goals[circleId] = stored
                    else -> goals[circleId] = distribute(self, stored, group.activeMembers.filter { it != self && it in reachable }, nowMs, queued)
                }
            }
            if (goals != before.goals) save(State(goals))
            queued
        }
        messages.forEach(outbox::enqueueReplacing)
    }

    /** Cíl rozesílá správce, který ho nastavil; když jím už není, převezmou to zbývající správci. */
    private fun distributes(stored: Stored, group: Group): Boolean =
        stored.from == null || !CircleAdminPolicy.hasAuthority(group, stored.from)

    private fun distribute(self: String, stored: Stored, recipients: List<String>, nowMs: Long, queued: MutableList<OutboxItem>): Stored {
        val sent = LinkedHashMap<String, Sent>()
        for (recipient in recipients) {
            val last = stored.sent[recipient]?.let(::withDeliveryState)
            if (last != null && isCurrent(last, stored.goal.rev, nowMs)) {
                sent[recipient] = last
            } else {
                val item = message(self, recipient, stored.goal, nowMs)
                queued += item
                sent[recipient] = Sent(stored.goal.rev, item.eventId, nowMs)
            }
        }
        return Stored(stored.goal, from = null, sent = sent)
    }

    private fun row(sent: Sent) = db().outbox().find(sent.eventId)

    private fun withDeliveryState(sent: Sent): Sent =
        if (!sent.done && row(sent)?.state == DeliveryState.ACKED.name) sent.copy(done = true) else sent

    /**
     * Člen znění má, je na cestě, nebo se do fronty vrátí samo (nedostupný příjemce, starší verze aplikace, která druh
     * zprávy nezná). Ztracené nebo odmítnuté (člen ještě neměl aktuální kruh) se po [RETRY_MS] pošle znovu.
     */
    private fun isCurrent(sent: Sent, rev: Long, nowMs: Long): Boolean {
        val fresh = sent.done || nowMs - sent.atMs < RETRY_MS
        return sent.rev == rev && (fresh || row(sent)?.let(::willArrive) == true)
    }

    private fun willArrive(row: OutboxRow): Boolean =
        row.state in WAITING || (row.state == DeliveryState.REJECTED_BY_PEER.name && row.lastError == RejectReason.UNKNOWN_SCHEMA.name)

    private fun message(self: String, recipient: String, goal: CircleGoal, nowMs: Long): OutboxItem {
        val wire = MessageBuilder(self).build(
            recipient = recipient,
            kind = Kinds.CIRCLE_GOAL,
            objectType = CircleGoal.OBJECT_TYPE,
            objectId = goal.circleId,
            objectVersion = goal.rev,
            payload = goal.encode(),
            nowMs = nowMs,
        )
        return OutboxItem(
            eventId = wire.envelope.eventId, recipient = recipient, kind = Kinds.CIRCLE_GOAL,
            objectType = CircleGoal.OBJECT_TYPE, objectId = goal.circleId, objectVersion = goal.rev,
            grantId = null, wire = Wire.encode(wire), createdAtMs = nowMs,
        )
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.CIRCLE_GOAL to KindHandler { env, payload, _, nowMs ->
            // Hlavička musí mluvit o témže cíli jako obsah: podle ní se zpráva řadí a zahazuje jako zastaralá.
            val goal = CircleGoal.parse(payload)?.takeIf { env.objectId == it.circleId && env.objectVersion == it.rev }
            if (goal == null || env.objectType != CircleGoal.OBJECT_TYPE) {
                HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            } else {
                receive(env.author, env.recipient, goal, nowMs)
            }
        },
    )

    /** Cíl se bere jen od současného správce kruhu, ve kterém je i uživatel. */
    internal fun receive(author: String, self: String, goal: CircleGoal, nowMs: Long): HandlerResult = synchronized(lock) {
        val group = group(goal.circleId)
        if (group == null || !takesPart(self, group) || !CircleAdminPolicy.hasAuthority(group, author)) {
            return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        val state = load()
        val known = state.goals[goal.circleId]
        if (!goal.plausibleAfter(known?.goal, nowMs)) return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val next = when {
            goal.supersedes(known?.goal) -> Stored(goal, from = author)
            // Totéž znění od jiného správce: cíl převzal po tom, kdo ho nastavil.
            goal == known?.goal && known.from != null && known.from != author -> known.copy(from = author)
            else -> return HandlerResult.Stale
        }
        save(state.copy(goals = state.goals + (goal.circleId to next)))
        HandlerResult.Applied
    }

    private fun zone(): ZoneId = runCatchingCancellable { ZoneId.of(settings.zoneId) }.getOrDefault(ZoneOffset.UTC)

    private fun today(nowMs: Long): LocalDate = TimeRules.localDate(nowMs, zone().id)

    /**
     * Stav cíle kruhu [group] ke dni [today]; [received] jsou aktivity přijaté od ostatních. `null`, když cíl není.
     * [self] předává obrazovka: každý přepočet by jinak kvůli vlastní identitě znovu zapínal spojení.
     */
    fun progress(self: String, group: Group, received: List<ReceivedRow>, today: LocalDate): CircleGoalProgress? {
        val goal = goalOf(group.id)?.takeIf { takesPart(self, group) } ?: return null
        val from = CircleGoalProgress.neededFrom(goal.period, today)
        val byAuthor = received.filter { it.objectType == ACTIVITY && !ImportService.isMultisportLegId(it.objectId) }.groupBy { it.author }
        val others = (group.activeMembers - self).sorted().map { id -> id to byAuthor[id]?.let(::receivedActivities) }
        return CircleGoalProgress.of(goal, today, listOf(self to ownActivities(group, self, from)) + others)
    }

    /** Přijaté aktivity se souhrnem; `null`, když člen souhrny nesdílí (třeba jen trasu), aby se neukázala nula. */
    private fun receivedActivities(rows: List<ReceivedRow>): List<GoalActivity>? = rows.mapNotNull { row ->
        val a = runCatchingCancellable { json.decodeFromString<ReceivedSummary>(row.payload) }.getOrNull() ?: return@mapNotNull null
        val day = DayWindow.parse(a.localDate) ?: return@mapNotNull null
        val time = ActivityDuration.of(row.objectId, a.totalTimeS, a.movingTimeS) ?: return@mapNotNull null
        GoalActivity(day, Sport.entries.firstOrNull { it.name == a.sport } ?: Sport.OTHER, a.distanceM, time)
    }.takeIf { it.isNotEmpty() }

    /**
     * Vlastní aktivity, jejichž souhrn od uživatele dostává aspoň jeden další člen kruhu. Ostatní se nezapočítají ani
     * na jeho telefonu, aby součet odpovídal tomu, co vidí kruh. `null`, když v kruhu aktivity nesdílí.
     */
    private fun ownActivities(group: Group, self: String, from: LocalDate): List<GoalActivity>? {
        val others = group.activeMembers - self
        val grants = effectiveGrants().filter { grant ->
            val scopeGroup = grant.groupId?.let { if (it == group.id) group else group(it) }
            grant.ownerId == self && grant.allows(Field.ACT_SUMMARY) && MembershipPolicy.effectiveRecipients(grant, scopeGroup).any { it in others }
        }
        if (grants.isEmpty()) return null
        // O den dřív: den aktivity se bere v jejím časovém pásmu.
        val sinceMs = from.minusDays(1).atStartOfDay(zone()).toInstant().toEpochMilli()
        return db().activities().since(sinceMs).mapNotNull { row ->
            val a = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), row.json) }.getOrNull() ?: return@mapNotNull null
            val day = TimeRules.localDate(a.startUtcMs, a.zoneId)
            if (isMultisportChildActivity(a) || grants.none { it.allowsProvider(a.provider) && it.scope.covers(day) }) return@mapNotNull null
            GoalActivity(day, a.sport, a.distanceM, a.durationS)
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
    )

    companion object {
        /** Patří k identitě: jde do zálohy identity (ne nastavení) a při změně klíče člena ji upraví `IdentityRemap`. */
        const val KEY = "circles.goals"
        internal const val RETRY_MS = 24L * 3600 * 1000
        private const val ACTIVITY = "activity"
        private val WAITING = setOf(
            DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION, DeliveryState.FAILED_PERMANENT,
        ).mapTo(HashSet()) { it.name }
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        internal fun decode(raw: String?): State? =
            raw?.let { runCatchingCancellable { json.decodeFromString<State>(it) }.getOrNull() }

        /**
         * Změna identity [oldId] na [newId] v uloženém stavu [raw]; `null`, když se nic nemění. Nové identitě se cíl
         * pošle znovu; při změně vlastní identity ([own]) všem.
         */
        internal fun remap(raw: String?, oldId: String, newId: String, own: Boolean): String? {
            val state = decode(raw) ?: return null
            val next = State(
                state.goals.mapValues { (_, stored) ->
                    stored.copy(
                        from = if (stored.from == oldId) newId else stored.from,
                        sent = if (own) emptyMap() else stored.sent - oldId - newId,
                    )
                },
            )
            return json.encodeToString(next).takeIf { next != state }
        }
    }
}
