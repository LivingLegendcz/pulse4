package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.DbMaintenance
import app.pulse4.android.data.OwnPresence
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.android.di.IdentityTransfer
import app.pulse4.domain.PLog
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.KindHandler
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Receiver
import app.pulse4.sync.RejectReason
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import app.pulse4.sync.WireMessage

/** Výsledek předání jednomu kontaktu přes Bluetooth; [delivered] = potvrzeno aplikací příjemce. */
data class NearbyExchangeStats(
    val sent: Int = 0,
    val delivered: Int = 0,
    val received: Int = 0,
    val rejected: Int = 0,
    val pending: Int = 0,
    /** Obě strany si předaly vše, co měly; `false` = spojení skončilo dřív. */
    val completed: Boolean = false,
)

data class PumpStats(val sent: Int, val received: Int, val rejected: Int, val pendingInFlight: Int)

/**
 * Spojení outboxu, příjmu a Reticula. Běží v okně, které přidělí systém (WorkManager) nebo uživatel (popředí);
 * gateway sama telefon neprobudí. Stavy doručení hlásí jen to, co lze doložit:
 *  - HANDED: předáno transportu (Wi-Fi / TCP zápis / deposit před PROOF; stále ne potvrzení),
 *  - STORED: uloženo v propagation uzlu (potvrzeno RNS PROOF paketem),
 *  - ACKED: teprve aplikační ACK od příjemcovy aplikace (viz [OutboxManager.onAck]).
 */
class ReticulumTransport(
    private val bridge: ReticulumBridge,
    private val settings: Settings,
    private val db: AppDatabase,
    private val outbox: OutboxManager,
    /** Runs at the start of every [pump] (e.g. consent expiry sweep). Failures never break the pump. */
    private val beforePump: () -> Unit = {},
    /** Po navázání spojení se servery, před odesíláním fronty. */
    private val afterConnect: () -> Unit = {},
    /**
     * H2-01: the bridge could read the message (it knows the sender's key) but the receiver refused it because the
     * sender is not a contact; gets the authenticated sender and the message (a contact hello becomes a pairing request).
     */
    private val onNotAContact: (source: String, content: String) -> Unit = { _, _ -> },
    /**
     * Runs after a received message committed (e.g. completing guardian revocations queued by handlers) and after one
     * from a known sender was refused, with its transaction rolled back.
     */
    private val afterReceive: (Outcome) -> Unit = {},
    /** Review G-01: the identity was handed over to another phone (or waits for a takeover): no sending, no receiving. */
    private val suspended: () -> Boolean = { false },
    private val extraHandlers: () -> Map<String, KindHandler>,
) {
    private var receiver: Receiver? = null
    /** Chrání jen odesílací fázi pumpu; příjmové okno běží bez zámku, aby „Synchronizovat teď“ nečekalo až 45 s. */
    private val pumpLock = Any()
    private val syncInboxLock = Any()
    private val inFlightWaitMs = 15_000L
    /** Posluchači výsledků příjmu aktivních pumpů; každý pump má vlastní počítadla (souběžné pumpy se nepřepisují). */
    private val pumpListeners = java.util.concurrent.CopyOnWriteArrayList<(String, Outcome) -> Unit>()
    @Volatile
    var forceGateway: Boolean = false

    /** Obsluhy příjemce; z jejich klíčů se odvozují schopnosti, které aplikace oznamuje kontaktům (I-09). */
    private val handlers: Map<String, KindHandler> by lazy {
        BuiltInHandlers.all() + extraHandlers() + (Kinds.CAPABILITIES to capabilities.handler())
    }

    /** I-09: výměna podporovaných druhů zpráv s kontakty. */
    internal val capabilities = PeerCapabilityExchange(settings, db, outbox) { handlers.keys }

    @Synchronized
    private fun receiver(selfId: String): Receiver = receiver ?: Receiver(
        selfId = selfId,
        store = RoomReceiverStore(db),
        handlers = handlers,
        ackSink = AckSink { from, ack ->
            outbox.onAck(from, ack).also { handled ->
                if (handled) {
                    bridge.purgeDepositCache(ack.refEventId, from)
                    runCatchingCancellable { capabilities.onAck(from, ack) }
                }
            }
        },
        builder = MessageBuilder(selfId),
    ).also { receiver = it }

    /** Šestý audit (36): veřejný klíč -> identita všeho, co tento transport v bridgi zaregistroval a ještě tam chce. */
    private val registeredKeys = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Klíče, které má bridge znát: kontakty, odebrané kontakty, po kterých se ještě uklízí (klíč se drží, dokud
     * neodejdou žádosti o odebrání dat), a členové kruhů, jejichž klíč předal správce (review H2-V01; jen provoz
     * kruhu, viz Receiver). `null`, když se některý seznam nepodařilo přečíst.
     */
    private fun wantedKeys(): Set<String>? = runCatchingCancellable {
        val keys = LinkedHashSet<String>()
        db.contacts().allNow().mapTo(keys) { it.publicKeyB64 }
        app.pulse4.android.data.PendingContactRemovals.decode(settings.getRaw(app.pulse4.android.data.PendingContactRemovals.KEY))
            .mapTo(keys) { it.publicKeyB64 }
        app.pulse4.android.data.CircleMemberKeys.decode(settings.getRaw(app.pulse4.android.data.CircleMemberKeys.KEY))
            .mapTo(keys) { it.publicKeyB64 }
        keys
    }.getOrNull()

    internal fun ensureContactsRegistered() {
        for (key in wantedKeys().orEmpty()) {
            runCatchingCancellable { registeredKeys[key] = bridge.addContact(key) }
        }
        // Šestý audit (36): seznamy se četly před registrací. Kontakt smazaný mezitím (jeho klíč už z bridge zmizel)
        // by se tu zaregistroval znovu a nic by ho už neodebralo: dál by se dal na Wi-Fi poznat a dostával by
        // potvrzení doručení. Proto se seznamy přečtou ještě jednou a co už v nich není, se z bridge odebere.
        // Když se čtení nepovede, neodebírá se nic (odebrání zahazuje i ratchety protistrany).
        val wanted = wantedKeys() ?: return
        val wantedIdentities = wanted.mapNotNullTo(HashSet()) { registeredKeys[it] }
        for ((key, identity) in registeredKeys.entries.toList()) {
            if (key in wanted) continue
            registeredKeys.remove(key)
            if (identity !in wantedIdentities) runCatchingCancellable { bridge.removeContact(identity) }
        }
    }

    /** Okamžité zpracování příchozí události (z lokální Wi-Fi nebo Reticulum TCP brány). */
    fun processEvent(ev: BridgeEvent): Outcome? = processEventInternal(ev, deferredAcks = null)

    private fun processEventInternal(ev: BridgeEvent, deferredAcks: MutableList<WireMessage>?): Outcome? {
        when (ev) {
            is BridgeEvent.Delivery -> {
                // R4-8: REJECTED_BY_NODE / TOO_LARGE = trvalé selhání (FAILED_PERMANENT), ne nekonečné opakování.
                outbox.onTransportResult(ev.eventId, TransportResult.fromBridge(ev.state, ev.reason), System.currentTimeMillis())
                return null
            }

            is BridgeEvent.Message -> {
                if (isSuspended()) {
                    // Bez ACK: odesílatel to zkusí znovu a zprávu dostane telefon, který identitu používá.
                    PLog.w("Pulse4Sync") { "Message from ${ev.source} dropped: identity handed over" }
                    return null
                }
                ensureContactsRegistered()
                val info = bridge.ensureStarted()
                val rx = receiver(info.deliveryHash)
                val usePropagation = bridge.hasAnyMailbox()
                PLog.i("Pulse4Sync") { "INCOMING MESSAGE from ${ev.source}, validated=${ev.validated}, len=${ev.content.length}" }
                if (!ev.validated) {
                    PLog.w("Pulse4Sync") { "REJECTED: ev.validated is false!" }
                    return null
                }
                val outcome = rx.receive(ev.source, ev.content.toByteArray(Charsets.UTF_8), System.currentTimeMillis())
                // Also after a refusal that is answered (the sender is somebody this phone talks to): a handler that
                // refuses can only note what has to be sent, because its transaction is rolled back (eighth audit (7):
                // the end of a family link the other phone still counts on).
                if (outcome is Outcome.Applied || (outcome is Outcome.Rejected && outcome.ack != null)) {
                    runCatchingCancellable { afterReceive(outcome) }
                }
                // Review H2-V01: an admin's update may have passed on keys of members; they are usable right away.
                if (outcome is Outcome.Applied || outcome is Outcome.Stale) ensureContactsRegistered()
                PLog.i("Pulse4Sync") { "OUTCOME: $outcome" }
                for (listener in pumpListeners) runCatchingCancellable { listener(ev.source, outcome) }
                if ((outcome as? Outcome.Rejected)?.reason == RejectReason.UNKNOWN_CONTACT) {
                    runCatchingCancellable { onNotAContact(ev.source, ev.content) }
                }
                // ACK až po commitu transakce; ztracené ACK vyvolá opakování, které se znovu potvrdí.
                // Review G-01: po předání identity se nepotvrzuje nic, co zpracování ještě stihlo (dostane to nový telefon).
                outcome.ack?.takeUnless { isSuspended() }?.let { ack ->
                    if (deferredAcks != null) {
                        deferredAcks.add(ack)
                    } else {
                        runCatchingCancellable {
                            bridge.send(ack.envelope.recipient, Wire.encode(ack).toString(Charsets.UTF_8), usePropagation, ack.envelope.eventId)
                        }
                    }
                }
                return outcome
            }
        }
    }

    /**
     * Předá transportu jednu položku ze snímku [OutboxManager.due]; vrací, zda odešla. Mezi pořízením snímku a
     * odesláním ji mohlo zrušit odvolání sdílení nebo odebrání kontaktu či člena kruhu (na `pumpLock` nečekají), nebo
     * její sdílení odvolala právě přijatá zpráva zástupce a položky teprve čekají na dokončení odvolání. Taková
     * položka už telefon neopustí (audit 2026-12 (11); dřív se odeslala a přehled odvolání ji vedl jako zrušenou).
     */
    internal fun handOver(item: OutboxItem, nowMs: Long, usePropagation: Boolean): Boolean {
        // Pokus se označí před odesláním, aby asynchronní Delivery event nepřepsal backoff.
        val admitted = !heldAfterRecovery(item) && !grantRevoked(item) && outbox.markAttempt(item.eventId, nowMs, inFlightWaitMs)
        if (admitted) {
            bridge.send(item.recipient, item.wire.toString(Charsets.UTF_8), propagated = usePropagation, eventId = item.eventId, forceGateway = forceGateway)
        }
        return admitted
    }

    /**
     * Je některé sdílení, na které se položka odkazuje, odvolané? Když to nejde zjistit, položka tentokrát neodejde.
     *
     * Audit 2026-12-23 (10, finding 31): also when the recipient is no longer among the grant's effective recipients
     * (a narrowing in place or a removal from the circle that a running share plan did not see yet). Such an item waits
     * here until [app.pulse4.android.di.RecipientRecheck] cancels it under the plan lock. A removal request still goes.
     */
    /** Shared data waits while sharing restored from a recovery backup is unconfirmed; removals and control go on. */
    private fun heldAfterRecovery(item: OutboxItem): Boolean =
        item.kind in Kinds.supersedable && IdentityTransfer.sharingHeld(settings::getRaw)

    private fun grantRevoked(item: OutboxItem): Boolean =
        item.effectiveGrantRefs.any { id ->
            runCatchingCancellable {
                val row = db.grants().get(id) ?: return@runCatchingCancellable false
                row.revoked || (item.kind != Kinds.PROJECTION_REMOVE && !stillRecipient(item.recipient, row.json))
            }.getOrDefault(true)
        }

    /** An unreadable grant or circle does not hold the item back: that is what the revoked flag is for. */
    private fun stillRecipient(recipient: String, grantJson: String): Boolean {
        val grant = runCatchingCancellable { Wire.json.decodeFromString(ShareGrant.serializer(), grantJson) }.getOrNull()
            ?: return true
        val group = grant.groupId?.let { gid ->
            val row = db.grants().group(gid) ?: return false
            runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), row.json) }.getOrNull() ?: return true
        }
        return recipient in MembershipPolicy.effectiveRecipients(grant, group)
    }

    /**
     * Evidence používání sítě mostu: po dobu pumpy se síť nezastaví, po ní (bez dalšího uživatele) se po krátké
     * lhůtě zastaví. `null` v testech = most běží, dokud ho nikdo nezastaví.
     */
    @Volatile
    var networkUsage: BridgeNetworkUsage? = null

    /**
     * Jedno okno synchronizace: odeslat splatné, vyzvednout schránku, zpracovat události až do [windowMs].
     * Nikdy nemaže vlastní archiv; nepotvrzené položky zůstávají v outboxu.
     */
    fun pump(
        nowMs: Long,
        windowMs: Long,
        onApplied: () -> Unit = {},
        /** Kooperativní zrušení (např. `CoroutineWorker.isStopped`): příjmové okno skončí do ~0,5 s. */
        isCancelled: () -> Boolean = { false },
    ): PumpStats {
        if (isSuspended()) return PumpStats(sent = 0, received = 0, rejected = 0, pendingInFlight = 0)
        val usage = networkUsage ?: return pumpInternal(nowMs, windowMs, onApplied, isCancelled)
        return usage.use { pumpInternal(nowMs, windowMs, onApplied, isCancelled) }
    }

    /** The day whose note of [OwnPresence] this transport has written; after a restart it writes that day's once more. */
    @Volatile
    private var thereNotedDay = Long.MIN_VALUE

    /**
     * Tenth audit, follow-up: notes that this phone is there ([OwnPresence]) when this exchange reached its server
     * or a phone nearby. A phone that is on but reaches nobody is away: no claim on a circle reaches it, and
     * nobody hears its answer.
     */
    private fun noteThere(localPeers: Set<String>, nowMs: Long) {
        val day = OwnPresence.dayOf(nowMs)
        if (day == thereNotedDay || !(bridge.isAnyServerOnline || localPeers.isNotEmpty())) return
        runCatchingCancellable { OwnPresence.note(db, nowMs) }.onSuccess { thereNotedDay = day }
    }

    private fun pumpInternal(
        nowMs: Long,
        windowMs: Long,
        onApplied: () -> Unit,
        isCancelled: () -> Boolean,
    ): PumpStats {
        runCatchingCancellable { beforePump() }
        val info = bridge.ensureStarted()
        val usePropagation = bridge.hasAnyMailbox()
        ensureContactsRegistered()
        // I-09: vlastní schopnosti kontaktům, které je ještě nemají; zprávy, jejichž druh příjemce nezná, se neposílají.
        runCatchingCancellable { capabilities.advertise(info.deliveryHash, nowMs) }
        runCatchingCancellable { capabilities.parkUnsupported(nowMs) }
        // C-V02, C-05: počkat na rozdělané spojení s uzlem a prověřit spojení, po kterém dlouho nic nepřišlo.
        runCatchingCancellable { bridge.awaitGatewayReady(minOf(windowMs / 2, GATEWAY_READY_WAIT_MS), isCancelled) }
        runCatchingCancellable { afterConnect() }
        val preLocalPeers = if (forceGateway) emptySet() else bridge.localPeerHashes()
        val preDue = outbox.due(nowMs, localPeers = preLocalPeers)
        // C-V04: jen místní Wi-Fi a příjemce bez známé adresy -> spustit další kolo hledání.
        runCatchingCancellable { bridge.discoverLocalPeersFor(preDue.mapTo(LinkedHashSet()) { it.recipient }) }
        // Přímé linky ke všem příjemcům mimo Wi-Fi se začnou navazovat hned a souběžně (bez čekání, mimo pumpLock).
        runCatchingCancellable { bridge.warmUpDirectLinks(preDue.mapTo(LinkedHashSet()) { it.recipient } - preLocalPeers) }
        if (usePropagation) {
            // NEW-5: Run stamp PoW outside pumpLock so incoming message processing is not blocked
            for (item in preDue) {
                // C-V05: zrušený běh (worker zastaven) už další stampy nepočítá.
                if (isCancelled()) break
                if (item.recipient !in preLocalPeers) {
                    runCatchingCancellable {
                        bridge.preparePropagationDeposit(item.recipient, item.wire.toString(Charsets.UTF_8), item.eventId)
                    }
                }
            }
        }
        val deferredAcks = java.util.Collections.synchronizedList(mutableListOf<WireMessage>())
        val received = java.util.concurrent.atomic.AtomicInteger()
        val rejected = java.util.concurrent.atomic.AtomicInteger()
        val sendPhase = synchronized(pumpLock) {
            var sent = 0

            // NEW-7: Vyčisti .lxd cache pro zrušené / nahrazené / potvrzené položky ještě před purge (jen klíče, bez BLOBů).
            runCatchingCancellable {
                val files = bridge.depositCacheFiles()
                for (row in db.outbox().terminalKeys()) {
                    bridge.purgeDepositCache(row.eventId, row.recipient, files)
                }
            }

            // Průběžně vyčisti staré nahrazené / zrušené položky (24 h) a potvrzené / trvale neúspěšné (7 dní).
            runCatchingCancellable { db.outbox().purge(nowMs - 24L * 3600L * 1000L) }
            runCatchingCancellable { db.outbox().purgeFinished(nowMs - FINISHED_RETENTION_MS) }
            runCatchingCancellable { db.outbox().purgeParked(nowMs - OutboxManager.PEER_UPGRADE_WAIT_MS) }
            // Záznamy přijetí, tombstony, surové odpovědi a staré soft-smazané řádky: nejvýš jednou denně.
            DbMaintenance.runIfDue(db, nowMs)

            // Ujisti se, že všechny známé kontakty z databáze jsou zaregistrovány v RNS/LXMF směrovací tabulce
            ensureContactsRegistered()

            val localPeers = if (forceGateway) emptySet() else bridge.localPeerHashes()
            val unreachableRecipients = HashSet<String>()
            val probedRecipients = HashMap<String, RecipientProbe>()
            for (item in outbox.due(nowMs, localPeers = localPeers)) {
                if (isCancelled()) break
                if (item.recipient in unreachableRecipients) continue
                val probe = probedRecipients.getOrPut(item.recipient) {
                    bridge.probeRecipientDetailed(item.recipient, usePropagation)
                }
                if (!probe.reachable) {
                    unreachableRecipients += item.recipient
                    // Příjemce, který jen není online (bez schránky), se neodkládá: fronta se zkusí, jakmile se ozve.
                    if (probe.retryAfterMs > 0L) outbox.deferRecipient(item.recipient, nowMs, probe.retryAfterMs)
                    continue
                }
                try {
                    if (handOver(item, nowMs, usePropagation)) sent++
                } catch (e: Exception) {
                    unreachableRecipients += item.recipient
                    outbox.onTransportResult(item.eventId, TransportResult.Failed(e.javaClass.simpleName), nowMs)
                    outbox.deferRecipient(item.recipient, nowMs, 5 * 60_000L)
                }
            }
            sent to localPeers
        }
        val (sent, localPeers) = sendPhase

        // Příjmové okno bez pumpLock: souběžný pump (urgentní odeslání, ruční sync) může mezitím odeslat své položky.
        val listener: (String, Outcome) -> Unit = { _, outcome ->
            when (outcome) {
                is Outcome.Rejected -> rejected.incrementAndGet()
                is Outcome.AckProcessed, is Outcome.Duplicate, is Outcome.Stale, is Outcome.Retry -> Unit
                else -> { received.incrementAndGet(); onApplied() }
            }
        }
        pumpListeners += listener
        try {
            val idleCapMs = if (sent > 0) windowMs else minOf(windowMs, if (bridge.isGatewayOnline || usePropagation) 1_500L else 500L)
            val deadline = System.currentTimeMillis() + idleCapMs
            while (true) {
                for (ev in bridge.drainEvents()) {
                    processEventInternal(ev, deferredAcks)
                }
                if (System.currentTimeMillis() >= deadline || isCancelled()) break
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        } finally {
            pumpListeners -= listener
        }
        noteThere(localPeers, nowMs)
        val stats = PumpStats(sent, received.get(), rejected.get(), outbox.due(Long.MAX_VALUE / 2, localPeers = localPeers).size)
        // R3-14: Run syncInbox outside pumpLock so /get and Resource downloads do not block sending
        var syncReceived = 0
        var syncRejected = 0
        if (usePropagation && !isCancelled()) {
            synchronized(syncInboxLock) {
                runCatchingCancellable {
                    bridge.syncInbox { msg ->
                        val outcome = processEventInternal(msg, deferredAcks)
                        when (outcome) {
                            is Outcome.Rejected -> syncRejected++
                            is Outcome.AckProcessed, is Outcome.Duplicate, is Outcome.Stale, is Outcome.Retry, null -> Unit
                            else -> {
                                syncReceived++
                                onApplied()
                            }
                        }
                        // Audit H-7: trvale odmítnuté zprávy (Outcome.Rejected) i zpracované zprávy purgeovat ze schránky,
                        // aby neplatné položky nemohly natrvalo zablokovat /get frontu (inbox starvation).
                        // Přechodná chyba (Outcome.Retry, typicky DB) se NEpurguje: zpráva se zpracuje při dalším pumpu.
                        outcome != null && outcome !is Outcome.Retry
                    }
                }
            }
        }
        // NEW-5: Run ACK stamp PoW & dispatch outside pumpLock
        if (deferredAcks.isNotEmpty() && !isSuspended()) {
            val postLocalPeers = if (forceGateway) emptySet() else bridge.localPeerHashes()
            for (ack in deferredAcks) {
                val ackJson = Wire.encode(ack).toString(Charsets.UTF_8)
                if (usePropagation && ack.envelope.recipient !in postLocalPeers) {
                    runCatchingCancellable {
                        bridge.preparePropagationDeposit(ack.envelope.recipient, ackJson, ack.envelope.eventId)
                    }
                }
                runCatchingCancellable {
                    bridge.send(ack.envelope.recipient, ackJson, usePropagation, ack.envelope.eventId, forceGateway = forceGateway)
                }
            }
        }
        return PumpStats(
            sent = stats.sent,
            received = stats.received + syncReceived,
            rejected = stats.rejected + syncRejected,
            pendingInFlight = stats.pendingInFlight,
        )
    }

    private fun isSuspended(): Boolean = runCatchingCancellable { suspended() }.getOrDefault(false)

    /**
     * Přímé předání s jedním kontaktem po ověřeném spojení přes Bluetooth ([NearbyLink]): odešle vše, co na něj ve
     * frontě čeká (bez ohledu na odklady po neúspěšných pokusech jinou cestou), přijme, co čeká u něj, a skončí,
     * jakmile obě strany nemají co poslat. O obsahu fronty rozhodují jen udělená sdílení, stejně jako u ostatních
     * cest. Ostatních kontaktů ani sítě se nedotýká, takže funguje i s vypnutou sítí.
     *
     * [replan] se volá po přijetí nových dat, aby se třeba schválení od rodiče projevilo ještě v témže předání.
     */
    fun exchangeNearby(link: NearbyLink, replan: () -> Unit = {}, isCancelled: () -> Boolean = { false }): NearbyExchangeStats {
        // Zastavení nečinného mostu (úspora baterie) by zavřelo i běžící předání, proto se počítá jako použití sítě.
        val usage = networkUsage ?: return exchangeNearbyInternal(link, replan, isCancelled)
        return usage.use { exchangeNearbyInternal(link, replan, isCancelled) }
    }

    private fun exchangeNearbyInternal(link: NearbyLink, replan: () -> Unit, isCancelled: () -> Boolean): NearbyExchangeStats {
        val peer = link.peerHash
        // Review G-01: předaná identita už nic neposílá ani nepřijímá, tedy ani přes Bluetooth.
        if (isSuspended()) {
            link.close()
            return NearbyExchangeStats()
        }
        bridge.ensureStarted()
        ensureContactsRegistered()
        val received = java.util.concurrent.atomic.AtomicInteger()
        val rejected = java.util.concurrent.atomic.AtomicInteger()
        val replanNeeded = java.util.concurrent.atomic.AtomicBoolean(false)
        val listener: (String, Outcome) -> Unit = { source, outcome ->
            if (source == peer) {
                when (outcome) {
                    is Outcome.Rejected -> rejected.incrementAndGet()
                    is Outcome.Applied, is Outcome.NeedSnapshot -> { received.incrementAndGet(); replanNeeded.set(true) }
                    else -> Unit
                }
            }
        }
        pumpListeners += listener
        val sentIds = LinkedHashSet<String>()
        var allOffered = false
        try {
            if (!bridge.attachNearby(link)) return NearbyExchangeStats()
            outbox.requeuePermanentFailures(System.currentTimeMillis(), recipient = peer)
            allOffered = exchangeUntilQuiet(link, sentIds, replanNeeded, replan, isCancelled)
        } finally {
            bridge.detachNearby(link)
            pumpListeners -= listener
        }
        return NearbyExchangeStats(
            sent = sentIds.size,
            delivered = sentIds.count { outbox.stateOf(it) == DeliveryState.ACKED },
            received = received.get(),
            rejected = rejected.get(),
            pending = outbox.pendingCountFor(peer),
            completed = allOffered && link.remoteDone,
        )
    }

    /** @return `true`, když jsme stihli odeslat vše, co na kontakt čekalo. */
    private fun exchangeUntilQuiet(
        link: NearbyLink,
        sentIds: MutableSet<String>,
        replanNeeded: java.util.concurrent.atomic.AtomicBoolean,
        replan: () -> Unit,
        isCancelled: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + NEARBY_MAX_MS
        var lastWork = System.currentTimeMillis()
        var doneSent = false
        while (link.isOpen && !isCancelled() && !isSuspended() && System.currentTimeMillis() < deadline) {
            for (ev in bridge.drainEvents()) processEventInternal(ev, deferredAcks = null)
            if (doneSent && replanNeeded.get()) { link.announceDone(false); doneSent = false }
            // „Splatné kdykoli“: odklad kvůli nedostupné síti tady neplatí, kontakt je právě teď u nás.
            val batch = outbox.due(Long.MAX_VALUE / 2, recipient = link.peerHash, localPeers = setOf(link.peerHash))
                .filter { it.eventId !in sentIds }
            for (item in batch) {
                if (!link.isOpen || isCancelled()) break
                sentIds += item.eventId
                // Audit 2026-12-23 (10, finding 2): the same admission as [handOver]. An item that a revocation cancelled
                // (markAttempt refuses it) or whose grant is revoked does not leave over Bluetooth either.
                if (heldAfterRecovery(item) || grantRevoked(item) || !outbox.markAttempt(item.eventId, System.currentTimeMillis(), inFlightWaitMs)) continue
                runCatchingCancellable {
                    bridge.send(item.recipient, item.wire.toString(Charsets.UTF_8), propagated = false, eventId = item.eventId)
                }.onFailure { e ->
                    outbox.onTransportResult(item.eventId, TransportResult.Failed(e.javaClass.simpleName), System.currentTimeMillis())
                }
                lastWork = System.currentTimeMillis()
            }
            if (batch.isNotEmpty()) continue
            val quietMs = System.currentTimeMillis() - maxOf(lastWork, link.lastDataMs)
            if (replanNeeded.get()) {
                // Přepočet je drahý: až když přestanou chodit zprávy, ne po každé z nich.
                if (quietMs >= NEARBY_REPLAN_QUIET_MS && replanNeeded.getAndSet(false)) {
                    runCatchingCancellable { replan() }
                    lastWork = System.currentTimeMillis()
                    continue
                }
            } else if (!doneSent) {
                link.announceDone(true)
                doneSent = true
            }
            val waiting = outbox.awaitingAckFrom(link.peerHash, sentIds)
            val limit = when {
                replanNeeded.get() -> Long.MAX_VALUE
                !link.remoteDone -> NEARBY_PEER_SILENT_MS
                waiting -> NEARBY_ACK_WAIT_MS
                else -> NEARBY_SETTLE_MS
            }
            if (quietMs >= limit) break
            try {
                Thread.sleep(NEARBY_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return doneSent
    }

    companion object {
        /** Nejdelší předání jednomu kontaktu přes Bluetooth; zbytek fronty počká na příště nebo jinou cestu. */
        internal const val NEARBY_MAX_MS = 10L * 60_000L
        private const val NEARBY_PEER_SILENT_MS = 30_000L
        private const val NEARBY_ACK_WAIT_MS = 6_000L
        private const val NEARBY_REPLAN_QUIET_MS = 600L
        private const val NEARBY_SETTLE_MS = 1_200L
        private const val NEARBY_POLL_MS = 150L

        /** Jak dlouho zůstávají potvrzené / trvale neúspěšné položky v outboxu pro přehled v UI. */
        internal const val FINISHED_RETENTION_MS = 7L * 24 * 3600 * 1000

        /** Nejdelší čekání pumpu na rozdělané spojení s internetovým uzlem (C-V02). */
        internal const val GATEWAY_READY_WAIT_MS = 8_000L
    }
}
