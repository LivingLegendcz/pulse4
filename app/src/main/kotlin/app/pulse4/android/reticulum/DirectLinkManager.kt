package app.pulse4.android.reticulum

import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.TransportReasons
import java.util.concurrent.ConcurrentHashMap
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

/**
 * Přímé doručení mezi dvěma kontakty přes RNS Link na `lxmf.delivery` destinaci příjemce (LXMF DIRECT).
 *
 * Nahrazuje dřívější „syrový“ RNS paket libovolné velikosti: paket mimo link smí mít nejvýš MTU 500 B a uzly
 * větší rámce bez hlášení zahazují (revize C-V01). Po linku jde zpráva buď jako jeden šifrovaný link paket
 * (vejde-li se do MDU linku), nebo jako RNS Resource, a příjemce doručení **prokazuje** (packet proof /
 * RESOURCE_PRF). Teprve důkaz se hlásí jako doručení.
 *
 * Obě role:
 *  - iniciátor: link na kontakt, LRPROOF se ověřuje proti klíči kontaktu z párování (ne proti announce),
 *    po navázání se prokážeme přes LINKIDENTIFY;
 *  - příjemce: odpovídá na link requesty na vlastní destinaci; data a Resource přijímá až od iniciátora,
 *    který se přes LINKIDENTIFY prokázal jako registrovaný kontakt. Takový link slouží i jako zpětný kanál
 *    (ACK jde po stejném linku zpět).
 *
 * Třída nedrží žádné vlákno: příchozí pakety dostává přes [handlePacket], čas přes [tick]. Stav chrání jeden
 * zámek; zpětná volání do [Env] (`onPayload`, `onPeerLinked`, výsledky doručení) běží až po jeho uvolnění.
 */
@Suppress("TooManyFunctions") // obě role linku, doručení i hlídání času drží jeden stav pod jedním zámkem
internal class DirectLinkManager(
    private val env: Env,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Suppress("TooManyFunctions") // port do mostu: klíče, kontakty, směrování a zpětná volání
    interface Env {
        /** Zapíše RNS paket na spojení s bránou; `false` = spojení není. */
        fun sendPacket(raw: ByteArray): Boolean
        fun ownDeliveryHash(): String?
        fun ownPublicKey64(): ByteArray?
        fun ownSigningKey(): Ed25519PrivateKeyParameters?

        /** 64B veřejný klíč registrovaného kontaktu s primárním hashem [peerHash], jinak `null`. */
        fun contactPublicKey(peerHash: String): ByteArray?

        /** Primární hash registrovaného kontaktu, kterému patří klíč [pub64], jinak `null`. */
        fun contactHashOf(pub64: ByteArray): String?

        /** Transport ID brány (HEADER_2); bez něj uzel link request nepřepošle. */
        fun gatewayTransportId(): ByteArray?
        fun linkCostFor(peerHash: String): Double

        /** Vynucený path request na [peerHash] (odpověď přinese i transport ID brány). */
        fun requestPath(peerHash: String)

        /** Rozšifrovaný obsah (LXMF zpráva) přijatý po linku od ověřeného kontaktu. */
        fun onPayload(peerHash: String, data: ByteArray)

        /** Link s kontaktem je použitelný ([inbound] = navázal ho kontakt a prokázal se). */
        fun onPeerLinked(peerHash: String, inbound: Boolean)

        /**
         * Kontakt, ke kterému brána zná cestu, na link request neodpověděl (není online, nebo má starší verzi
         * aplikace, která linky neumí).
         */
        fun onLinkUnanswered(peerHash: String)

        /** Přibyl link: je potřeba pravidelně volat [tick]. */
        fun onLinksChanged()
    }

    private class Delivery(val eventId: String, val onResult: (delivered: Boolean, reason: String?) -> Unit)

    private class PendingProof(val delivery: Delivery, val packetHash32: ByteArray, val deadlineMs: Long)

    private class DirectLink(
        val session: RnsLinkSession,
        val inbound: Boolean,
        var peerHash: String?,
        val createdAtMs: Long,
        val establishDeadlineMs: Long,
    ) {
        val coordinator = LinkResourceCoordinator()
        val pendingProofs = HashMap<String, PendingProof>()
        val resourceDeliveries = HashMap<String, Delivery>()
        var lastUseMs = createdAtMs
        /** Poslední paket od protistrany (jakýkoli; keepalive je i v RNS neověřený). */
        var lastHeardMs = createdAtMs
        var lastKeepaliveMs = 0L
        var identifyDeadlineMs = 0L

        val usable: Boolean get() = session.state == RnsLinkSession.State.ACTIVE && peerHash != null
        val busy: Boolean
            get() = pendingProofs.isNotEmpty() || resourceDeliveries.isNotEmpty() ||
                coordinator.activeOutboundCount() > 0 || coordinator.activeInboundCount() > 0
    }

    private class PeerState {
        /** Počet hopů z announce přijatého v aktuální relaci s bránou; `null` = brána o cestě zatím neřekla. */
        var hops: Int? = null
        /** Začátek probíhajícího pokusu o link (0 = žádný); od něj se počítá čekání v [awaitLink]. */
        var attemptStartedAtMs = 0L
        /** Po nezodpovězeném link requestu se do této doby nezkouší znovu. */
        var failedUntilMs = 0L
        var lastPathRequestMs = 0L
        /** Poslední link request v této relaci s bránou zůstal bez odpovědi, ačkoli brána cestu zná. */
        var linkUnanswered = false
        var outbound: DirectLink? = null
    }

    private val lock = Any()
    private val linksById = HashMap<String, DirectLink>()
    private val peers = HashMap<String, PeerState>()
    private val linkRequestTimes = ArrayDeque<Long>()
    private val knownLinkIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Kontakty, se kterými se za běhu procesu aspoň jednou podařil link (umějí ho; přežívá i změnu spojení). */
    private val everLinked: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var usablePeers: Set<String> = emptySet()

    /** Patří paket s cílovým hashem [linkIdHex] některému přímému linku? (bez zámku) */
    fun ownsLink(linkIdHex: String): Boolean = linkIdHex.lowercase() in knownLinkIds

    /** Kontakty, se kterými je právě použitelný přímý link. (bez zámku) */
    fun linkedPeers(): Set<String> = usablePeers

    fun hasUsableLink(peerHash: String): Boolean = peerHash in usablePeers

    fun hasLinks(): Boolean = knownLinkIds.isNotEmpty()

    /** Běží právě pokus o link nebo čekání na cestu k [peerHash]? */
    fun isConnecting(peerHash: String): Boolean = synchronized(lock) {
        val peer = peers[peerHash] ?: return@synchronized false
        peer.outbound?.session?.state == RnsLinkSession.State.PENDING || attemptActive(peer, clock())
    }

    /**
     * Smí se pro [peerHash] použít starý „syrový“ paket bez potvrzení? Jen když brána cestu zná, kontakt na link
     * request neodpověděl a link se s ním za běhu procesu nikdy nepodařil (nejspíš starší verze aplikace).
     */
    fun legacyFallbackAllowed(peerHash: String): Boolean = synchronized(lock) {
        val peer = peers[peerHash]
        val unanswered = peer?.hops != null && peer.linkUnanswered
        unanswered && peerHash !in everLinked && usableLinkFor(peerHash) == null
    }

    private inline fun <T> locked(block: (after: MutableList<() -> Unit>) -> T): T {
        val after = ArrayList<() -> Unit>()
        val result = synchronized(lock) { block(after) }
        for (call in after) {
            runCatchingCancellable(call).onFailure { PLog.e(TAG, it) { "Chyba zpětného volání přímého linku" } }
        }
        return result
    }

    private fun refreshUsablePeers() {
        usablePeers = linksById.values.filter { it.usable }.mapNotNullTo(HashSet()) { it.peerHash }
    }

    private fun usableLinkFor(peerHash: String): DirectLink? {
        peers[peerHash]?.outbound?.takeIf { it.usable }?.let { return it }
        return linksById.values.firstOrNull { it.inbound && it.usable && it.peerHash == peerHash }
    }

    private fun attemptActive(peer: PeerState, now: Long): Boolean =
        peer.attemptStartedAtMs > 0L && now - peer.attemptStartedAtMs <= ATTEMPT_TTL_MS

    /**
     * Brána v této relaci poslala ověřený announce registrovaného kontaktu: cesta existuje ([hops] = bajt hops
     * z paketu). [live] = nevyžádaný announce (kontakt se právě připojil), ne odpověď na náš path request;
     * ten ruší i čekání po předchozím neúspěchu.
     */
    fun onContactAnnounced(peerHash: String, hops: Int, live: Boolean) {
        val open = synchronized(lock) {
            val peer = peers.getOrPut(peerHash) { PeerState() }
            peer.hops = hops.coerceIn(0, MAX_HOPS)
            if (live) peer.failedUntilMs = 0L
            peer.outbound == null && attemptActive(peer, clock()) && usableLinkFor(peerHash) == null
        }
        if (open) openOutbound(peerHash)
    }

    /**
     * Zajistí, že se k [peerHash] navazuje přímý link (nebo se čeká na cestu). Neblokuje.
     * @return `true`, když je link hned použitelný.
     */
    fun warmUp(peerHash: String): Boolean {
        var askPath = false
        var open = false
        val usable = synchronized(lock) {
            val now = clock()
            val peer = peers.getOrPut(peerHash) { PeerState() }
            val ready = usableLinkFor(peerHash) != null
            if (!ready && peer.outbound == null && now >= peer.failedUntilMs) {
                if (!attemptActive(peer, now)) peer.attemptStartedAtMs = now
                if (peer.hops != null && env.gatewayTransportId() != null) {
                    open = true
                } else if (now - peer.lastPathRequestMs >= PATH_REQUEST_INTERVAL_MS) {
                    peer.lastPathRequestMs = now
                    askPath = true
                }
            }
            ready
        }
        if (askPath) env.requestPath(peerHash)
        if (open) openOutbound(peerHash)
        return usable || hasUsableLink(peerHash)
    }

    /**
     * Počká na použitelný link k [peerHash], nejdéle [waitMs] od začátku probíhajícího pokusu (více příjemců,
     * jejichž pokusy začaly současně, tak dohromady nečeká déle než jeden). Dokud brána neodpověděla na dotaz
     * na cestu, čeká se nejvýš [PATH_WAIT_MS]: uzel, který cestu zná, odpovídá hned.
     */
    fun awaitLink(peerHash: String, waitMs: Long): Boolean {
        val linked = warmUp(peerHash)
        var remaining = if (linked) null else synchronized(lock) { remainingWaitMs(peerHash, waitMs) }
        while (remaining != null) {
            try {
                Thread.sleep(remaining.coerceIn(1L, AWAIT_POLL_MS))
                remaining = synchronized(lock) { remainingWaitMs(peerHash, waitMs) }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                remaining = null
            }
        }
        return linked || hasUsableLink(peerHash)
    }

    /** Kolik ještě čekat na link k [peerHash]; `null` = už nečekat (link je, nebo se teď nenaváže). */
    private fun remainingWaitMs(peerHash: String, waitMs: Long): Long? {
        val peer = peers[peerHash]
        if (peer == null || usableLinkFor(peerHash) != null) return null
        val now = clock()
        val pending = peer.outbound
        val startedAt = peer.attemptStartedAtMs.takeIf { it > 0L } ?: pending?.createdAtMs
        val budgetMs = if (pending != null) waitMs else minOf(waitMs, PATH_WAIT_MS)
        val waiting = pending != null || attemptActive(peer, now)
        return startedAt?.takeIf { waiting }?.let { it + budgetMs - now }?.takeIf { it > 0L }
    }

    private fun openOutbound(peerHash: String) {
        val pub64 = env.contactPublicKey(peerHash) ?: return
        // RNS 1.6+: klíč link requestu musí splnit keystamp ohlášený cílem (pulse4 ohlašuje 0); mimo zámek.
        val keys = RnsLinkKeys.prepare(peerHash, env.linkCostFor(peerHash), maxDurationMs = KEYSTAMP_MAX_MS)
        val added = synchronized(lock) {
            val now = clock()
            val peer = peers[peerHash]?.takeIf { it.outbound == null } ?: return@synchronized false
            val transportId = env.gatewayTransportId()
            val hops = peer.hops
            if (transportId == null || hops == null) return@synchronized false
            val session = RnsLinkSession(peerHash, pub64, keys = keys)
            val link = DirectLink(
                session = session,
                inbound = false,
                peerHash = peerHash,
                createdAtMs = now,
                establishDeadlineMs = now + establishmentTimeoutMs(hops),
            )
            linksById[session.linkIdHex] = link
            knownLinkIds += session.linkIdHex
            peer.outbound = link
            if (peer.attemptStartedAtMs == 0L) peer.attemptStartedAtMs = now
            if (!env.sendPacket(session.buildLinkRequestPacket(transportId))) {
                forgetLink(link)
                return@synchronized false
            }
            PLog.i(TAG) { "Přímý link: požadavek na $peerHash (id=${session.linkIdHex}, hops=$hops)" }
            true
        }
        if (added) env.onLinksChanged()
    }

    /**
     * Odešle [lxmf] kontaktu [peerHash] po použitelném linku. Výsledek (důkaz doručení, nebo selhání s důvodem)
     * přijde přes [onResult], právě jednou.
     * @return `false`, když žádný použitelný link není nebo se nepodařilo odeslat (pak se [onResult] nevolá).
     */
    fun deliver(
        peerHash: String,
        eventId: String,
        lxmf: ByteArray,
        onResult: (delivered: Boolean, reason: String?) -> Unit,
    ): Boolean = synchronized(lock) {
        val link = usableLinkFor(peerHash) ?: return@synchronized false
        // Stejná událost už po některém linku letí (např. velký Resource): druhou kopii neposílat.
        if (linksById.values.any { l -> l.resourceDeliveries.containsKey(eventId) || l.pendingProofs.values.any { it.delivery.eventId == eventId } }) {
            return@synchronized true
        }
        val now = clock()
        link.lastUseMs = now
        val delivery = Delivery(eventId, onResult)
        val session = link.session
        if (lxmf.size <= session.mdu) {
            val pkt = session.buildEncryptedLinkPacket(RnsContext.NONE, lxmf) ?: return@synchronized false
            val hash = RnsCrypto.packetHash(pkt)
            val hashHex = RnsCrypto.bytesToHex(hash)
            link.pendingProofs[hashHex] = PendingProof(delivery, hash, now + proofTimeoutMs(session))
            if (!env.sendPacket(pkt)) {
                link.pendingProofs.remove(hashHex)
                return@synchronized false
            }
            PLog.i(TAG) { "Přímý link: odeslán paket ${lxmf.size}B pro $peerHash (čeká na důkaz)" }
        } else {
            link.coordinator.startOutbound(session, lxmf, eventId, env::sendPacket) ?: return@synchronized false
            link.resourceDeliveries[eventId] = delivery
            PLog.i(TAG) { "Přímý link: zahájen Resource ${lxmf.size}B pro $peerHash (MDU ${session.mdu}B)" }
        }
        true
    }

    /**
     * Zpracuje příchozí paket, který patří přímému linku ([ownsLink]) nebo je to LINKREQUEST na naši destinaci.
     * @return `true`, když byl paket určen této vrstvě.
     */
    fun handlePacket(raw: ByteArray, packetType: Int, destHex: String, context: Byte, payload: ByteArray): Boolean = locked { after ->
        val now = clock()
        if (packetType == RnsPacketType.LINKREQUEST) {
            val own = env.ownDeliveryHash()
            if (own == null || !destHex.equals(own, ignoreCase = true)) return@locked false
            acceptInbound(raw, own, now)
            return@locked true
        }
        val link = linksById[destHex.lowercase()] ?: return@locked false
        link.lastHeardMs = now
        when (packetType) {
            RnsPacketType.PROOF -> onProof(link, context, payload, after)
            RnsPacketType.DATA -> onData(link, raw, context, payload, now, after)
        }
        true
    }

    /** Strop link requestů za okno: ochrana před zahlcením handshaky (každý stojí jeden podpis a ECDH). */
    private fun linkRequestAllowed(now: Long): Boolean {
        while (linkRequestTimes.isNotEmpty() && now - linkRequestTimes.first() > LINK_REQUEST_WINDOW_MS) linkRequestTimes.removeFirst()
        val allowed = linkRequestTimes.size < MAX_LINK_REQUESTS_PER_WINDOW
        if (allowed) linkRequestTimes.addLast(now)
        return allowed
    }

    private fun acceptInbound(raw: ByteArray, ownHash: String, now: Long) {
        val accepted = if (linkRequestAllowed(now)) env.ownSigningKey()?.let { RnsLinkSession.accept(raw, ownHash, it) } else null
        val session = accepted?.session
        if (accepted == null || session == null || linksById.containsKey(session.linkIdHex)) return
        // Neprokázané příchozí linky mají strop; nejstarší ustoupí (poctivý handshake trvá zlomek sekundy).
        val unidentified = linksById.values.filter { it.inbound && it.peerHash == null }
        if (unidentified.size >= MAX_UNIDENTIFIED_INBOUND) {
            unidentified.minByOrNull { it.createdAtMs }?.let { removeLink(it, REASON_LINK_CLOSED, sendClose = false, after = null) }
        }
        // Audit 2026-12-23 (10, finding 14): the hop count is the sender's word; an unproven link does not get a longer
        // deadline (and so a longer hold on one of the few unidentified slots) than a real path of this length needs.
        val hops = (raw.getOrNull(1)?.toInt()?.and(BYTE_MASK) ?: 0).coerceAtMost(MAX_INBOUND_HOPS)
        val link = DirectLink(
            session = session,
            inbound = true,
            peerHash = null,
            createdAtMs = now,
            establishDeadlineMs = now + establishmentTimeoutMs(hops),
        )
        linksById[session.linkIdHex] = link
        knownLinkIds += session.linkIdHex
        if (env.sendPacket(accepted.proofPacket)) env.onLinksChanged() else forgetLink(link)
    }

    private fun onProof(link: DirectLink, context: Byte, payload: ByteArray, after: MutableList<() -> Unit>) {
        val session = link.session
        when (context) {
            RnsContext.LRPROOF -> if (!link.inbound) onLinkProof(link, payload, after)
            RnsContext.RESOURCE_PRF -> {
                val proven = link.coordinator.handleProof(
                    contextByte = context,
                    payload = payload,
                    onFailure = { f -> failResourceDelivery(link, f, after) },
                    sendPacket = env::sendPacket,
                )
                if (proven != null) {
                    session.touchInbound()
                    link.resourceDeliveries.remove(proven.eventId)?.let { d -> after += { d.onResult(true, null) } }
                }
            }
            RnsContext.NONE -> if (payload.size >= PACKET_PROOF_SIZE) {
                val hashHex = RnsCrypto.bytesToHex(payload.copyOfRange(0, HASH_SIZE))
                val pending = link.pendingProofs[hashHex]
                if (pending != null && session.verifyPacketProof(payload, pending.packetHash32)) {
                    link.pendingProofs.remove(hashHex)
                    PLog.i(TAG) { "Přímý link: příjemce ${link.peerHash} prokázal přijetí paketu, čeká jich ještě ${link.pendingProofs.size}" }
                    after += { pending.delivery.onResult(true, null) }
                }
            }
        }
    }

    /** Iniciátor: LRPROOF podepsaný klíčem kontaktu → LRRTT, LINKIDENTIFY a link je použitelný. */
    private fun onLinkProof(link: DirectLink, payload: ByteArray, after: MutableList<() -> Unit>) {
        val peerHash = link.peerHash ?: return
        val session = link.session
        val rttPacket = session.handleLinkProof(payload) ?: return
        env.sendPacket(rttPacket)
        val ownPub = env.ownPublicKey64()
        val ownKey = env.ownSigningKey()
        if (ownPub != null && ownKey != null) session.buildIdentifyPacket(ownPub, ownKey)?.let { env.sendPacket(it) }
        peers[peerHash]?.let {
            it.attemptStartedAtMs = 0L
            it.failedUntilMs = 0L
            it.linkUnanswered = false
        }
        everLinked += peerHash
        link.lastUseMs = clock()
        refreshUsablePeers()
        PLog.i(TAG) { "Přímý link k $peerHash aktivní (id=${session.linkIdHex}, mtu=${session.negotiatedMtu})" }
        after += { env.onPeerLinked(peerHash, inbound = false) }
    }

    private fun onData(link: DirectLink, raw: ByteArray, context: Byte, payload: ByteArray, now: Long, after: MutableList<() -> Unit>) {
        val session = link.session
        when {
            context == RnsContext.LRRTT -> if (link.inbound && session.handleLinkRtt(payload)) link.identifyDeadlineMs = now + IDENTIFY_GRACE_MS
            context == RnsContext.KEEPALIVE -> onKeepalive(link, payload)
            context == RnsContext.LINKCLOSE -> if (session.verifyAndHandleLinkClose(payload)) removeLink(link, REASON_LINK_CLOSED, sendClose = false, after = after)
            context == RnsContext.LINKIDENTIFY -> onIdentify(link, payload, now, after)
            // Dokud není protistrana ověřený kontakt, žádná data ani Resource nepřijímáme.
            !link.usable -> Unit
            isResourceContext(context) -> onResourceData(link, raw, context, payload, now, after)
            context == RnsContext.NONE -> onMessagePacket(link, raw, payload, now, after)
        }
    }

    private fun onKeepalive(link: DirectLink, payload: ByteArray) {
        if (payload.size != 1 || link.session.state != RnsLinkSession.State.ACTIVE) return
        when (payload[0]) {
            // Keepalive posílá jen iniciátor; příjemce odpovídá 0xFE (Link.py).
            KEEPALIVE_REQUEST -> if (link.inbound) {
                link.session.touchInbound()
                link.session.buildKeepaliveResponsePacket()?.let { env.sendPacket(it) }
            }
            KEEPALIVE_RESPONSE -> if (!link.inbound) link.session.touchInbound()
            else -> Unit
        }
    }

    /** Příjemce: iniciátor se prokázal; link je použitelný jen pro registrovaný kontakt. */
    private fun onIdentify(link: DirectLink, payload: ByteArray, now: Long, after: MutableList<() -> Unit>) {
        val pub64 = if (link.inbound && link.peerHash == null) link.session.verifyLinkIdentify(payload) else null
        if (pub64 == null) return
        val peerHash = env.contactHashOf(pub64)
        if (peerHash == null) {
            PLog.w(TAG) { "Přímý link ${link.session.linkIdHex}: iniciátor není registrovaný kontakt, zavírám" }
            removeLink(link, REASON_LINK_CLOSED, sendClose = true, after = after)
            return
        }
        // Jeden příchozí link na kontakt: starší (např. z předchozího připojení kontaktu) končí.
        linksById.values.filter { it !== link && it.inbound && it.peerHash == peerHash }
            .forEach { removeLink(it, REASON_LINK_CLOSED, sendClose = true, after = after) }
        link.peerHash = peerHash
        link.lastUseMs = now
        peers.getOrPut(peerHash) { PeerState() }.let {
            it.failedUntilMs = 0L
            it.linkUnanswered = false
        }
        everLinked += peerHash
        refreshUsablePeers()
        PLog.i(TAG) { "Přímý link od $peerHash aktivní (id=${link.session.linkIdHex}, mtu=${link.session.negotiatedMtu})" }
        after += { env.onPeerLinked(peerHash, inbound = true) }
    }

    private fun onMessagePacket(link: DirectLink, raw: ByteArray, payload: ByteArray, now: Long, after: MutableList<() -> Unit>) {
        val peerHash = link.peerHash ?: return
        val plain = link.session.decryptLinkPayload(payload, enforceReplayProtection = true) ?: return
        link.lastUseMs = now
        // Důkaz hned po rozšifrování (jako LXMRouter.delivery_packet); ztracené zpracování kryje aplikační ACK.
        link.session.buildPacketProof(RnsCrypto.packetHash(raw))?.let { env.sendPacket(it) }
        after += { env.onPayload(peerHash, plain) }
    }

    private fun onResourceData(link: DirectLink, raw: ByteArray, context: Byte, payload: ByteArray, now: Long, after: MutableList<() -> Unit>) {
        val peerHash = link.peerHash ?: return
        val (consumed, completed) = link.coordinator.handleLinkData(
            link = link.session,
            contextByte = context,
            rawPayload = payload,
            packetHash = runCatchingCancellable { RnsCrypto.packetHash(raw) }.getOrNull(),
            nowMs = now,
            allowUnsolicitedDirectInbound = true,
            onFailure = { f -> failResourceDelivery(link, f, after) },
            sendPacket = env::sendPacket,
        )
        if (!consumed) return
        link.lastUseMs = now
        if (completed != null && !completed.isResponse) after += { env.onPayload(peerHash, completed.data) }
    }

    private fun failResourceDelivery(link: DirectLink, f: LinkResourceCoordinator.ResourceFailedResult, after: MutableList<() -> Unit>) {
        val eventId = f.eventId ?: return
        link.resourceDeliveries.remove(eventId)?.let { d -> after += { d.onResult(false, f.reason) } }
    }

    /**
     * Hlídací krok: vypršení handshake a důkazů, watchdog Resource přenosů, keepalive, zavření mrtvých a
     * nevyužitých linků. Volá se pravidelně, dokud vrací `true` (existuje aspoň jeden link).
     */
    fun tick(nowMs: Long = clock()): Boolean = locked { after ->
        for (link in linksById.values.toList()) {
            val session = link.session
            when (session.state) {
                RnsLinkSession.State.PENDING -> if (nowMs >= link.establishDeadlineMs) onEstablishTimeout(link, nowMs, after)
                RnsLinkSession.State.ACTIVE -> tickActive(link, nowMs, after)
                RnsLinkSession.State.CLOSED -> removeLink(link, REASON_LINK_CLOSED, sendClose = false, after = after)
            }
        }
        linksById.isNotEmpty()
    }

    private fun onEstablishTimeout(link: DirectLink, now: Long, after: MutableList<() -> Unit>) {
        if (!link.inbound) {
            link.peerHash?.let { peerHash ->
                peers[peerHash]?.let {
                    it.failedUntilMs = now + RETRY_AFTER_FAILURE_MS
                    it.attemptStartedAtMs = 0L
                    it.linkUnanswered = true
                }
                PLog.i(TAG) { "Přímý link k $peerHash se nenavázal (příjemce neodpověděl)" }
                after += { env.onLinkUnanswered(peerHash) }
            }
        }
        removeLink(link, REASON_LINK_CLOSED, sendClose = false, after = after)
    }

    private fun tickActive(link: DirectLink, now: Long, after: MutableList<() -> Unit>) {
        val session = link.session
        if (link.inbound && link.peerHash == null && now >= link.identifyDeadlineMs) {
            removeLink(link, REASON_LINK_CLOSED, sendClose = true, after = after)
            return
        }
        if (link.pendingProofs.values.any { now >= it.deadlineMs }) {
            // Příjemce paket nepotvrdil: link je nejspíš mrtvý. Všechno, co po něm letí, selže a zkusí se jinudy.
            removeLink(link, REASON_PROOF_TIMEOUT, sendClose = true, after = after)
            return
        }
        for (f in link.coordinator.tickWatchdog(now, env::sendPacket)) failResourceDelivery(link, f, after)
        val keepaliveMs = session.keepaliveIntervalMs.coerceAtLeast(MIN_KEEPALIVE_MS)
        val idleLimitMs = if (link.inbound) INBOUND_IDLE_MS else OUTBOUND_IDLE_MS
        when {
            now - link.lastHeardMs > keepaliveMs * 2 + STALE_GRACE_MS -> {
                PLog.i(TAG) { "Přímý link ${session.linkIdHex} mlčí, zavírám" }
                removeLink(link, REASON_LINK_CLOSED, sendClose = true, after = after)
            }
            !link.busy && now - link.lastUseMs >= idleLimitMs -> {
                PLog.i(TAG) { "Přímý link ${session.linkIdHex} nečinný, zavírám" }
                removeLink(link, REASON_LINK_CLOSED, sendClose = true, after = after)
            }
            // Keepalive posílá jen iniciátor (Link.py); příjemce na něj odpovídá.
            !link.inbound && now - maxOf(link.lastHeardMs, link.lastKeepaliveMs) >= keepaliveMs -> {
                link.lastKeepaliveMs = now
                session.buildKeepalivePacket()?.let { env.sendPacket(it) }
            }
        }
    }

    private fun forgetLink(link: DirectLink) {
        linksById.remove(link.session.linkIdHex)
        knownLinkIds -= link.session.linkIdHex
        link.peerHash?.let { peerHash ->
            peers[peerHash]?.let { if (it.outbound === link) it.outbound = null }
        }
        refreshUsablePeers()
    }

    /** Zruší link; vše, co po něm letělo, se nahlásí jako nedoručené s důvodem [reason]. */
    private fun removeLink(link: DirectLink, reason: String, sendClose: Boolean, after: MutableList<() -> Unit>?) {
        val session = link.session
        if (sendClose && session.state == RnsLinkSession.State.ACTIVE) {
            session.buildLinkClosePacket()?.let { env.sendPacket(it) }
        }
        session.close()
        forgetLink(link)
        val failed = ArrayList<Delivery>()
        failed += link.pendingProofs.values.map { it.delivery }
        link.pendingProofs.clear()
        link.coordinator.clear(reason)
        failed += link.resourceDeliveries.values
        link.resourceDeliveries.clear()
        if (after != null) for (d in failed) after += { d.onResult(false, reason) }
    }

    /** Zavře linky s kontaktem (např. po jeho odebrání). */
    fun closePeer(peerHash: String): Unit = locked { after ->
        linksById.values.filter { it.peerHash == peerHash }.forEach { removeLink(it, REASON_LINK_CLOSED, sendClose = true, after = after) }
        peers.remove(peerHash)
        everLinked -= peerHash
    }

    /**
     * Zruší všechny linky a zapomene cesty (vázané na jedno spojení s bránou).
     * [sendClose] = spojení ještě žije a protistrany se mají dozvědět o konci.
     */
    fun closeAll(sendClose: Boolean): Unit = locked { after ->
        linksById.values.toList().forEach { removeLink(it, REASON_LINK_CLOSED, sendClose, after) }
        peers.clear()
        linkRequestTimes.clear()
    }

    companion object {
        private const val TAG = "PulseSync"

        /** `RNS.Reticulum.DEFAULT_PER_HOP_TIMEOUT`. */
        internal const val PER_HOP_TIMEOUT_MS = 6_000L
        internal const val MAX_UNIDENTIFIED_INBOUND = 8

        /** Hops counted for the deadline of an inbound link that has not identified itself yet. */
        internal const val MAX_INBOUND_HOPS = 16
        internal const val MAX_LINK_REQUESTS_PER_WINDOW = 30
        internal const val LINK_REQUEST_WINDOW_MS = 60_000L
        internal const val IDENTIFY_GRACE_MS = 10_000L
        internal const val OUTBOUND_IDLE_MS = 2L * 60_000L
        internal const val INBOUND_IDLE_MS = 5L * 60_000L
        internal const val RETRY_AFTER_FAILURE_MS = 60_000L
        internal const val MIN_PROOF_TIMEOUT_MS = 5_000L
        private const val PATH_REQUEST_INTERVAL_MS = 15_000L
        private const val ATTEMPT_TTL_MS = 30_000L
        private const val KEYSTAMP_MAX_MS = 5_000L
        private const val AWAIT_POLL_MS = 25L
        internal const val PATH_WAIT_MS = 3_000L
        private const val STALE_GRACE_MS = 10_000L
        private const val MIN_KEEPALIVE_MS = 5_000L
        private const val PROOF_RTT_FACTOR = 6L
        private const val PROOF_GRACE_MS = 2_000L
        private const val MAX_HOPS = 128
        private const val BYTE_MASK = 0xFF
        private const val HASH_SIZE = 32
        private const val PACKET_PROOF_SIZE = HASH_SIZE + 64
        private const val KEEPALIVE_REQUEST = 0xFF.toByte()
        private const val KEEPALIVE_RESPONSE = 0xFE.toByte()

        /** Důvody selhání doručení hlášené přes `onResult` (přechodné: fronta zkusí jinou cestu nebo později). */
        const val REASON_LINK_CLOSED = TransportReasons.DIRECT_LINK_CLOSED
        const val REASON_PROOF_TIMEOUT = TransportReasons.DIRECT_PROOF_TIMEOUT

        /**
         * Jak dlouho čekat na LRPROOF: jako `RNS.Link` (první hop + 6 s na každý hop). [announceHops] je bajt hops
         * z announce tak, jak přišel od brány; cíl je o jeden hop dál.
         */
        internal fun establishmentTimeoutMs(announceHops: Int): Long =
            PER_HOP_TIMEOUT_MS * (announceHops.coerceAtLeast(0) + 1) + PER_HOP_TIMEOUT_MS

        internal fun proofTimeoutMs(session: RnsLinkSession): Long =
            maxOf(MIN_PROOF_TIMEOUT_MS, session.linkRttMs * PROOF_RTT_FACTOR + PROOF_GRACE_MS)

        private fun isResourceContext(context: Byte): Boolean = when (context) {
            RnsContext.RESOURCE,
            RnsContext.RESOURCE_ADV,
            RnsContext.RESOURCE_REQ,
            RnsContext.RESOURCE_HMU,
            RnsContext.RESOURCE_ICL,
            RnsContext.RESOURCE_RCL -> true
            else -> false
        }
    }
}
