package app.pulse4.android.di

import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.toDomain
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.PLog
import app.pulse4.domain.TimeRules
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.LapIn
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.EnqueueResult
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.InFlight
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.LedgerReconciler
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.PlanContext
import app.pulse4.sync.PlannedSend
import app.pulse4.sync.ProtocolLimits
import app.pulse4.sync.RejectReason
import app.pulse4.sync.SentLedger
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.SentRecord
import app.pulse4.sync.ShareBuilder
import app.pulse4.sync.Wire
import app.pulse4.training.PlanPublication
import app.pulse4.training.PlanService
import app.pulse4.training.PlanStore
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** Co si plánovač pamatuje mezi běhy. */
@Serializable
internal data class SharePlannerState(
    /** Otisk všeho, co určuje, kdo má co dostat (granty, členství, kontakty, zóny). Změna = porovnat vše. */
    val fingerprint: String = "",
    /** Kontakty a čas jejich ověření při posledním běhu; jiný čas znamená nové spárování. */
    val contacts: Map<String, Long> = emptyMap(),
    val lastFullAtMs: Long = 0,
)

/** Jak dlouho už pro příjemce něco čeká, aniž by se jeho aplikace ozvala. */
@Serializable
internal data class RecipientSilence(
    val sinceMs: Long,
    /** Uživatel zvolil „čekat dál“: do té doby se na příjemce znovu neptáme. */
    val snoozedUntilMs: Long = 0,
)

/** Příjemce, který se dlouho neozval, pro obrazovku sdílení. */
data class SilentRecipient(val identity: String, val silentSinceMs: Long, val waitingItems: Int, val paused: Boolean)

/**
 * Plánovač sdílení: z aktuálních grantů, členství a dat určí, co má každý příjemce mít, porovná to s evidencí
 * odeslaného a zařadí rozdíl (novou verzi nebo odebrání).
 *
 * Běžný běh přepočítá jen objekty, které se změnily ([app.pulse4.android.data.ShareChangeLog]), a řádky evidence,
 * které nejsou v klidu. Vše se porovná jen tehdy, když se změní, kdo má co dostat (otisk grantů, členství,
 * kontaktů a zón), jednou denně pro jistotu u denních souhrnů, a vždy, když evidence změn není k dispozici.
 */
@Suppress("TooManyFunctions") // jeden běh plánovače: režim, příjemci, limity, dny, aktivity a zápis evidence
internal class SharePlanner(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    private val outbox: OutboxManager,
    /** Zápis řádku evidence odeslaného (stejný, jaký používá zbytek [ShareService]). */
    private val recordSent: (recipient: String, objectKey: String, version: Long, storedHash: String) -> Unit,
    /**
     * Vlastníkův pohled na váhu a složení těla pro dny `from..to` (viz [ShareService]): do denních souhrnů vstupuje
     * jen to, co vlastník vidí ve svých grafech. Výchozí hodnota (paměťové fakes) nic nefiltruje.
     */
    private val ownerBodyView: (observations: List<MetricObservation>, from: String, to: String) -> List<MetricObservation> =
        { o, _, _ -> o },
    /**
     * Otisk nastavení, podle kterých [ownerBodyView] rozhoduje a jejichž změna se nepropíše do měření (váhový filtr,
     * skrytá aplikace, jiný profil). Evidence změn takovou změnu nevidí, proto je součástí otisku plánovače.
     */
    private val ownerBodyViewVersion: () -> String = { "" },
    private val recordDeliveredKey: (grantId: String, recipient: String, objectKey: String) -> Unit,
) {
    private val json = Wire.json
    private val trackSerializer = ListSerializer(TrackPoint.serializer())
    private val maxEventBytes = ProtocolLimits().maxEventBytes

    /** Evidence odeslaného načtená pro jeden běh; zápisy se do ní promítají hned. */
    private class Ledger(rows: List<SentRow>) : SentLedger {
        private val records = HashMap<Pair<String, String>, SentRecord>()
        private val holdersByKey = HashMap<String, MutableSet<String>>()

        init {
            rows.forEach { put(it.recipient, it.objectKey, SentMarkers.decode(it.version, it.contentHash)) }
        }

        fun put(recipient: String, objectKey: String, record: SentRecord) {
            records[recipient to objectKey] = record
            val holders = holdersByKey.getOrPut(objectKey) { HashSet() }
            if (SentMarkers.mayHoldCopy(record)) holders += recipient else holders -= recipient
        }

        override fun last(recipient: String, objectKey: String): SentRecord? = records[recipient to objectKey]
        override fun holders(objectKey: String): Collection<String> = holdersByKey[objectKey].orEmpty()
        fun keysWithHolders(prefix: String): List<String> = holdersByKey.filter { it.key.startsWith(prefix) && it.value.isNotEmpty() }.keys.toList()
        fun hasHolders(): Boolean = holdersByKey.any { it.value.isNotEmpty() }
    }

    /** Kolik zpráv ještě smí plánovač příjemci zařadit; liší se podle toho, jak dlouho se příjemce neozval. */
    private class Capacity(inFlight: List<InFlight>, private val liveness: Liveness) {
        private val pending = HashMap<String, Int>()
        private val open = HashMap<String, Int>()

        init {
            for (item in inFlight) {
                open.merge(item.recipient, 1, Int::plus)
                if (item.state == DeliveryState.QUEUED || item.state == DeliveryState.HANDED_TO_TRANSPORT) {
                    pending.merge(item.recipient, 1, Int::plus)
                }
            }
        }

        fun allows(recipient: String, historical: Boolean): Boolean = when {
            // Dlouho tichý příjemce: jediná otevřená zpráva, aby se o nás po návratu dozvěděl; nic dalšího se nevytváří.
            liveness.isDormant(recipient) -> (open[recipient] ?: 0) < 1
            !historical -> true
            // Několik dní ticho: do limitu se počítá i to, co už leží na uzlu.
            liveness.isQuiet(recipient) -> (open[recipient] ?: 0) < MAX_PENDING_PER_RECIPIENT
            else -> (pending[recipient] ?: 0) < MAX_PENDING_PER_RECIPIENT
        }

        fun hasRoom(recipient: String): Boolean = allows(recipient, historical = true)

        /** Kolik starších objektů se příjemci v tomto běhu ještě vejde. */
        fun room(recipient: String): Int = when {
            liveness.isDormant(recipient) -> 1 - (open[recipient] ?: 0)
            liveness.isQuiet(recipient) -> MAX_PENDING_PER_RECIPIENT - (open[recipient] ?: 0)
            else -> MAX_PENDING_PER_RECIPIENT - (pending[recipient] ?: 0)
        }.coerceAtLeast(0)

        fun take(recipient: String) {
            pending.merge(recipient, 1, Int::plus)
            open.merge(recipient, 1, Int::plus)
        }
    }

    private class Liveness(private val silence: Map<String, RecipientSilence>, private val lastHeard: Map<String, Long>, private val nowMs: Long) {
        fun silentSinceMs(recipient: String): Long? = silence[recipient]?.let { maxOf(it.sinceMs, lastHeard[recipient] ?: 0L) }
        private fun silentForMs(recipient: String): Long = silentSinceMs(recipient)?.let { nowMs - it } ?: 0L
        fun isDormant(recipient: String): Boolean = silentForMs(recipient) >= DORMANT_AFTER_MS
        fun isQuiet(recipient: String): Boolean = silentForMs(recipient) >= QUIET_AFTER_MS
    }

    private enum class Enqueued { QUEUED, THROTTLED, DROPPED, QUEUE_FULL }

    /** Všechno, co jeden běh potřebuje a co se během něj mění. */
    private class Run(
        val self: String,
        val nowMs: Long,
        val today: LocalDate,
        val zone: ZoneId,
        val activeGrants: List<ShareGrant>,
        val groups: Map<String, Group>,
        val contactIds: Set<String>,
        val reachable: Set<String>,
        /** Review H2-V01: circle members whose key an admin passed on; they get only their circles' data. */
        val circleKeyed: Set<String>,
        val ledger: Ledger,
        val inFlight: Set<Triple<String, String, Long>>,
        val capacity: Capacity,
        val liveness: Liveness,
    ) {
        var queued = 0
        var queueFull = false

        /** Řádky evidence, ke kterým se plánovač vrací jen kvůli odložení nebo proto, že se nikdy nic nezařadilo. */
        val parked = HashMap<Pair<String, String>, SentRow>()

        /** Co se v tomto běhu kvůli limitu na příjemce nezařadilo. */
        val throttled = HashSet<Pair<String, String>>()
        val builder = ShareBuilder(self, MessageBuilder(self))
        val context = PlanContext(
            canSendTo = { it in reachable },
            mayReceiveData = { it in contactIds },
            mayReceiveGrant = { g, r -> mayReceive(g, r) },
            inFlight = { recipient, key, version -> Triple(recipient, key, version) in inFlight },
            mayResendLost = { !liveness.isDormant(it) },
        )

        fun mayReceive(grant: ShareGrant, recipient: String): Boolean =
            recipient in contactIds || (grant.groupId != null && recipient in circleKeyed)

        /** Členové s klíčem od správce, kteří s tímto telefonem právě teď sdílejí nějaký kruh. */
        private val circlePeers: Set<String> by lazy {
            circleKeyed.filterTo(HashSet()) { id -> groups.values.any { CircleMemberKeys.shareCircle(it, id, self) } }
        }

        /** Smí [recipient] dostat zprávu, která nepatří k žádnému grantu (odpověď na jeho návrh změny plánu)? */
        fun mayReceiveAnswer(recipient: String): Boolean = recipient in contactIds || recipient in circlePeers
    }

    /** Naplánuje a zařadí vše, co je potřeba. Vrací počet zařazených zpráv (nové verze i odebrání). */
    fun run(self: String, nowMs: Long, effectiveGrants: List<ShareGrant>, groups: Map<String, Group>): Int {
        val zone = ZoneId.of(settings.zoneId)
        val today = LocalDate.now(zone)
        val changes = data.shareChanges()
        val changesWereTracked = changes?.ensureInstalled() ?: false
        val dirty = changes?.claim().orEmpty()
        val state = loadState()

        val contacts = data.contacts().allNow()
        val contactIds = contacts.mapTo(HashSet()) { it.identity }
        val cleaningUp = PendingContactRemovals.decode(settings.getRaw(PendingContactRemovals.KEY)).map { it.identity }
        val circleKeyed = circleKeyed(contactIds)
        val pairedAt = contacts.associate { it.identity to it.verifiedAtMs }
        if (state != null && state.contacts != pairedAt) {
            for (contact in contacts) {
                if (state.contacts[contact.identity] == contact.verifiedAtMs) continue
                // Nové spárování: protistrana o svou kopii našich dat mohla přijít (odebrala si nás), takže se její
                // evidence porovná znovu. A my jsme mohli přijít o kopii jejích dat: požádáme ji o totéž.
                resetRecipient(contact.identity)
                requestSnapshotFrom(self, contact.identity, nowMs)
            }
            // Uloží se hned: běh, který skončí předčasně (plná fronta), nesmí totéž spárování zpracovat znovu.
            saveState(state.copy(contacts = pairedAt))
        }
        // Nepotvrzené souhrny po lhůtě a žádosti příjemců o snapshot.
        outbox.expireStale(nowMs).forEach { (recipient, key) -> markForResend(recipient, key, SentMarkers.EXPIRED) }

        val ownGrants = effectiveGrants.filter { it.active && it.ownerId == self }.sortedBy { it.id }
        // Grant, který sdílí jen tréninkový plán, nenese denní souhrny ani aktivity; plány řeší [planPlans] (A-02).
        val activeGrants = ownGrants.filter { it.fields.isNotEmpty() }
        val recipientsByGrant = activeGrants.associateWith { g ->
            MembershipPolicy.effectiveRecipients(g, g.groupId?.let(groups::get))
                .filterTo(sortedSetOf()) { it in contactIds || (g.groupId != null && it in circleKeyed) }
        }
        val reachable = contactIds + cleaningUp + circleKeyed
        val inFlightItems = outbox.inFlight()
        val liveness = updateLiveness(inFlightItems, nowMs)
        val fingerprint = fingerprint(activeGrants, recipientsByGrant, reachable, liveness)
        val everything = !changesWereTracked || state == null || state.fingerprint != fingerprint
        val dailyRefresh = everything || nowMs - state.lastFullAtMs >= DAILY_REFRESH_MS || nowMs < state.lastFullAtMs

        val planDao = data.sharePlan()
        val unsettled = if (everything) emptyList() else planDao?.unsettled().orEmpty().filter { isShared(it.objectKey) }
        val ledgerRows = when {
            dailyRefresh || planDao == null -> planDao?.shared() ?: data.inbox().allSentNow().filter { isShared(it.objectKey) }
            else -> (dirty + unsettled.map { it.objectKey }).distinct().chunked(SQL_IN_CHUNK).flatMap { planDao.forKeys(it) }
        }
        val allLedgerRows = ledgerRows + planDao?.planLedger().orEmpty()
        val run = Run(
            self, nowMs, today, zone, activeGrants, groups, contactIds, reachable, circleKeyed, Ledger(allLedgerRows),
            inFlightItems.filter { isShared(it.objectKey) }.mapTo(HashSet()) { Triple(it.recipient, it.objectKey, it.version) },
            Capacity(inFlightItems, liveness), liveness,
        )
        allLedgerRows.filter { SentMarkers.isDeferred(it.contentHash) || it.version <= 0L }.associateByTo(run.parked) { it.recipient to it.objectKey }
        var plannedDays: Set<String>? = emptySet()
        var plannedActivities: Set<String>? = emptySet()
        val hasRecipients = recipientsByGrant.values.any { it.isNotEmpty() }
        if (hasRecipients || run.ledger.hasHolders()) {
            // Řádky evidence, které nejsou v klidu, má smysl znovu porovnat, jen když pro příjemce smíme něco zařadit.
            val retry = retryKeys(run, unsettled)
            val from = activeGrants.mapNotNull { it.scope.from?.let { f -> runCatchingCancellable { LocalDate.parse(f) }.getOrNull() } }.minOrNull()
                ?: today.minusDays(DEFAULT_WINDOW_DAYS)
            val days = if (dailyRefresh) null else (dirty + retry).filter { it.startsWith(DAILY) }
            val activities = if (everything) null else (dirty + retry).filter { it.startsWith(ACTIVITY) }
            plannedDays = days?.toSet()
            plannedActivities = activities?.toSet()
            planDays(run, from, days)
            if (!run.queueFull) planActivities(run, from, activities)
        }
        planPlans(run, ownGrants)
        if (run.queueFull) {
            // Fronta je plná: vlastní archiv zůstává, uživatel uvidí stav. Převzaté změny se neuzavřou a příští běh začne znovu.
            return run.queued
        }
        changes?.release(keep = emptySet())
        settleParked(run) { key -> wasPlanned(key, plannedDays, plannedActivities) }
        saveState(
            SharePlannerState(
                fingerprint = fingerprint,
                contacts = pairedAt,
                lastFullAtMs = if (dailyRefresh) nowMs else state.lastFullAtMs,
            ),
        )
        return run.queued
    }

    /** Review H2-V01: members of shared circles whose key an admin passed on (not contacts). */
    private fun circleKeyed(contactIds: Set<String>): Set<String> =
        CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).mapTo(HashSet()) { it.identity } - contactIds

    /**
     * Jen kopie sdílených plánů a odpovědi na návrhy (A-02), bez denních souhrnů a aktivit: po přijetí návrhu nebo po
     * úpravě plánu. Vrací počet zařazených zpráv.
     */
    fun runPlans(self: String, nowMs: Long, effectiveGrants: List<ShareGrant>, groups: Map<String, Group>): Int {
        val planDao = data.sharePlan() ?: return 0
        val zone = ZoneId.of(settings.zoneId)
        val contactIds = data.contacts().allNow().mapTo(HashSet()) { it.identity }
        val cleaningUp = PendingContactRemovals.decode(settings.getRaw(PendingContactRemovals.KEY)).map { it.identity }
        // Review H2-V01: plán sdílený s kruhem jde i členům, jejichž klíč předal správce, stejně jako data v [run].
        val circleKeyed = circleKeyed(contactIds)
        val inFlightItems = outbox.inFlight()
        val liveness = updateLiveness(inFlightItems, nowMs)
        val run = Run(
            self, nowMs, TimeRules.localDate(nowMs, settings.zoneId), zone, emptyList(), groups, contactIds,
            contactIds + cleaningUp + circleKeyed, circleKeyed, Ledger(planDao.planLedger()),
            inFlightItems.filter { PlanPublication.isPlanKey(it.objectKey) }.mapTo(HashSet()) { Triple(it.recipient, it.objectKey, it.version) },
            Capacity(inFlightItems, liveness), liveness,
        )
        planPlans(run, effectiveGrants.filter { it.active && it.ownerId == self })
        return run.queued
    }

    /**
     * Klíče, ke kterým se běžný běh vrací kvůli evidenci: řádky čekající na opětovné odeslání a objekty odložené
     * kvůli limitu na příjemce. Odložených se bere jen tolik, kolik se příjemci právě vejde (od nejnovějších), aby se
     * při zaplněném limitu nepřepočítávala v každém běhu celá odložená historie.
     */
    private fun retryKeys(run: Run, unsettled: List<SentRow>): Set<String> {
        val keys = HashSet<String>()
        val deferredByRecipient = HashMap<String, MutableList<String>>()
        for (row in unsettled) {
            // Dlouho tichému příjemci se nic znovu nevytváří; jeho návrat změní otisk a porovná se vše.
            if (row.recipient !in run.reachable || run.liveness.isDormant(row.recipient)) continue
            val rejected = SentMarkers.parseRetryAfter(SentMarkers.withoutDeferral(row.contentHash))
            if (rejected != null && run.nowMs < rejected.first) continue
            if (SentMarkers.isDeferred(row.contentHash)) {
                deferredByRecipient.getOrPut(row.recipient) { mutableListOf() } += row.objectKey
            } else if (Triple(row.recipient, row.objectKey, row.version) !in run.inFlight && run.capacity.hasRoom(row.recipient)) {
                keys += row.objectKey
            }
        }
        for ((recipient, deferred) in deferredByRecipient) keys += deferred.sortedDescending().take(run.capacity.room(recipient))
        return keys
    }

    /** Objekt se kvůli limitu nezařadil: poznamená se do evidence u příjemce, aby se k němu plánovač vrátil. */
    private fun defer(run: Run, recipient: String, objectKey: String) {
        val pair = recipient to objectKey
        run.throttled += pair
        // U dlouho tichého příjemce se nic neodkládá: po jeho návratu se porovná vše.
        if (pair in run.parked || run.liveness.isDormant(recipient) || data.sharePlan() == null) return
        val row = data.inbox().sent(recipient, objectKey)
        val deferred = row?.copy(contentHash = SentMarkers.deferred(row.contentHash))
            ?: SentRow(recipient, objectKey, 0L, SentMarkers.DEFERRED_PREFIX)
        recordSent(recipient, objectKey, deferred.version, deferred.contentHash)
        run.parked[pair] = deferred
    }

    /** Prošel objekt [key] tímto během plánování? `null` = prošly všechny objekty toho druhu. */
    private fun wasPlanned(key: String, plannedDays: Set<String>?, plannedActivities: Set<String>?): Boolean = when {
        key.startsWith(DAILY) -> plannedDays?.contains(key) ?: true
        key.startsWith(ACTIVITY) -> plannedActivities?.contains(key) ?: true
        // Kopie plánů a odpovědi na návrhy se porovnávají v každém běhu celé.
        else -> true
    }

    /**
     * Odložené objekty, které tento běh porovnal a které už poslat nebylo potřeba (ani se znovu neodložily), se
     * vrátí do klidu; jinak by se k nim plánovač vracel napořád.
     */
    private fun settleParked(run: Run, wasPlanned: (String) -> Boolean) {
        val planDao = data.sharePlan() ?: return
        for ((pair, _) in run.parked) {
            val (recipient, objectKey) = pair
            if (pair in run.throttled || !wasPlanned(objectKey)) continue
            data.inTransaction {
                val row = data.inbox().sent(recipient, objectKey) ?: return@inTransaction
                when {
                    row.version <= 0L -> planDao.dropNeverSent(recipient, objectKey)
                    SentMarkers.isDeferred(row.contentHash) ->
                        recordSent(recipient, objectKey, row.version, SentMarkers.withoutDeferral(row.contentHash))
                }
            }
        }
    }

    /** Žádost protistraně, aby nám znovu poslala vše, co s námi sdílí ([onSnapshotRequest] na její straně). */
    private fun requestSnapshotFrom(self: String, contact: String, nowMs: Long) {
        val e = MessageBuilder(self).build(contact, Kinds.SNAPSHOT_REQUEST, SNAPSHOT_OBJECT_TYPE, SNAPSHOT_OBJECT_ID, nowMs, "{}", nowMs)
        outbox.enqueue(
            OutboxItem(
                e.envelope.eventId, contact, Kinds.SNAPSHOT_REQUEST, SNAPSHOT_OBJECT_TYPE, SNAPSHOT_OBJECT_ID, nowMs,
                null, Wire.encode(e), nowMs,
            ),
        )
    }

    /**
     * Příjemce žádá, abychom mu znovu poslali vše, co s ním sdílíme (přišel o svou kopii). Volá se uvnitř transakce
     * příjmu; jen označí evidenci, odeslání obstará další běh plánovače. Jednomu kontaktu se vyhoví nejvýš jednou za
     * [SNAPSHOT_MIN_INTERVAL_MS], aby opakované žádosti nevynutily opakované odesílání celé historie.
     *
     * @return `true`, pokud bylo žádosti vyhověno
     */
    fun onSnapshotRequest(recipient: String, nowMs: Long): Boolean {
        val served = settings.getRaw(SNAPSHOT_SERVED_KEY)?.let {
            runCatchingCancellable { json.decodeFromString(servedSerializer, it) }.getOrNull()
        }.orEmpty()
        val last = served[recipient]
        if (last != null && nowMs >= last && nowMs - last < SNAPSHOT_MIN_INTERVAL_MS) return false
        resetRecipient(recipient)
        settings.put(SNAPSHOT_SERVED_KEY, json.encodeToString(servedSerializer, served + (recipient to nowMs)))
        return true
    }

    // ---- Denní souhrny ----

    /** @param only klíče dní k porovnání, nebo `null` = všechny dny v okně a všechny, které podle evidence někdo drží */
    private fun planDays(run: Run, from: LocalDate, only: List<String>?) {
        val keys = only ?: (
            data.observations().datesWithData(from.toString(), run.today.toString()).map { DAILY + it } + run.ledger.keysWithHolders(DAILY)
            )
        // Řadíme od nejnovějších dní, aby dnešek a včerejšek měly vždy přednost před starší historií.
        // Jeden řádek poskytovatele s datem mimo ISO formát nesmí zastavit sdílení.
        val dates = keys.asSequence().map { it.removePrefix(DAILY) }.distinct()
            .mapNotNull { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
            .sortedDescending().toList()
        val recentCutoff = run.today.minusDays(1)
        for (chunk in dates.chunked(DAYS_PER_CHUNK)) {
            if (run.queueFull) return
            val plan = run.builder.plan(run.activeGrants, run.groups, chunk, observationsFor(run, chunk), run.ledger, run.nowMs, run.context)
            for (p in plan) {
                val date = LocalDate.parse(p.message.envelope.objectId)
                if (enqueue(run, p, historical = date.isBefore(recentCutoff)) == Enqueued.QUEUE_FULL) return
            }
        }
    }

    private fun observationsFor(run: Run, datesDescending: List<LocalDate>): List<MetricObservation> {
        if (run.activeGrants.isEmpty() || datesDescending.isEmpty()) return emptyList()
        val newest = datesDescending.first()
        val oldest = datesDescending.last()
        // Souvislý úsek jedním dotazem; řídké dny (jednotlivé změny) po jednom, aby se nečetla data mezi nimi.
        val rows = if (ChronoUnit.DAYS.between(oldest, newest) < 2L * datesDescending.size) {
            data.observations().forRange(oldest.toString(), newest.toString())
        } else {
            datesDescending.flatMap { data.observations().forDate(it.toString()) }
        }
        // Vlastníkův pohled na váhu se počítá pro každý den zvlášť, stejně jako při kontrole pokrytí po odvolání
        // grantu v ShareService: den má stejný obsah v úplném i přírůstkovém běhu a čte se jen jeho okolí.
        return rows.map { it.toDomain() }.groupBy { it.localDate }.flatMap { (date, dayRows) ->
            if (date == null) dayRows else ownerBodyView(dayRows, date, date)
        }
    }

    // ---- Aktivity ----

    /** @param only klíče aktivit k porovnání, nebo `null` = všechny aktivity v okně a všechny, které podle evidence někdo drží */
    private fun planActivities(run: Run, from: LocalDate, only: List<String>?) {
        val activityGrants = run.activeGrants.filter { g -> g.fields.any { it.category == Category.ACTIVITY } }
        val grantsByRecipient = sortedMapOf<String, MutableList<ShareGrant>>()
        for (g in activityGrants) {
            for (r in MembershipPolicy.effectiveRecipients(g, g.groupId?.let(run.groups::get))) {
                if (run.mayReceive(g, r)) grantsByRecipient.getOrPut(r) { mutableListOf() } += g
            }
        }
        val rows: List<Pair<String, ActivityRow?>> = if (only != null) {
            only.map { it.removePrefix(ACTIVITY) }.distinct().map { it to data.activities().get(it) }
        } else {
            val inWindow = if (grantsByRecipient.isEmpty()) emptyList() else {
                data.activities().since(from.atStartOfDay(run.zone).toInstant().toEpochMilli())
            }
            val known = inWindow.mapTo(HashSet()) { it.id }
            val heldOnly = run.ledger.keysWithHolders(ACTIVITY).map { it.removePrefix(ACTIVITY) }.filter { it !in known }
            inWindow.map { it.id to it } + heldOnly.map { it to data.activities().get(it) }
        }
        val recentCutoffMs = run.today.minusDays(2).atStartOfDay(run.zone).toInstant().toEpochMilli()
        for ((id, row) in rows.sortedByDescending { it.second?.startUtcMs ?: 0L }) {
            if (run.queueFull) return
            planActivity(run, id, row, grantsByRecipient, recentCutoffMs)
        }
    }

    private class ActivityContent(val payload: String, val grantId: String, val grantIds: List<String>) {
        val hash: String = Wire.sha256Hex(payload.toByteArray())
    }

    private fun planActivity(
        run: Run,
        id: String,
        row: ActivityRow?,
        grantsByRecipient: Map<String, List<ShareGrant>>,
        recentCutoffMs: Long,
    ) {
        val key = ACTIVITY + id
        // Dílčí úseky vícesportovní aktivity se samostatně nesdílejí; smazaná aktivita nemá být u nikoho.
        val shareable = row != null && !ImportService.isMultisportLegId(id)
        val act = if (!shareable) null else {
            runCatchingCancellable { json.decodeFromString(Activity.serializer(), row.json) }.getOrElse {
                PLog.w("Pulse4Sync") { "activity $id cannot be decoded; left as it is at the recipients" }
                return
            }.takeUnless(::isMultisportChildActivity)
        }
        val date = act?.let { TimeRules.localDate(it.startUtcMs, it.zoneId) }
        val candidates = ((if (act != null) grantsByRecipient.keys else emptySet()) + run.ledger.holders(key)).toSortedSet()
        if (candidates.isEmpty()) return
        // Trasa se čte a dekóduje nejvýš jednou, a jen když ji některý grant opravdu potřebuje.
        var track: List<TrackPoint>? = null
        val contents = HashMap<List<String>, ActivityContent?>()
        for (r in candidates) {
            val matching = if (act == null || date == null) emptyList() else {
                grantsByRecipient[r].orEmpty().filter { it.allowsProvider(act.provider) && it.scope.covers(date) }
            }
            val desired = if (act == null || matching.isEmpty()) null else contents.getOrPut(matching.map { it.id }) {
                // Slučování grantů aktivit per příjemce stejně jako u denních souhrnů (RE-6).
                val merged = mergeActivityGrantsForRecipient(matching)
                val points = if (needsTrack(merged)) {
                    track ?: (loadTrack(id) ?: return).also { track = it }
                } else {
                    emptyList()
                }
                ActivityProjector.project(merged, act, points, emptyList<LapIn>(), settings.privacyZones)?.let {
                    ActivityContent(json.encodeToString(ActivityProjection.serializer(), it), merged.id, matching.map { g -> g.id })
                }
            }
            if (desired == null && r !in run.reachable) continue
            val last = run.ledger.last(r, key)
            val inFlight = last != null && Triple(r, key, last.version) in run.inFlight
            val planned = when (val decision = LedgerReconciler.decide(desired?.hash, last, inFlight, run.nowMs, !run.liveness.isDormant(r))) {
                LedgerReconciler.Decision.Skip -> null
                is LedgerReconciler.Decision.Remove -> run.builder.removal(r, "activity", id, decision.version, run.nowMs)
                is LedgerReconciler.Decision.Upsert -> desired?.let {
                    PlannedSend(
                        MessageBuilder(run.self).build(r, Kinds.PROJECTION_UPSERT, "activity", id, decision.version, it.payload, run.nowMs, grantRef = it.grantId),
                        it.grantId, key, it.hash, it.grantIds,
                    )
                }
            } ?: continue
            val historical = (act?.startUtcMs ?: 0L) < recentCutoffMs
            if (enqueue(run, planned, historical) == Enqueued.QUEUE_FULL) return
        }
    }

    private fun needsTrack(grant: ShareGrant): Boolean =
        grant.allows(Field.ACT_ROUTE) || grant.allows(Field.ACT_FULL_RECORD) || grant.allows(Field.ACT_CHARTS)

    /** Trasa aktivity; `null`, když uložený záznam nejde přečíst (aktivita se pak v tomto běhu nemění). */
    private fun loadTrack(activityId: String): List<TrackPoint>? {
        val stored = data.activities().track(activityId) ?: return emptyList()
        return runCatchingCancellable { json.decodeFromString(trackSerializer, stored.json) }.getOrElse {
            PLog.w("Pulse4Sync") { "track of activity $activityId cannot be decoded; left as it is at the recipients" }
            null
        }
    }

    // ---- Sdílené tréninkové plány (A-02) ----

    private fun planPlans(run: Run, grants: List<ShareGrant>) {
        val store = data.planStore()
        if (store == null || run.queueFull) return
        tidyProposals(run, store, grants)
        val ctx = PlanPublisher.Context(
            self = run.self,
            nowMs = run.nowMs,
            ledger = run.ledger,
            heldPlanKeys = run.ledger.keysWithHolders(PlanPublication.PLAN_KEY_PREFIX),
            inFlight = { r, key, version -> Triple(r, key, version) in run.inFlight },
            canSendTo = { it in run.reachable },
            mayReceiveGrant = run::mayReceive,
            mayReceiveAnswer = run::mayReceiveAnswer,
            mayResendLost = { !run.liveness.isDormant(it) },
        )
        val recipientsOf = { g: ShareGrant -> MembershipPolicy.effectiveRecipients(g, g.groupId?.let(run.groups::get)) }
        for (p in PlanPublisher.plan(store, grants, recipientsOf, ctx)) {
            if (enqueue(run, p, historical = false) == Enqueued.QUEUE_FULL) return
        }
    }

    /**
     * Úklid návrhů k vlastním plánům před tím, než se z nich odvodí odpovědi (šestý audit, nálezy 22 a 23): čekající
     * návrh autora, který už plán měnit nesmí (odvolané sdílení, odebrání z kruhu, smazaný kontakt), se zamítne a autor
     * dostane odpověď; vyřízené návrhy po době uchování se smažou i s evidencí odeslaných odpovědí. Právo se bere ze
     * stejných grantů a příjemců, podle kterých se posílají kopie plánu. Čtení a zápis jsou v jedné transakci, aby se
     * úklid nepotkal s rozhodnutím vlastníka na obrazovce.
     */
    private fun tidyProposals(run: Run, store: PlanStore, grants: List<ShareGrant>) {
        val service = PlanService(store)
        for (planId in store.planIds()) {
            data.inTransaction {
                val viewers = PlanPublication.viewers(planId, grants) { g ->
                    MembershipPolicy.effectiveRecipients(g, g.groupId?.let(run.groups::get)).filterTo(HashSet()) { run.mayReceive(g, it) }
                }
                val done = service.upkeep(planId, run.self, run.nowMs) { viewers[it]?.right }
                val answered = done.deleted.map(PlanPublication::decisionKey)
                answered.chunked(SQL_IN_CHUNK).forEach { data.sharePlan()?.forgetKeys(it) }
            }
        }
    }

    /**
     * Vezme zpět vše, co u příjemce [recipient], který přestává být kontaktem, podle evidence odeslaného může být:
     * sdílené dny, aktivity a kopie plánů, ať je dostal kterýmkoli sdílením. Odvolání sdílení jen pro něj o odebrání
     * požádá samo, ale jen u objektů, které v té chvíli nekryje jiné sdílení; sdílení s více lidmi se při odebrání
     * kontaktu jen zúží a kruh, který nespravujeme, se nemění vůbec. Odebranému kontaktu navíc plánovač nic nového
     * nevytváří, takže by mu bez toho kopie zůstaly napořád.
     *
     * Rozhoduje stejné pravidlo jako v běžném běhu ([LedgerReconciler], příjemce nemá mít nic): odebrání, které už je
     * na cestě nebo je potvrzené, se neopakuje, takže opakované volání nic nepřidá. Volá se pod zámkem plánovače před
     * smazáním kontaktu, dokud mu ještě jde něco poslat. Žádost a řádek evidence se zapisují společně; dlouhá historie
     * (tisíce objektů) jde po částech, aby jedna transakce na tu dobu nezastavila ostatní zápisy. Vrací počet žádostí.
     */
    fun retractFrom(self: String, recipient: String, nowMs: Long): Int {
        val planDao = data.sharePlan() ?: return 0
        val inFlight = outbox.inFlight().filter { it.recipient == recipient }.mapTo(HashSet()) { it.objectKey to it.version }
        val builder = ShareBuilder(self)
        val stored = if (outbox.tracksPeerOutcomes) SentMarkers.pending(SentMarkers.REMOVED) else SentMarkers.REMOVED
        fun removal(row: SentRow): OutboxItem? {
            val last = SentMarkers.decode(row.version, row.contentHash)
            val decision = LedgerReconciler.decide(null, last, (row.objectKey to last.version) in inFlight, nowMs)
            if (decision !is LedgerReconciler.Decision.Remove) return null
            val removal = builder.removal(recipient, row.objectKey.substringBefore('/'), row.objectKey.substringAfter('/'), decision.version, nowMs)
            val e = removal.message.envelope
            return OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(removal.message), nowMs)
        }
        return planDao.copiesOf(recipient).chunked(RETRACT_CHUNK).sumOf { rows ->
            val items = rows.mapNotNull(::removal)
            // Fronta se v transakci zamyká jednou pro celou část ([OutboxManager.enqueueAll]), evidence se zapisuje až
            // po ní: uprostřed transakce se o zámek fronty už nežádá, takže ji nezablokuje vlákno, které pod tím zámkem
            // čeká na zápis do databáze.
            if (items.isEmpty()) return@sumOf 0
            data.inTransaction {
                val queued = items.zip(outbox.enqueueAll(items)).filter { it.second is EnqueueResult.Queued }.map { it.first }
                queued.forEach { recordSent(recipient, it.objectKey, it.objectVersion, stored) }
                queued.size
            }
        }
    }

    // ---- Zařazení a evidence ----

    private fun enqueue(run: Run, p: PlannedSend, historical: Boolean): Enqueued {
        val e = p.message.envelope
        // Odebrání limitům nepodléhá: je malé a je to právě ono, co má odejít vždy.
        if (!p.isRemoval && !run.capacity.allows(e.recipient, historical)) {
            defer(run, e.recipient, p.objectKey)
            return Enqueued.THROTTLED
        }
        val grantId = p.grantId.takeIf { it.isNotEmpty() }
        val refs = p.grantIds.ifEmpty { listOfNotNull(grantId) }
        val item = OutboxItem(
            e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion,
            grantId, Wire.encode(p.message), run.nowMs, grantRefs = refs,
        )
        // Položka fronty a řádek evidence se zapisují společně: buď obojí, nebo nic.
        val stored = if (outbox.tracksPeerOutcomes) SentMarkers.pending(p.contentHash) else p.contentHash
        val result = data.inTransaction {
            outbox.enqueue(item).also {
                if (it is EnqueueResult.Queued) recordSent(e.recipient, p.objectKey, e.objectVersion, stored)
            }
        }
        return when (result) {
            is EnqueueResult.Queued -> {
                run.ledger.put(e.recipient, p.objectKey, SentMarkers.decode(e.objectVersion, stored))
                run.parked -= e.recipient to p.objectKey
                refs.forEach { recordDeliveredKey(it, e.recipient, p.objectKey) }
                if (!p.isRemoval) run.capacity.take(e.recipient)
                run.queued++
                Enqueued.QUEUED
            }
            // Zpráva větší než limit události se nepošle nikdy; plná fronta ukončí běh.
            EnqueueResult.OverQuota -> if (item.sizeBytes > maxEventBytes) Enqueued.DROPPED else {
                run.queueFull = true
                Enqueued.QUEUE_FULL
            }
        }
    }

    /** Řádek evidence se označí k opětovnému odeslání; verze zůstává, takže další zpráva dostane vyšší. */
    private fun markForResend(recipient: String, objectKey: String, marker: String) {
        val row = data.inbox().sent(recipient, objectKey) ?: return
        data.inbox().putSent(row.copy(contentHash = marker))
    }

    /**
     * Příjemce o svou kopii mohl přijít (odebral si nás a spároval se znovu, nebo o to sám požádal): vše, co u něj
     * podle evidence může být, se při příštím běhu porovná a pošle znovu.
     */
    fun resetRecipient(recipient: String): Int {
        val planDao = data.sharePlan()
        if (planDao != null) return planDao.markRecipient(recipient, SentMarkers.RESET)
        val removed = setOf(SentMarkers.REMOVED, SentMarkers.pending(SentMarkers.REMOVED))
        val rows = data.inbox().allSentNow().filter { it.recipient == recipient && isShared(it.objectKey) && it.contentHash !in removed }
        rows.forEach { data.inbox().putSent(it.copy(contentHash = SentMarkers.RESET)) }
        return rows.size
    }

    /** Příští běh porovná vše znovu (např. po změně nastavení, které mění obsah sdílených hodnot). */
    fun requestFullPlan() {
        val state = loadState() ?: return
        saveState(state.copy(fingerprint = ""))
    }

    // ---- Příjemci, kteří se neozývají ----

    private fun updateLiveness(inFlight: List<InFlight>, nowMs: Long): Liveness {
        val before = loadSilence()
        val waiting = inFlight.mapTo(HashSet()) { it.recipient }
        // Ticho příjemce se začíná měřit, až když něco opravdu opustilo telefon; fronta, která čeká na naše vlastní
        // připojení, o příjemci nic neříká.
        val leftPhone = inFlight.filter { it.state == DeliveryState.HANDED_TO_TRANSPORT || it.state == DeliveryState.STORED_IN_PROPAGATION }
            .mapTo(HashSet()) { it.recipient }
        val lastHeard = (leftPhone + before.keys).associateWith { data.inbox().lastReceived(it) ?: 0L }
        val after = HashMap<String, RecipientSilence>()
        for (recipient in leftPhone + before.keys) {
            val entry = before[recipient] ?: RecipientSilence(sinceMs = nowMs)
            val silentSince = maxOf(entry.sinceMs, lastHeard[recipient] ?: 0L)
            val dormant = nowMs - silentSince >= DORMANT_AFTER_MS
            // Dokud něco čeká, ticho se měří dál. Když už nic nečeká, zůstává záznam jen u dlouho tichého příjemce
            // (aby se pro něj znovu nezačalo vytvářet vše), dokud se neozve.
            if (recipient in waiting || dormant) after[recipient] = entry
        }
        if (after != before) settings.put(SILENCE_KEY, json.encodeToString(silenceSerializer, after))
        return Liveness(after, lastHeard, nowMs)
    }

    /** Příjemci, kteří se neozvali aspoň [DORMANT_AFTER_MS]; pro ně plánovač přestal vytvářet nové zprávy. */
    fun silentRecipients(nowMs: Long): List<SilentRecipient> {
        val silence = loadSilence()
        if (silence.isEmpty()) return emptyList()
        val open = outbox.inFlight().groupingBy { it.recipient }.eachCount()
        return silence.mapNotNull { (recipient, entry) ->
            val since = maxOf(entry.sinceMs, data.inbox().lastReceived(recipient) ?: 0L)
            if (nowMs - since < DORMANT_AFTER_MS || nowMs < entry.snoozedUntilMs) return@mapNotNull null
            SilentRecipient(recipient, since, open[recipient] ?: 0, paused = true)
        }.sortedBy { it.silentSinceMs }
    }

    /** „Zkusit znovu“: příjemce se od teď znovu bere jako dosažitelný a vše, co mu chybí, se vytvoří. */
    fun retrySilentRecipient(recipient: String, nowMs: Long) {
        val silence = loadSilence().toMutableMap()
        silence[recipient] = RecipientSilence(sinceMs = nowMs)
        settings.put(SILENCE_KEY, json.encodeToString(silenceSerializer, silence))
    }

    /** „Čekat dál“: příjemce zůstává pozastavený a po [SNOOZE_MS] se na něj zeptáme znovu. */
    fun keepWaitingFor(recipient: String, nowMs: Long) {
        val silence = loadSilence().toMutableMap()
        val entry = silence[recipient] ?: return
        silence[recipient] = entry.copy(snoozedUntilMs = nowMs + SNOOZE_MS)
        settings.put(SILENCE_KEY, json.encodeToString(silenceSerializer, silence))
    }

    // ---- Stav mezi běhy ----

    private fun fingerprint(
        grants: List<ShareGrant>,
        recipientsByGrant: Map<ShareGrant, Set<String>>,
        reachable: Set<String>,
        liveness: Liveness,
    ): String {
        val text = buildString {
            append(LOGIC_VERSION).append('\n').append(settings.zoneId).append('\n')
            append(json.encodeToString(ListSerializer(app.pulse4.sharing.PrivacyZone.serializer()), settings.privacyZones)).append('\n')
            for (g in grants) {
                append(json.encodeToString(ShareGrant.serializer(), g)).append('|')
                append(recipientsByGrant.getValue(g).joinToString(",")).append('\n')
            }
            append(reachable.sorted().joinToString(",")).append('\n')
            // Návrat dlouho tichého příjemce = porovnat vše, co mu mezitím nevzniklo.
            append(reachable.filter { liveness.isDormant(it) }.sorted().joinToString(",")).append('\n')
            // Vlastník změnil, která vážení počítá za svá: dny se stejnými řádky mají jiný obsah.
            append(ownerBodyViewVersion())
        }
        return Wire.sha256Hex(text.toByteArray())
    }

    private fun loadState(): SharePlannerState? = settings.getRaw(STATE_KEY)?.let {
        runCatchingCancellable { json.decodeFromString(SharePlannerState.serializer(), it) }.getOrNull()
    }

    private fun saveState(state: SharePlannerState) {
        val encoded = json.encodeToString(SharePlannerState.serializer(), state)
        if (settings.getRaw(STATE_KEY) != encoded) settings.put(STATE_KEY, encoded)
    }

    private fun loadSilence(): Map<String, RecipientSilence> = settings.getRaw(SILENCE_KEY)?.let {
        runCatchingCancellable { json.decodeFromString(silenceSerializer, it) }.getOrNull()
    }.orEmpty()

    private val silenceSerializer = MapSerializer(String.serializer(), RecipientSilence.serializer())
    private val servedSerializer = MapSerializer(String.serializer(), Long.serializer())

    private fun isShared(objectKey: String): Boolean =
        objectKey.startsWith(DAILY) || objectKey.startsWith(ACTIVITY) || PlanPublication.isPlanKey(objectKey)

    companion object {
        const val STATE_KEY = "share.planner.state"
        const val SILENCE_KEY = "share.recipientSilence"
        const val SNAPSHOT_SERVED_KEY = "share.snapshotServed"

        /** `objectType` a `objectId` žádosti `snapshot.request` o sdílené dny a aktivity (váha od rodiče má `own_weight`). */
        const val SNAPSHOT_OBJECT_TYPE = "projections"
        const val SNAPSHOT_OBJECT_ID = "all"
        const val SNAPSHOT_MIN_INTERVAL_MS: Long = 6L * 3600 * 1000

        /**
         * Zvyšte při změně toho, jak se z dat skládá sdílený obsah: další běh pak porovná vše.
         *
         * 2: váha a složení těla jdou přes vlastníkův pohled, projekce aktivity nese nejlepší úseky a GAP,
         *    Body Battery se sdílí jako denní maximum.
         */
        private const val LOGIC_VERSION = 2

        const val MAX_PENDING_PER_RECIPIENT = 25
        private const val DEFAULT_WINDOW_DAYS = 60L
        private const val DAYS_PER_CHUNK = 31
        private const val SQL_IN_CHUNK = 500

        /** Tolik žádostí o odebrání pro odebraný kontakt se zařadí v jedné transakci ([retractFrom]). */
        private const val RETRACT_CHUNK = 200
        private const val DAILY = "daily/"
        private const val ACTIVITY = "activity/"

        /** Jednou denně se denní souhrny porovnají všechny, i kdyby evidence změn něco nezachytila. */
        const val DAILY_REFRESH_MS: Long = 24L * 3600 * 1000

        /** Po třech dnech ticha se do limitu na příjemce počítají i zprávy, které už leží na uzlu. */
        const val QUIET_AFTER_MS: Long = 3L * 24 * 3600 * 1000

        /** Po čtrnácti dnech ticha se pro příjemce nové zprávy nevytvářejí a aplikace se zeptá uživatele. */
        const val DORMANT_AFTER_MS: Long = 14L * 24 * 3600 * 1000

        const val SNOOZE_MS: Long = 30L * 24 * 3600 * 1000
    }
}

/**
 * Doplní obsluhu žádosti `snapshot.request` o sdílené dny a aktivity (posílá ji protistrana po novém spárování).
 * Žádosti jiného typu (váha od rodiče) zůstávají u původní obsluhy. Starší verze aplikace žádost o sdílená data
 * odmítne jako neplatnou; odesílatel ji pak už neopakuje.
 */
internal fun Map<String, KindHandler>.withProjectionSnapshotRequests(share: ShareService): Map<String, KindHandler> {
    val other = this[Kinds.SNAPSHOT_REQUEST]
    return this + (
        Kinds.SNAPSHOT_REQUEST to KindHandler { env, payload, store, nowMs ->
            if (env.objectType == SharePlanner.SNAPSHOT_OBJECT_TYPE) {
                share.onProjectionSnapshotRequest(env.author, nowMs)
                HandlerResult.Applied
            } else {
                other?.handle(env, payload, store, nowMs) ?: HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            }
        }
        )
}
