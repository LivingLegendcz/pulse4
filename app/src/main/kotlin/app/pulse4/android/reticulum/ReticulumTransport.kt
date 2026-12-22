package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.DbMaintenance
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.domain.PLog
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.KindHandler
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
    private val pumpListeners = java.util.concurrent.CopyOnWriteArrayList<(Outcome) -> Unit>()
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
                val usePropagation = settings.propagationNode.isNotBlank()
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
                for (listener in pumpListeners) runCatchingCancellable { listener(outcome) }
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
        val admitted = !grantRevoked(item) && outbox.markAttempt(item.eventId, nowMs, inFlightWaitMs)
        if (admitted) {
            bridge.send(item.recipient, item.wire.toString(Charsets.UTF_8), propagated = usePropagation, eventId = item.eventId, forceGateway = forceGateway)
        }
        return admitted
    }

    /** Je některé sdílení, na které se položka odkazuje, odvolané? Když to nejde zjistit, položka tentokrát neodejde. */
    private fun grantRevoked(item: OutboxItem): Boolean =
        item.effectiveGrantRefs.any { id -> runCatchingCancellable { db.grants().get(id)?.revoked == true }.getOrDefault(true) }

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

    private fun pumpInternal(
        nowMs: Long,
        windowMs: Long,
        onApplied: () -> Unit,
        isCancelled: () -> Boolean,
    ): PumpStats {
        runCatchingCancellable { beforePump() }
        val info = bridge.ensureStarted()
        val usePropagation = settings.propagationNode.isNotBlank()
        ensureContactsRegistered()
        // I-09: vlastní schopnosti kontaktům, které je ještě nemají; zprávy, jejichž druh příjemce nezná, se neposílají.
        runCatchingCancellable { capabilities.advertise(info.deliveryHash, nowMs) }
        runCatchingCancellable { capabilities.parkUnsupported(nowMs) }
        // C-V02, C-05: počkat na rozdělané spojení s uzlem a prověřit spojení, po kterém dlouho nic nepřišlo.
        runCatchingCancellable { bridge.awaitGatewayReady(minOf(windowMs / 2, GATEWAY_READY_WAIT_MS), isCancelled) }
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
                for (row in db.outbox().terminalKeys()) {
                    bridge.purgeDepositCache(row.eventId, row.recipient)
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
        val listener: (Outcome) -> Unit = { outcome ->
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

    companion object {
        /** Jak dlouho zůstávají potvrzené / trvale neúspěšné položky v outboxu pro přehled v UI. */
        internal const val FINISHED_RETENTION_MS = 7L * 24 * 3600 * 1000

        /** Nejdelší čekání pumpu na rozdělané spojení s internetovým uzlem (C-V02). */
        internal const val GATEWAY_READY_WAIT_MS = 8_000L
    }
}
