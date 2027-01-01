package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.domain.TimeRules
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Category
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.CircleNote
import app.pulse4.sync.CircleSharing
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.ui.CircleSharingEditor
import app.pulse4.ui.CircleSharingPlan
import app.pulse4.ui.SharingChoice
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Co uživatel do kruhu posílá, o co kruh žádá a co čeká na jeho rozhodnutí. */
data class CircleSharingView(
    val group: Group,
    /** Vlastní platná sdílení do kruhu a to, co se jimi posílá. */
    val grants: List<ShareGrant>,
    val sent: SharingChoice,
    /** Výběr uložený, dokud v kruhu nikdo další nebyl. */
    val prepared: SharingChoice,
    /** O která data správce členy žádá, kolikátá změna žádosti to je a od koho přišla (`null` = z tohoto telefonu). */
    val asked: Set<Category>,
    val askedRev: Long,
    val askedBy: String?,
    /** Požadovaná data, která uživatel neposílá a ještě o nich nerozhodl. */
    val undecided: Set<Category>,
    /** Členové, kterým jde něco poslat, a ti z nich, kteří zatím nedostávají všechno, co uživatel do kruhu posílá. */
    val targets: Set<String>,
    val newMembers: Set<String>,
    val canAsk: Boolean,
    /** U dítěte: návrhy pro kruh, na které rodič ještě neodpověděl. */
    val waiting: List<ShareGrant> = emptyList(),
) {
    /** Čeká kruh na uživatele? Bez jeho potvrzení se nic nezačne posílat. */
    val waits: Boolean get() = targets.isNotEmpty() && (undecided.isNotEmpty() || !prepared.isEmpty || newMembers.isNotEmpty())

    /** Výběr, se kterým se otevře editor. Co se teprve potvrzuje, je jen návrh. */
    val suggested: SharingChoice
        get() = SharingChoice(sent.categories + prepared.categories + undecided + asking.categories, sent.extras + prepared.extras + asking.extras)

    /** O co už je rodič požádán, ať se to neukazuje jako nic neposílané a nežádá se o to znovu. */
    val asking: SharingChoice get() = CircleSharingEditor.choiceOf(waiting)
}

/** Vlastní sdílení tak, jak o ně je rodič požádán: čekající rozšíření už noví členové v seznamu mají. */
internal fun List<ShareGrant>.asAsked(waiting: List<ShareGrant>): List<ShareGrant> = map { g -> waiting.firstOrNull { it.id == g.id } ?: g }

/**
 * Sdílení do kruhu z obou stran: správce určí, o která data kruh žádá ([Kinds.CIRCLE_SHARING]), a každý člen sám
 * vybere a potvrdí, co bude posílat. Žádost nikdy nic nezapne: sdílení vzniká jen v [save] a prochází stejnými
 * pravidly jako jinde ([ShareService.saveGrantWithPolicy]), u nezletilého tedy souhlasem rodiče. Kdo něco vynechá,
 * nedostane tutéž otázku znovu a správci se o tom nic neposílá.
 */
class CircleSharingService(
    private val db: () -> AppDatabase,
    private val settings: Settings,
    outbox: OutboxManager,
    private val selfId: () -> String,
    private val share: () -> ShareService,
    onQueued: () -> Unit = {},
) {
    /** Jen v tomto telefonu: výběr připravený předem a o kterých požadovaných datech už uživatel rozhodl. */
    @Serializable
    internal data class Local(val prepared: SharingChoice = SharingChoice(), val decided: Set<Category> = emptySet())

    private val notes = CircleBroadcast(
        TYPE, db, settings, outbox, selfId, { self, group, nowMs -> share().consent.mayBroadcastGroup(self, group, nowMs) }, onQueued,
    )

    @Synchronized
    private fun update(circleId: String, change: (Local) -> Local) =
        settings.put(LOCAL_KEY, json.encodeToString(locals() + (circleId to change(locals()[circleId] ?: Local()))))

    private fun locals(): Map<String, Local> =
        settings.getRaw(LOCAL_KEY)?.let { runCatchingCancellable { json.decodeFromString<Map<String, Local>>(it) }.getOrNull() }.orEmpty()

    /** Správce [selfId] žádá členy kruhu o [categories]; prázdný výběr žádost zruší. */
    fun ask(circleId: String, categories: Set<Category>, nowMs: Long = System.currentTimeMillis()): Result<Unit> =
        notes.change(circleId, nowMs) { current -> CircleSharing.of(circleId, CircleNote.nextRev(current, nowMs), categories) }

    /** Přidá [category] k tomu, o co kruh žádá; co už žádá, se znovu nerozesílá. */
    fun alsoAsk(circleId: String, category: Category) {
        val asked = notes.stored(circleId)?.note?.categories.orEmpty()
        if (category !in asked) ask(circleId, asked + category).getOrThrow()
    }

    fun view(self: String, group: Group, nowMs: Long = System.currentTimeMillis()): CircleSharingView {
        val note = notes.stored(group.id)?.takeIf { notes.takesPart(self, group) }
        val asked = note?.note?.categories.orEmpty()
        val local = locals()[group.id] ?: Local()
        val grants = CircleSharingEditor.grantsOf(share().grants(), group.id, self)
        val sent = CircleSharingEditor.choiceOf(grants)
        val waiting = CircleSharingEditor.grantsOf(share().waitingForGuardian(nowMs), group.id, self)
        val reachable = db().contacts().allNow().mapTo(HashSet()) { it.identity } + share().circleKeys.byIdentity().keys
        return CircleSharingView(
            group = group, grants = grants, sent = sent, prepared = local.prepared,
            asked = asked, askedRev = note?.note?.rev ?: 0L, askedBy = note?.from,
            undecided = asked - sent.categories - local.decided - CircleSharingEditor.choiceOf(waiting).categories,
            targets = MembershipPolicy.reachableTargets(group, self, reachable),
            newMembers = grants.asAsked(waiting).flatMapTo(sortedSetOf()) { MembershipPolicy.awaitingConsent(it, group, reachable) },
            canAsk = notes.canManage(self, group, nowMs),
            waiting = waiting,
        )
    }

    /** Kruhy, které na uživatele čekají ([CircleSharingView.waits]). */
    fun waiting(self: String): List<CircleSharingView> =
        share().groups().values.filter { notes.takesPart(self, it) }.sortedBy { it.id }.map { view(self, it) }.filter { it.waits }

    fun plan(self: String, view: CircleSharingView, choice: SharingChoice, nowMs: Long = System.currentTimeMillis()): CircleSharingPlan =
        CircleSharingEditor.plan(view.grants, choice, view.group.id, view.targets, self, today(nowMs), nowMs, view.waiting) { UUID.randomUUID().toString() }

    /**
     * Uloží, co uživatel potvrdil. Co se ubírá, platí hned; co se přidává, u nezletilého čeká na rodiče a výsledek
     * pak nese [ConsentPendingException]. Bez dalšího člena se výběr jen zapamatuje.
     */
    fun save(view: CircleSharingView, choice: SharingChoice, plan: CircleSharingPlan, nowMs: Long = System.currentTimeMillis()): Result<Unit> {
        val share = share()
        share.withdrawGuardianRequests(plan.withdraw)
        val taken = plan.narrow.map { share.saveGrantWithPolicy(it) }
        plan.revoke.forEach { share.revoke(it, nowMs) }
        val given = plan.widen.map { share.saveGrantWithPolicy(it) }
        val failures = (taken + given).mapNotNull { it.exceptionOrNull() }
        val failure = failures.firstOrNull { it !is ConsentPendingException } ?: failures.firstOrNull()
        if (failure == null || failure is ConsentPendingException) {
            update(view.group.id) { Local(prepared = if (view.targets.isEmpty()) choice else SharingChoice(), decided = it.decided + view.asked) }
        }
        if (!plan.isEmpty) {
            share.planAndEnqueue(nowMs)
            share.scheduleShare()
        }
        return if (failure == null) Result.success(Unit) else Result.failure(failure)
    }

    fun maintain(nowMs: Long = System.currentTimeMillis()) = notes.maintain(nowMs)

    fun handlers(): Map<String, KindHandler> = notes.handlers()

    internal fun receive(author: String, self: String, asked: CircleSharing, nowMs: Long): HandlerResult = notes.receive(author, self, asked, nowMs)

    private fun today(nowMs: Long): LocalDate = TimeRules.localDate(nowMs, settings.zoneId)

    companion object {
        /** Patří k identitě stejně jako [CircleGoalService.KEY]. */
        const val KEY = "circles.sharing"

        /** Jen id kruhů a vlastní výběr, žádná identita. */
        const val LOCAL_KEY = "circles.sharingChoice"
        private val json = Json { ignoreUnknownKeys = true }
        internal val TYPE = CircleNoteType(KEY, Kinds.CIRCLE_SHARING, CircleSharing.OBJECT_TYPE, CircleSharing.serializer(), CircleSharing::parse)
    }
}
