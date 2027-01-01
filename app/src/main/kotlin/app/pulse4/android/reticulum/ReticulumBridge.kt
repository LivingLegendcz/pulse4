package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.usesGateway
import app.pulse4.android.data.usesLocalNetwork
import app.pulse4.android.data.CurrentTransport
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.PreferredEndpoint
import app.pulse4.android.data.PreferredOrder
import app.pulse4.android.data.RelayServer
import app.pulse4.android.data.Settings
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import app.pulse4.sync.E2eeEnvelope
import app.pulse4.sync.StrangerMessage
import app.pulse4.sync.TransportReasons
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

data class BridgeInfo(
    val deliveryHash: String,
    val identityHash: String,
    val publicKeyB64: String,
    val localPort: Int? = null,
)

enum class GatewayHealthState { UNCONFIGURED, CONNECTING, ONLINE, UNREACHABLE }

enum class PropagationAccessState { UNKNOWN, OK, NO_IDENTITY, NO_ACCESS, THROTTLED, UNUSABLE_STAMP_COST }

data class PropagationNodeStatus(
    val state: PropagationAccessState = PropagationAccessState.UNKNOWN,
    val detail: String? = null,
    val stampCost: Int? = null,
    val throttledUntilMs: Long = 0L,
)

data class GatewayHealth(
    val host: String = "",
    val port: Int = 4242,
    val state: GatewayHealthState = GatewayHealthState.UNCONFIGURED,
    val consecutiveFailures: Int = 0,
    val lastError: String? = null,
)

data class NodeTestResult(
    val host: String,
    val port: Int,
    val reachable: Boolean,
    val latencyMs: Long,
    val detail: String,
)

sealed interface BridgeEvent {
    data class Message(val source: String, val validated: Boolean, val content: String) : BridgeEvent
    data class Delivery(val eventId: String, val state: String, val reason: String?) : BridgeEvent
}

internal typealias EncryptedEnvelope = E2eeEnvelope

/**
 * Nativní Kotlin transportní most (PulseSync):
 * 1. Plné end-to-end šifrování (E2EE v3: ephemeral X25519 + HKDF-SHA256 + Ed25519 podpis + AES-256-GCM + SEC-3 metadata protection; zpětně kompatibilní s v2).
 * 2. Tier 1: Lokální Wi-Fi přenos s nulovou konfigurací přes Android NSD (mDNS) a vestavěný mikro-server.
 * 3. Tier 2: Směrování přes Reticulum (RNS) TCP uzel v internetu s HDLC paketovým rámováním a nativní LXMF Propagation schránkou.
 */
class ReticulumBridge internal constructor(
    private val context: Context?,
    private val secrets: SecretStore?,
    private val settings: Settings?,
    private val filesDirOverride: java.io.File?,
    private val identitySeedOverride: ByteArray?,
    private val propagationNodeOverride: (() -> String)?,
    private val networkModeOverride: (() -> NetworkMode)?,
    /** L3 (R4-3): brána před prvním startem – ServiceLocator zde čeká na dokončení startovní migrace. */
    private val beforeStart: () -> Unit = {},
    /** Vedlejší most ([SideServers]) sdílí s hlavním identitu, ratchety a příjem; sám drží jen spojení s [onlyServer]. */
    private val root: ReticulumBridge? = null,
    private val onlyServer: (() -> RelayServer)? = null,
) {
    constructor(
        context: Context,
        secrets: SecretStore,
        settings: Settings,
        beforeStart: () -> Unit = {},
    ) : this(
        context = context,
        secrets = secrets,
        settings = settings,
        filesDirOverride = null,
        identitySeedOverride = null,
        propagationNodeOverride = null,
        networkModeOverride = null,
        beforeStart = beforeStart,
    )

    /** Servery domluvené jen s některými kontakty. */
    internal val sides = SideServers(isRunning = { info != null }) { server ->
        ReticulumBridge(
            context, secrets, settings, filesDirOverride, identitySeedOverride, propagationNodeOverride,
            networkModeOverride = { if (currentNetworkMode().usesGateway) NetworkMode.OWN_NODE else NetworkMode.MANUAL },
            root = this, onlyServer = server,
        )
    }

    /** Schránky, které se ohlásily: na přidaných serverech vždy, cizí jen dokud uživatel žádnou vlastní nemá. */
    internal val heardMailboxes: HeardMailboxes = root?.heardMailboxes ?: HeardMailboxes()

    /** Ke kterým ze schránek [hashes] (od kontaktů i dřív ohlášených) odtud vede cesta; počká nejdéle [maxWaitMs]. */
    fun reachableMailboxes(hashes: Collection<String>, maxWaitMs: Long): List<String> {
        val (known, foreign) = hashes.partition(::isKnownMailbox)
        val sessions = known.map(::mailboxSession)
        fun heard() = heardMailboxes.found.value.map { it.hash }.filter(foreign::contains)
        val deadline = System.currentTimeMillis() + maxWaitMs
        awaitOwnGateway(maxWaitMs) { false }
        sessions.filter { it.info == null }.forEach { requestPathIfNeeded(it.hash, force = true) }
        // Odpověď na dotaz po cestě k cizí schránce je její ohlášení, takže ji zapíše [heardMailboxes].
        (foreign - heard().toSet()).forEach { requestPathIfNeeded(it, force = true) }
        while ((sessions.any { it.info == null } || heard().size < foreign.size) && System.currentTimeMillis() < deadline) Thread.sleep(GATEWAY_READY_POLL_MS)
        return sessions.filter { it.info?.isUsable() == true }.map { it.hash } + heard()
    }

    /** Je telefon připojený aspoň k jednomu ze serverů, které používá? */
    val isAnyServerOnline: Boolean get() = isGatewayOnline || sides.all().any { it.isGatewayOnline }

    private fun currentNetworkMode(): NetworkMode = networkModeOverride?.invoke() ?: settings?.networkMode ?: NetworkMode.MANUAL

    /** Pro testy bez [Settings]: vlastní schránky v pořadí uživatele. */
    @Volatile
    internal var ownMailboxesOverride: (() -> List<Mailbox>)? = null

    /** Servery a schránky, které nedávno selhaly: do konce odkladu se místo nich zkouší další v pořadí. */
    internal var relayCooldown = EndpointCooldown()
    internal var mailboxCooldown = EndpointCooldown()

    private fun ownMailboxes(): List<Mailbox> =
        root?.ownMailboxes()
            ?: ownMailboxesOverride?.invoke()
            ?: propagationNodeOverride?.invoke()?.let { listOf(Mailbox(it.trim().lowercase())) }
            ?: settings?.mailboxes.orEmpty()

    /** Vlastní schránka, která je právě na řadě; prázdné = žádná není nastavená nebo povolená na této síti. */
    private fun currentPropagationNode(): String =
        PreferredOrder.pick(ownMailboxes(), currentTransport(), mailboxCooldown::failedUntilMs)?.hash.orEmpty()

    private fun relayServers(): List<RelayServer> = onlyServer?.let { listOf(it()) } ?: settings?.relayServers.orEmpty()
    private fun hasRelayServer(): Boolean = relayServers().any { it.enabled }
    private fun pickRelay(): RelayServer? = PreferredOrder.pick(relayServers(), currentTransport(), relayCooldown::failedUntilMs)

    private fun systemService(name: String): Any? = context?.applicationContext?.getSystemService(name)
    private fun resolveFilesDir(): java.io.File = filesDirOverride ?: context!!.filesDir
    private fun readIdentitySecret(): String? =
        identitySeedOverride?.let { Base64.getEncoder().encodeToString(it) } ?: secrets?.getString(SecretStore.RETICULUM_IDENTITY)
    private fun writeIdentitySecret(b64: String) {
        secrets?.putString(SecretStore.RETICULUM_IDENTITY, b64)
    }
    @Volatile
    var info: BridgeInfo? = null
        private set

    private val _gatewayHealth = MutableStateFlow(GatewayHealth())
    val gatewayHealth: StateFlow<GatewayHealth> get() = _gatewayHealth

    private val _propagationStatus = MutableStateFlow(PropagationNodeStatus())
    val propagationStatus: StateFlow<PropagationNodeStatus> get() = _propagationStatus

    fun reportGatewayUnreachableForTest(host: String, port: Int, reason: String? = tr("Nedostupný", "Unavailable")) {
        _gatewayHealth.value = GatewayHealth(
            host = host,
            port = port,
            state = GatewayHealthState.UNREACHABLE,
            consecutiveFailures = 1,
            lastError = reason,
        )
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val pendingEvents = mutableListOf<BridgeEvent>()
    private val registeredContacts = ConcurrentHashMap<String, String>() // deliveryHash -> publicKeyB64
    private val legacyToPrimaryContact = ConcurrentHashMap<String, String>() // legacy pulse.delivery -> lxmf.delivery

    /** Klíč kontaktu pro příjem: do vlastní schránky nebo po přímém linku může psát i kontakt, který tu jinak není. */
    private fun contactKey(hash: String): String? = registeredContacts[hash] ?: root?.contactKey(hash)
    private fun primaryOf(hash: String): String = legacyToPrimaryContact[hash] ?: root?.primaryOf(hash) ?: hash
    private val localPeerMap = ConcurrentHashMap<String, String>() // deliveryHash -> "http://ip:port"
    internal val routingState = GatewayRoutingState()

    internal sealed interface GetResponse {
        data class Messages(val items: List<Any?>) : GetResponse
        data class Error(val code: Int) : GetResponse
        data object NullOrInvalid : GetResponse
    }

    private data class PendingDeposit(
        val eventId: String,
        val packetHash32: ByteArray,
        val sentAtMs: Long,
        val linkIdHex: String,
        val cacheKey: String,
    )

    private data class PostProofDeposit(
        val eventId: String,
        val linkIdHex: String,
        val cacheKey: String,
        val provedAtMs: Long,
    )

    private val pendingLinkProofs = ConcurrentHashMap<String, PendingDeposit>()
    private val pendingPostProofDeposits = ConcurrentHashMap<String, PostProofDeposit>()
    private val activeLinkPacketDeposits = ConcurrentHashMap<String, MutableList<Pair<String, String>>>() // linkIdHex -> [(eventId, cacheKey)]
    private val cachedPropagationDeposits = ConcurrentHashMap<String, ByteArray>() // cacheKey -> lxd bytes
    private val eventToCacheKeys = ConcurrentHashMap<String, MutableSet<String>>() // eventId -> set of cacheKeys
    private val depositBuildLocks = ConcurrentHashMap<String, Any>()
    @Volatile
    private var postProofGraceOverrideMs: Long? = null
    internal var postProofGraceMs: Long
        get() = postProofGraceOverrideMs ?: computePostProofGraceMs(mailboxes[currentPropagationNode()]?.link)
        set(value) {
            postProofGraceOverrideMs = value
        }

    internal fun computePostProofGraceMs(link: RnsLinkSession?): Long {
        val linkRttMs = link?.linkRttMs ?: 0L
        return maxOf(2_000L, 4L * linkRttMs)
    }

    @Volatile
    private var lastCachePruneMs: Long = 0L
    private val downloadedTransientIds: LinkedHashSet<String> = root?.downloadedTransientIds ?: LinkedHashSet()

    /** Stav schránek podle hashe: vlastní i schránky kontaktů. Zakládá [mailboxSession], uklízí [dropUnusedMailboxes]. */
    private val mailboxes = ConcurrentHashMap<String, MailboxSession>()

    /** Schránky kontaktů (primární deliveryHash -> hashe v pořadí, které kontakt oznámil); jen k ukládání zpráv jemu. */
    private val contactMailboxes = ConcurrentHashMap<String, List<String>>()

    /** Kdy se naposledy vyzvedávalo z které vlastní schránky; přežije zastavení mostu, aby se zálohy neptaly pořád. */
    private val lastInboxSyncAtMs: ConcurrentHashMap<String, Long> = root?.lastInboxSyncAtMs ?: ConcurrentHashMap()

    private val resourceDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val onResourceThread = ThreadLocal<Boolean>()
    // Audit H-8: omezený kanál místo neomezeného spouštění korutin na příchozích RNS Resource rámcích.
    private val resourceWorkLock = Any()
    private val resourceWorkChannel = Channel<() -> Unit>(capacity = 256)
    private var resourceWorkerJob: Job? = null

    private fun ensureResourceWorker() {
        synchronized(resourceWorkLock) {
            if (resourceWorkerJob?.isActive == true) return
            resourceWorkerJob = scope.launch(resourceDispatcher) {
                for (task in resourceWorkChannel) {
                    onResourceThread.set(true)
                    try {
                        task()
                    } catch (t: Throwable) {
                        PLog.e("PulseSync", t) { "Chyba ve frontě RNS Resource workeru" }
                    } finally {
                        onResourceThread.remove()
                    }
                }
            }
        }
    }

    private inline fun <T> runOnResourceDispatcher(crossinline block: () -> T): T {
        if (onResourceThread.get() == true) {
            return block()
        }
        return runBlocking(resourceDispatcher) {
            onResourceThread.set(true)
            try {
                block()
            } finally {
                onResourceThread.remove()
            }
        }
    }

    private fun launchOnResourceDispatcher(block: () -> Unit) {
        ensureResourceWorker()
        if (!resourceWorkChannel.trySend(block).isSuccess) {
            PLog.w("PulseSync") { "Fronta RNS Resource workeru je plná, zahazuji přebytečný rámec" }
        }
    }

    private suspend inline fun <T> withResourceDispatcher(crossinline block: () -> T): T {
        if (onResourceThread.get() == true) {
            return block()
        }
        return withContext(resourceDispatcher) {
            onResourceThread.set(true)
            try {
                block()
            } finally {
                onResourceThread.remove()
            }
        }
    }

    private fun mailboxSession(hash: String): MailboxSession = mailboxes.computeIfAbsent(hash) { h ->
        MailboxSession(h).apply {
            resources.accessGuard = {
                check(onResourceThread.get() == true) {
                    "LinkResourceCoordinator accessed off resourceDispatcher on thread ${Thread.currentThread().name}"
                }
            }
        }
    }

    private fun sessionOfLink(linkIdHex: String): MailboxSession? =
        mailboxes.values.firstOrNull { it.link?.linkIdHex.equals(linkIdHex, ignoreCase = true) }

    /** Stav schránky; navenek se jako [propagationStatus] hlásí jen vlastní schránka, která je právě na řadě. */
    private fun setMailboxStatus(session: MailboxSession, status: PropagationNodeStatus) {
        session.status = status
        if (session.hash == currentPropagationNode()) _propagationStatus.value = status
    }

    /** Schránka, kterou právě zkouší [checkMailbox]; nastavená ještě být nemusí. */
    @Volatile private var checkedMailbox: String? = null

    /** Je [hash] schránka, se kterou právě pracujeme (vlastní zapnutá, nebo schránka některého kontaktu)? */
    private fun isKnownMailbox(hash: String): Boolean =
        hash == checkedMailbox || ownMailboxes().any { it.enabled && it.hash == hash } || contactMailboxes.values.any { hash in it }

    /** Schránky, které uživatel odebral nebo vypnul a žádný kontakt je nepoužívá: spojení zavřít a stav zapomenout. */
    private fun dropUnusedMailboxes() {
        for (session in mailboxes.values) {
            if (isKnownMailbox(session.hash)) continue
            tearDownPropagationLink(session)
            mailboxes.remove(session.hash, session)
        }
    }

    /**
     * Schránky, které kontakt [contactHash] oznámil jako svoje (v párovacím kódu nebo zprávou). Slouží jen k ukládání
     * zpráv jemu; mezi vlastní schránky uživatele se nepřidávají.
     */
    fun setContactMailboxes(contactHash: String, hashes: List<String>) {
        sides.withContact(contactHash).forEach { it.setContactMailboxes(contactHash, hashes) }
        val previous = if (hashes.isEmpty()) contactMailboxes.remove(contactHash) else contactMailboxes.put(contactHash, hashes)
        if (previous.orEmpty() == hashes || !isGatewayOnline) return
        hashes.forEach { requestPathIfNeeded(it) }
    }

    /**
     * Kam uložit zprávu pro [primary], v pořadí pokusů: schránky příjemce (odtud si ji opravdu vyzvedne), pak vlastní
     * (uzly si zprávy mohou předat mezi sebou). Nedávno neúspěšné přijdou na řadu až po ostatních.
     */
    internal fun mailboxTargets(primary: String): List<String> {
        val transport = currentTransport()
        val own = PreferredOrder.usable(ownMailboxes(), transport).map { it.hash }
        val all = (contactMailboxes[primary].orEmpty() + own).filter { it.length == 32 }.distinct()
        val (cooling, ready) = all.partition { mailboxCooldown.isCooling(it) }
        // Na vedlejším serveru mají přednost schránky, které se na něm opravdu ozvaly.
        return (if (root != null) ready.sortedBy { mailboxes[it]?.info == null } else ready) + cooling
    }

    /** Je kam ukládat aspoň někomu: máme vlastní schránku, nebo ji má některý kontakt. */
    fun hasAnyMailbox(): Boolean = hasOwnMailbox() || contactMailboxes.isNotEmpty()

    /** Zprávy pro nás počkají ve vlastní schránce, i když je síť vypnutá. Schránka kontaktu na to nestačí. */
    fun hasOwnMailbox(): Boolean = ownMailboxes().any { it.enabled && it.hash.length == 32 }

    fun hasMailboxFor(destHash: String): Boolean = mailboxTargets(legacyToPrimaryContact[destHash] ?: destHash).isNotEmpty()

    private val bridgeStopped = AtomicBoolean(false)
    private val localServerSemaphore = Semaphore(4)
    private val localServerHosts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun releaseLocalHost(host: String) {
        localServerHosts.computeIfPresent(host) { _, n -> if (n <= 1) null else n - 1 }
    }
    @Volatile
    private var legacyDeliveryHash: String? = null

    /** Info z announce vlastní schránky, která je právě na řadě (R4-8: po změně schránky údaje té předchozí neplatí). */
    val propagationNodeInfo: LxmfPropagationNodeInfo?
        get() = mailboxes[currentPropagationNode()]?.info

    /** Sekvenční fronta událostí (R4-8): HANDED / FAILED / zprávy se doručí v pořadí vzniku. */
    private val eventDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** eventId → FAILED emitovaný během aktuálního pokusu o odeslání (pozdní HANDED se pak neemituje). */
    /** C-05: kdy naposledy přišla od brány nějaká data (nebo kdy se spojení navázalo). */
    @Volatile
    private var lastGatewayInboundMs = 0L
    private val failedDuringSend = ConcurrentHashMap<String, Boolean>()
    /** C-02: uzel uložení potvrdil (STORED) dřív, než odesílající vlákno došlo k HANDED; ten se pak už nehlásí. */
    private val storedDuringSend = ConcurrentHashMap<String, Boolean>()

    /** Průběh ukládání jedné zprávy do schránek; zapomene se po uložení nebo konečném stavu. */
    private class DepositProgress {
        /** C-03: kolikrát po sobě která schránka zrušila přenos (RESOURCE_RCL). */
        val cancels = ConcurrentHashMap<String, Int>()
        /** Schránky, které zprávu odmítly; zkouší se další v pořadí. */
        val refusedBy: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val cacheKeys = ConcurrentHashMap<String, String>()
        @Volatile var hasAlternative = false
    }
    private val depositProgress = ConcurrentHashMap<String, DepositProgress>()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var localServerSocket: ServerSocket? = null
    private var localServerJob: Job? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var nsdBurstJob: Job? = null
    // Bezpečnostní audit M2/M3: náhodné jméno mDNS služby, mapa služba -> ověřený kontakt, cache párových klíčů.
    @Volatile
    private var lanServiceName: String? = null
    private val lanServiceToPeer = ConcurrentHashMap<String, String>()
    // Osmý audit (36): vydaný klíč je neměnný a nikdy se nenuluje, viz LanPairKeyCache.
    private val lanPairKeys = LanPairKeyCache()
    // Telefony z mDNS, které zatím nešlo ověřit jako kontakt; znovu se zkusí s novým kontaktem (viz LanPendingPeers).
    internal val lanPendingPeers = LanPendingPeers()
    private val lanPendingRetry = CoalescingTrigger({ block -> scope.launch { block() } }) { retryPendingLanPeers() }
    // Nonce našich vlastních dotazů: když se dotaz vrátí na náš server (např. přejmenovaná služba), neodpovídat tagy.
    private val ownWhoNonces: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Klíč výplně odpovědi /pulse4/who pro chvíli, kdy identita ještě není načtená (jinak se odvozuje od ní).
    private val lanDecoyFallbackKey: ByteArray by lazy { ByteArray(32).also { SecureRandom().nextBytes(it) } }
    /** Celková lhůta jednoho příchozího spojení místního serveru; mění ji jen test. */
    @Volatile
    internal var lanServerDeadlineMs: Long = LAN_SERVER_DEADLINE_MS
    // Bezpečnostní audit M5: vlastní RNS ratchety (nejnovější první) a poslední ratchety kontaktů z jejich announce.
    @Volatile
    private var ownRatchets: List<RnsRatchets.Key> = emptyList()
    private val ownRatchetsLock = Any()
    private val peerRatchets: ConcurrentHashMap<String, PeerRatchet> = root?.peerRatchets ?: ConcurrentHashMap()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val networkWakeSignal = Channel<Unit>(Channel.CONFLATED)

    /** Někdo chce spojení hned a pokus o něj ještě nezačal. */
    @Volatile
    private var connectRequested = false

    /** Server, ke kterému se právě navazuje spojení. */
    @Volatile
    private var attemptKey: String? = null

    @Volatile
    private var tcpSocket: Socket? = null
    @Volatile
    private var tcpWriter: OutputStream? = null
    private var tcpJob: Job? = null
    /**
     * Generace TCP klienta brány. Každé spuštění/zastavení ji zvýší; dobíhající starý job (zrušený při změně uzlu)
     * v `finally` neuklízí sdílený stav (propagation link, routing, čekající /get), pokud mezitím vznikla novější
     * generace – jinak by zbořil právě navázané nové spojení (audit C-19).
     */
    private val gatewayGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile
    var isGatewayOnline = false
        private set
    val gatewayTransportId: ByteArray?
        get() = routingState.gatewayTransportId

    @Volatile
    internal var rawPacketSenderOverride: ((ByteArray) -> Boolean)? = null

    private var ed25519PrivKey: Ed25519PrivateKeyParameters? = null
    private var x25519PrivKey: X25519PrivateKeyParameters? = null
    private val nsdResolveLock = Any()
    private val nsdResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var nsdResolving = false
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    var onEventReceived: ((BridgeEvent) -> Unit)? = null
    var onLocalPeerDiscovered: ((String) -> Unit)? = null
    /** A5-7: Vyvoláno po změně propagation uzlu nebo zvýšení jeho limitu velikosti, aby outbox přeplánoval FAILED_PERMANENT. */
    var onPropagationChanged: (() -> Unit)? = null
    /** H2-01: zpráva od odesílatele mimo kontakty (ověřený pozdrav, nebo jen stopa); zpráva sama se dál zahazuje. */
    var onUnknownSender: ((StrangerMessage) -> Unit)? = null

    fun localPeerHashes(): Set<String> = localPeerMap.keys + nearbyLinks.keys

    /** Ověřená spojení přes Bluetooth, která právě běží (deliveryHash -> spojení); viz [NearbyLink]. */
    private val nearbyLinks = ConcurrentHashMap<String, NearbyLink>()

    /** Párové klíče kontaktů pro vzájemné ověření při předání přes Bluetooth. */
    internal fun nearbyContactKeys(): List<Pair<String, LanPairKey>> =
        primaryContactHashes().mapNotNull { h -> lanPairKeyFor(h)?.let { h to it } }

    /**
     * Po dobu předání jdou zprávy kontaktu ([send]) přes [link], včetně aplikačních ACK. Spojení je šifrované stejnou
     * obálkou E2EE jako ostatní cesty; na režimu sítě nezávisí, protože ho uživatel spustil sám.
     */
    fun attachNearby(link: NearbyLink): Boolean {
        val selfHash = ensureStarted().deliveryHash
        if (!registeredContacts.containsKey(link.peerHash)) return false
        nearbyLinks.put(link.peerHash, link)?.takeIf { it !== link }?.close()
        link.start { body ->
            val msg = decodeIncomingEncryptedEnvelope(body.toString(Charsets.UTF_8), selfHash)
            // Spojení patří jednomu ověřenému kontaktu; obálku od někoho jiného po něm nepřijmout.
            val ok = msg != null && msg.source == link.peerHash
            if (ok) emitEvent(msg!!)
            ok
        }
        return true
    }

    fun detachNearby(link: NearbyLink) {
        nearbyLinks.remove(link.peerHash, link)
        link.close()
    }

    private fun closeNearbyLinks() {
        for (link in nearbyLinks.values.toList()) detachNearby(link)
    }

    fun hasRegisteredContacts(): Boolean = registeredContacts.isNotEmpty()

    internal fun emitEvent(ev: BridgeEvent) {
        if (ev is BridgeEvent.Delivery && ev.state == "FAILED") {
            if (failedDuringSend.size > 4096) failedDuringSend.clear()
            failedDuringSend[ev.eventId] = true
        }
        if (ev is BridgeEvent.Delivery && ev.state == "STORED") {
            if (storedDuringSend.size > 4096) storedDuringSend.clear()
            storedDuringSend[ev.eventId] = true
            depositProgress.remove(ev.eventId)
        }
        root?.let { return it.emitEvent(ev) }
        val handler = onEventReceived
        if (handler != null) {
            // Jedna sekvenční fronta: pořadí emitování = pořadí zpracování (FAILED nepředběhne HANDED).
            scope.launch(eventDispatcher) {
                try {
                    handler(ev)
                } catch (e: Throwable) {
                    PLog.e("PulseSync", e) { "Chyba obsluhy onEventReceived" }
                    synchronized(pendingEvents) { pendingEvents.add(ev) }
                }
            }
        } else {
            synchronized(pendingEvents) { pendingEvents.add(ev) }
        }
    }

    companion object {
        /** Strop pro jednorázový výpočet stampu vlastního announce (běží na pozadí s nízkou prioritou). */
        internal const val ANNOUNCE_STAMP_MAX_MS = 10 * 60_000L
        /** Po neúspěšném výpočtu stampu to další announce zkusí nejdřív za tuto dobu (šetří baterii). */
        internal const val ANNOUNCE_STAMP_RETRY_MS = 30 * 60_000L
        const val HDLC_FLAG = RnsCrypto.HDLC_FLAG
        const val HDLC_ESC = RnsCrypto.HDLC_ESC
        const val HDLC_ESC_MASK = RnsCrypto.HDLC_ESC_MASK
        const val MAX_LOCAL_EVENT_BYTES = 256 * 1024
        const val MAX_LOCAL_HEADER_BYTES = 8 * 1024
        /** Audit 2026-12-23 (10, finding 16): concurrent local-server connections from one LAN address. */
        const val MAX_LOCAL_CONNECTIONS_PER_HOST = 2
        const val MAX_LOCAL_HEADER_LINES = 64
        internal const val LAN_WHO_PATH = "/pulse4/who"
        internal const val LAN_POST_DEADLINE_MS = 15_000L
        internal const val LAN_SERVER_DEADLINE_MS = 10_000L
        internal const val LAN_ACK_HEADER = "X-Pulse4-Ack"
        private val GATEWAY_BACKOFF_MS = longArrayOf(5_000L, 15_000L, 45_000L, 120_000L, 300_000L)
        private const val NSD_BURST_MS = 15_000L

        /** Nejkratší rozestup dalších kol hledání na Wi-Fi vyvolaných příchozí zprávou nebo čekající frontou (C-V04). */
        internal const val LAN_DISCOVERY_MIN_INTERVAL_MS = 2L * 60_000L
        private const val LAN_SEND_ATTEMPTS = 2

        /**
         * Ticho na TCP spojení, po kterém se pošle prázdný HDLC rámec (sonda) a čte se dál. Dřív read timeout
         * (120 s) spojení zavřel, takže se v klidu každé ~2 min znovu připojovalo a posílal announce + path requesty.
         */
        internal const val GATEWAY_IDLE_PROBE_MS = 5L * 60_000L

        /**
         * C-05: rnsd zavře spojení klienta, který ~30 s neodpovídá (TCP_USER_TIMEOUT 24 s + keepalive). Po delším
         * tichu se proto spojení před odesíláním prověří.
         */
        internal const val GATEWAY_STALE_MS = 25_000L
        private const val GATEWAY_PROBE_WAIT_MS = 700L
        private const val GATEWAY_READY_POLL_MS = 25L

        /** C-V02: jak dlouho se fronta odloží, když se spojení s uzlem teprve navazuje (ne 5 minut). */
        internal const val GATEWAY_CONNECTING_RETRY_MS = 15_000L

        /** Spojení kratší než tohle se počítá jako neúspěch, aby rychle padající spojení nepřipojovalo každých 5 s. */
        internal const val GATEWAY_STABLE_SESSION_MS = 60_000L

        /** Nevyužitý link k propagačnímu uzlu se po této době zavře (jinak keepalive budí telefon každých ≤10 s). */
        internal const val PROPAGATION_LINK_IDLE_MS = 2L * 60_000L

        /** Jak dlouho odeslání čeká na přímý link ke kontaktu, když není nastavená schránka (jiná cesta není). */
        internal const val DIRECT_LINK_WAIT_MS = 6_000L

        /** Se schránkou dostane přímý link jen krátký náskok; nestihne-li to, zpráva jde do schránky. */
        internal const val DIRECT_LINK_HEAD_START_MS = 1_500L

        /**
         * Strop „syrového“ paketu pro příjemce se starší verzí aplikace (neumí RNS Link). Víc výchozí TCP rozhraní
         * referenčních uzlů nepřepošle (HW_MTU 16 384 B) a ani pod stropem není doručení zaručené, proto se takový
         * paket nikdy nehlásí jako předaný.
         */
        internal const val LEGACY_DIRECT_MAX_BYTES = 16_384
        private const val FOREIGN_LOG_EVERY = 500L

        /** Hlavička HEADER_2 „syrového“ paketu: flags + hops + transport ID + destinace + context. */
        private const val LEGACY_DIRECT_HEADER_BYTES = 35
        private const val HEADER_1_CONTEXT_INDEX = 18
        private const val HEADER_2_CONTEXT_INDEX = 34
        private const val DIRECT_LINK_TICK_MS = 500L

        /**
         * Limit jedné odpovědi `/get` v KB, který klient hlásí uzlu (C-07). Jako `LXMRouter.DELIVERY_LIMIT`: musí
         * pokrýt největší zprávu aplikace (~175 KB), nesmí se odvozovat z limitu uzlu pro synchronizaci mezi uzly.
         */
        internal const val INBOX_TRANSFER_LIMIT_KB = 1000

        /** Jak dlouho smí jedno volání [syncInbox] stahovat další dávky (C-08). */
        internal const val INBOX_SYNC_BUDGET_MS = 20_000L

        /** Po kolika zrušeních přenosu téže události příjemcem se to bere jako trvalé odmítnutí (C-03). */
        internal const val MAX_TRANSFER_CANCELS = 3

        /** Nejdelší čekání jednoho volání na link k propagation uzlu; samotný link čeká podle počtu hopů (C-06). */
        internal const val PROPAGATION_LINK_MAX_WAIT_MS = 20_000L
        private const val PROPAGATION_PATH_WAIT_MS = 6_000L
        private const val PROPAGATION_LINK_RETRY_MS = 30_000L

        /** Jak často se vyzvedává ze záložních schránek, když ta první funguje. */
        internal const val BACKUP_INBOX_SYNC_MS = 30L * 60_000L

        /** Čekání na údaje dosud neznámé schránky před výpočtem stampu a odstup mezi takovými čekáními. */
        /** Schránka bez přijatého announce: výchozí nejnižší cena lxmd (22,5 s tolerancí 3). */
        private const val UNKNOWN_MAILBOX_STAMP_COST = 19.5
        private const val MAILBOX_INFO_WAIT_MS = 3_000L
        private const val MAILBOX_INFO_RETRY_MS = 60_000L

        /** Nejkratší odstup kontrol, jestli už jde vrátit se ze záložního serveru na preferovaný. */
        private const val RELAY_RETURN_CHECK_MS = 60_000L
        private const val NETWORK_RECHECK_MS = 15_000L

        /** Zkouška schránky: čekání na její údaje, počet a odstup dotazů, jestli zprávu nabízí zpátky. */
        private const val MAILBOX_CHECK_WAIT_MS = 10_000L
        private const val MAILBOX_CHECK_ATTEMPTS = 4
        private const val MAILBOX_CHECK_PAUSE_MS = 700L
        private const val MAILBOX_CHECK_TEXT = "Pulse4 mailbox check"
        private const val CONTACT_REACHABLE_MIN_INTERVAL_MS = 30_000L

        /** Odklad fronty příjemce, ke kterému teď nevede žádná cesta (brána ani Wi-Fi nejsou k dispozici). */
        internal const val RECIPIENT_UNREACHABLE_RETRY_MS = 5L * 60_000L

        /** Čekání před dalším pokusem o gateway; [failures] = počet po sobě jdoucích neúspěchů (0 = žádný). */
        internal fun gatewayBackoffMs(failures: Int): Long =
            GATEWAY_BACKOFF_MS[(failures - 1).coerceIn(0, GATEWAY_BACKOFF_MS.lastIndex)]

        /** Nový počet neúspěchů po skončení spojení, které trvalo [sessionMs]. */
        internal fun failuresAfterSession(previousFailures: Int, sessionMs: Long): Int =
            if (sessionMs >= GATEWAY_STABLE_SESSION_MS) 0 else previousFailures + 1

        fun hdlcEscape(data: ByteArray): ByteArray = RnsCrypto.hdlcEscape(data)

        /** Cílový hash ANNOUNCE paketu (malými písmeny) bez ověřování podpisu, `null` u zkráceného paketu. */
        internal fun announceDestinationHex(packet: ByteArray): String? {
            if (packet.isEmpty()) return null
            val headerType = ((packet[0].toInt() and 0xFF) and 0x40) shr 6
            val offset = if (headerType == RnsHeaderType.HEADER_2) 18 else 2
            if (packet.size < offset + 16) return null
            return bytesToHex(packet.copyOfRange(offset, offset + 16)).lowercase()
        }

        fun hdlcUnescape(data: ByteArray): ByteArray = RnsCrypto.hdlcUnescape(data)

        fun hexToBytes(hex: String): ByteArray = RnsCrypto.hexToBytes(hex)

        fun bytesToHex(bytes: ByteArray): String = RnsCrypto.bytesToHex(bytes)

        /**
         * Derives `(lxmf.delivery, pulse.delivery)` destination hashes from a 64-byte Base64 public key (RE-1).
         */
        fun deriveDeliveryHashes(publicKeyB64: String): Pair<String, String> {
            val pubBytes = runCatchingCancellable { Base64.getDecoder().decode(publicKeyB64) }.getOrNull()
                ?: publicKeyB64.toByteArray(Charsets.UTF_8)
            val sha256 = MessageDigest.getInstance("SHA-256")
            val pub64 = if (pubBytes.size >= 64) pubBytes.copyOf(64) else {
                val padded = ByteArray(64)
                System.arraycopy(pubBytes, 0, padded, 0, minOf(pubBytes.size, 64))
                padded
            }
            val identHash = sha256.digest(pub64).copyOf(16)
            val lxmfNameHash = sha256.digest(LxmfCodec.DELIVERY_APP_NAME.toByteArray(Charsets.UTF_8)).copyOf(10)
            val lxmfDestHex = bytesToHex(sha256.digest(lxmfNameHash + identHash).copyOf(16))
            val legacyNameHash = sha256.digest(LxmfCodec.LEGACY_DELIVERY_APP_NAME.toByteArray(Charsets.UTF_8)).copyOf(10)
            val legacyDestHex = bytesToHex(sha256.digest(legacyNameHash + identHash).copyOf(16))
            return lxmfDestHex to legacyDestHex
        }

        fun derivePrimaryDeliveryHash(publicKeyB64: String): String = deriveDeliveryHashes(publicKeyB64).first
    }

    /**
     * Spustí most (idempotentně). Před prvním startem projde branou [beforeStart] mimo zámek mostu,
     * takže se most nikdy nespustí před dokončením startovní migrace (L3).
     */
    fun ensureStarted(): BridgeInfo {
        info?.let { return it }
        beforeStart()
        val bi = ensureStartedLocked()
        // Mimo zámek mostu: posluchač ([BridgeNetworkUsage.onStarted]) může most zase zastavit.
        if (startedSinceNotify.getAndSet(false)) runCatchingCancellable { afterStart?.invoke() }
        return bi
    }

    /** Volá se po každém skutečném startu sítě mostu (i po restartu po [stop]). */
    @Volatile
    var afterStart: (() -> Unit)? = null
    private val startedSinceNotify = AtomicBoolean(false)

    /** Kolik announce z hubu se zahodilo bez ověření podpisu (nikoho z nich neznáme); pro diagnostiku a testy. */
    private val ignoredAnnounceCount = java.util.concurrent.atomic.AtomicLong(0L)
    private val skippedForeign = java.util.concurrent.atomic.AtomicLong(0L)
    internal val ignoredAnnounces: Long get() = ignoredAnnounceCount.get()

    @Synchronized
    private fun ensureStartedLocked(): BridgeInfo {
        info?.let { return it }
        bridgeStopped.set(false)
        if (!scope.isActive) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        pruneDepositCacheIfDue()
        // MulticastLock se nedrží trvale (budí Wi-Fi rádio na každý multicast/broadcast paket a Samsung to hlásí
        // jako spotřebu na pozadí). Bere se jen na dobu krátkého NSD hledání v [startNsd].

        var privateKeyB64 = readIdentitySecret()
        if (privateKeyB64 == null) {
            val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
            privateKeyB64 = Base64.getEncoder().encodeToString(seed)
            writeIdentitySecret(privateKeyB64)
        }

        val privBytes = Base64.getDecoder().decode(privateKeyB64)
        val edPriv = Ed25519PrivateKeyParameters(privBytes, 0)
        val edPub = edPriv.generatePublicKey()
        this.ed25519PrivKey = edPriv

        val xSeed = MessageDigest.getInstance("SHA-256").digest(privBytes)
        val xPriv = X25519PrivateKeyParameters(xSeed, 0)
        this.x25519PrivKey = xPriv
        val xPub = xPriv.generatePublicKey()

        // 64-bajtový veřejný klíč Reticulum (X25519 32B + Ed25519 32B)
        val pubKey64 = xPub.encoded + edPub.encoded
        val publicKeyB64 = Base64.getEncoder().encodeToString(pubKey64)

        // Reticulum Identity Hash (16 bajtů = 128 bitů)
        val sha256 = MessageDigest.getInstance("SHA-256")
        val identHash = sha256.digest(pubKey64).copyOf(16)
        val identityHex = bytesToHex(identHash)

        // Reticulum Destination Hash pro "lxmf.delivery" (16 bajtů = 128 bitů) + legacy "pulse.delivery" pro přechodný příjem
        val nameHash = sha256.digest(LxmfCodec.DELIVERY_APP_NAME.toByteArray(Charsets.UTF_8)).copyOf(10)
        val deliveryHashBytes = sha256.digest(nameHash + identHash).copyOf(16)
        val deliveryHex = bytesToHex(deliveryHashBytes)

        val legacyNameHash = sha256.digest(LxmfCodec.LEGACY_DELIVERY_APP_NAME.toByteArray(Charsets.UTF_8)).copyOf(10)
        legacyDeliveryHash = bytesToHex(sha256.digest(legacyNameHash + identHash).copyOf(16))

        loadOwnRatchets()
        loadPeerRatchets()
        if (root == null) startLocalServer(deliveryHex)

        val bi = BridgeInfo(
            deliveryHash = deliveryHex,
            identityHash = identityHex,
            publicKeyB64 = publicKeyB64,
            localPort = localServerSocket?.localPort
        )
        info = bi

        if (currentNetworkMode().usesLocalNetwork) {
            startNsd(bi.deliveryHash)
        }
        if (root == null) registerWifiCallback(bi.deliveryHash)
        registerDefaultNetworkCallback()

        if (currentNetworkMode().usesGateway) {
            startGatewayClient()
        }
        sides.start()

        startedSinceNotify.set(true)
        return bi
    }

    fun shutdown() = stop()

    @Synchronized
    fun stop() {
        bridgeStopped.set(true)
        sides.stop()
        releaseMulticast()
        stopNsdDiscovery()
        registrationListener?.let { old -> runCatchingCancellable { nsdManager?.unregisterService(old) } }
        registrationListener = null
        synchronized(nsdResolveLock) {
            nsdResolveQueue.clear()
            nsdResolving = false
        }

        val cm = systemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        wifiNetworkCallback?.let { cb -> runCatchingCancellable { cm?.unregisterNetworkCallback(cb) } }
        wifiNetworkCallback = null
        defaultNetworkCallback?.let { cb -> runCatchingCancellable { cm?.unregisterNetworkCallback(cb) } }
        defaultNetworkCallback = null

        // Protistrany přímých linků i propagační uzel se o konci dozvědí, dokud spojení s bránou ještě žije
        // (LINKCLOSE po zavření socketu by se už neodeslal a uzel by link držel do vypršení).
        directLinks.closeAll(sendClose = true)
        for (session in mailboxes.values) closeMailboxLink(session, sendClose = true)
        tcpJob?.cancel()
        gatewayGeneration.incrementAndGet()
        tcpJob = null
        runCatchingCancellable { tcpSocket?.close() }
        tcpSocket = null
        tcpWriter = null
        isGatewayOnline = false
        attemptKey = null
        connectRequested = false
        _gatewayHealth.value = GatewayHealth(state = GatewayHealthState.UNCONFIGURED)

        clearLinkTracking(emitFailures = false)
        for (session in mailboxes.values) {
            clearResourceCoordinator(session, emitFailures = false)
            session.cancelPendingGet()
        }
        routingState.onConnectionChanged(clearEndpoint = true)

        localServerJob?.cancel()
        localServerJob = null
        runCatchingCancellable { localServerSocket?.close() }
        localServerSocket = null

        closeNearbyLinks()
        localPeerMap.clear()
        lanPendingPeers.clear()
        info = null
        scope.cancel()
    }

    private fun registerWifiCallback(selfHash: String) {
        if (wifiNetworkCallback != null) return
        val cm = systemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (currentNetworkMode().usesLocalNetwork) {
                    startNsd(selfHash)
                }
                networkWakeSignal.trySend(Unit)
            }
            override fun onLost(network: Network) {
                localPeerMap.clear()
                lanServiceToPeer.clear()
                // Adresy zapamatované z této sítě v jiné síti patří jiným zařízením: neptat se jich.
                lanPendingPeers.clear()
                // Nová síť = nové náhodné jméno služby, aby se zařízení nedalo sledovat napříč sítěmi.
                lanServiceName = null
                releaseMulticast()
            }
        }
        wifiNetworkCallback = cb
        runCatchingCancellable { cm.registerNetworkCallback(req, cb) }
    }

    private fun registerDefaultNetworkCallback() {
        if (defaultNetworkCallback != null) return
        val cm = systemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            // C-10: změna výchozí sítě sama TCP spojení s bránou neruší, proto se transport ID brány nemaže
            // (maže se s koncem spojení); jen se povolí nové dotazy na cestu.
            override fun onAvailable(network: Network) {
                routingState.onNetworkChanged()
                scope.launch { runCatchingCancellable { onDefaultNetworkChanged() } }
                networkWakeSignal.trySend(Unit)
            }
            override fun onLost(network: Network) {
                routingState.onNetworkChanged()
            }
        }
        defaultNetworkCallback = cb
        runCatchingCancellable { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun acquireMulticast() {
        if (multicastLock?.isHeld == true) return
        val wifi = systemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock("pulse4-sync").apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseMulticast() {
        runCatchingCancellable {
            multicastLock?.let { lock ->
                lock.setReferenceCounted(false)
                if (lock.isHeld) lock.release()
            }
        }
        multicastLock = null
    }

    /** Spustí lokální mikro-server pro přímý přenos po místní Wi-Fi síti. */
    private fun startLocalServer(selfHash: String) {
        if (localServerSocket != null) return
        try {
            val server = ServerSocket(0)
            localServerSocket = server
            localServerJob = scope.launch {
                while (!server.isClosed) {
                    try {
                        val socket = server.accept()
                        // Bezpečnostní audit M4: obsluhovat jen místní síť (privátní IPv4/ULA, případně adb forward).
                        val remote = socket.inetAddress
                        if (remote == null || !(remote.isLoopbackAddress || isPrivateLanAddress(remote))) {
                            runCatchingCancellable { socket.close() }
                            continue
                        }
                        // Audit 2026-12-23 (10, finding 16): one LAN host holds at most one of the few slots, so it
                        // cannot keep the deliveries of the other contacts on this network out.
                        val host = remote.hostAddress.orEmpty()
                        if (localServerHosts.merge(host, 1, Int::plus)!! > MAX_LOCAL_CONNECTIONS_PER_HOST) {
                            releaseLocalHost(host)
                            runCatchingCancellable { socket.close() }
                            continue
                        }
                        if (!localServerSemaphore.tryAcquire()) {
                            releaseLocalHost(host)
                            runCatchingCancellable { socket.close() }
                            continue
                        }
                        scope.launch {
                            try {
                                handleLocalSocket(socket, selfHash)
                            } finally {
                                localServerSemaphore.release()
                                releaseLocalHost(host)
                            }
                        }
                    } catch (e: Exception) {
                        break
                    }
                }
            }
            PLog.i("PulseSync") { "Lokální server spuštěn na portu ${server.localPort}" }
        } catch (e: Exception) {
            PLog.w("PulseSync") { "Nelze spustit lokální server: ${e.message}" }
        }
    }

    private fun readHttpLine(input: InputStream, maxBytes: Int = MAX_LOCAL_HEADER_BYTES): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (baos.size() >= maxBytes) throw IllegalArgumentException("HTTP header line exceeds $maxBytes bytes")
                baos.write(b)
            }
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun handleLocalSocket(socket: Socket, selfHash: String) {
        try {
            // Audit M-4: celkový monotonní deadline na celé spojení (ochrana proti Slowloris).
            val deadlineNs = System.nanoTime() + lanServerDeadlineMs * 1_000_000L
            fun refreshSoTimeout(): Boolean {
                val remMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remMs <= 0) return false
                socket.soTimeout = remMs
                return true
            }
            if (!refreshSoTimeout()) return
            // Šestý audit (9): lhůta se hlídá u každého čtení. Dřív se čekání nastavovalo jen před každým řádkem, takže
            // hlavička posílaná po bajtech držela jedno ze čtyř míst serveru celé hodiny.
            val input = DeadlineInputStream(socket, socket.getInputStream(), deadlineNs)
            val out: OutputStream = socket.getOutputStream()
            var totalHeaderBytes = 0
            var headerLines = 0
            val requestLine = readHttpLine(input, MAX_LOCAL_HEADER_BYTES) ?: return
            totalHeaderBytes += requestLine.length + 2
            val parts = requestLine.split(' ')
            val isWho = parts.size >= 3 && parts[1] == LAN_WHO_PATH
            if (parts.size < 3 || parts[0] != "POST" || (parts[1] != "/pulse4/sync" && !isWho) || !parts[2].startsWith("HTTP/1.")) {
                val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            var contentLength = 0
            var line = if (refreshSoTimeout()) readHttpLine(input, MAX_LOCAL_HEADER_BYTES - totalHeaderBytes) else null
            while (line != null && line.isNotEmpty()) {
                headerLines++
                totalHeaderBytes += line.length + 2
                if (headerLines > MAX_LOCAL_HEADER_LINES || totalHeaderBytes > MAX_LOCAL_HEADER_BYTES) {
                    val resp = "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.flush()
                    return
                }
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = lower.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                if (!refreshSoTimeout()) return
                line = readHttpLine(input, MAX_LOCAL_HEADER_BYTES - totalHeaderBytes)
            }
            if (contentLength <= 0 || (isWho && contentLength != LanPeerAuth.NONCE_HEX_LEN)) {
                val resp = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            if (contentLength > MAX_LOCAL_EVENT_BYTES) {
                val resp = "HTTP/1.1 413 Payload Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                if (!refreshSoTimeout()) return
                val r = input.read(buf, read, contentLength - read)
                if (r == -1) break
                read += r
            }
            if (read != contentLength) {
                val resp = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            val body = String(buf, 0, read, Charsets.UTF_8)
            if (isWho) {
                out.write(buildWhoResponse(body, LanPeerAuth.endpointKey(socket.localAddress.address, socket.localPort)))
                out.flush()
                return
            }
            val sender = processIncomingEncryptedEnvelope(body, selfHash)
            // C-V04: kontakt nás na Wi-Fi našel, my jeho adresu neznáme (naše hledání dávno skončilo): hledat znovu.
            if (sender != null && !localPeerMap.containsKey(sender)) {
                requestLanDiscoveryBurst()
                lanPendingRetry.fire()
            }
            val ackTag = sender?.let { lanPairKeyFor(it) }?.ackTag(buf)
            val resp = if (sender != null && ackTag != null) {
                "HTTP/1.1 200 OK\r\n$LAN_ACK_HEADER: $ackTag\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            } else if (sender != null) {
                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            } else {
                "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            }
            out.write(resp.toByteArray(Charsets.UTF_8))
            out.flush()
        } catch (e: Exception) {
            PLog.w("PulseSync") { "Chyba obsluhy lokálního spojení: ${e.message}" }
        } finally {
            runCatchingCancellable { socket.close() }
        }
    }

    /** Publikuje a vyhledává _pulse4._tcp služby v lokální Wi-Fi přes Android NSD (mDNS). */
    @Synchronized
    private fun startNsd(selfHash: String, discoveryOnly: Boolean = false) {
        val server = localServerSocket ?: return
        val port = server.localPort
        val nsd = systemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = nsd
        // C-V04: další kolo hledání nesmí znovu registrovat vlastní službu (ostatní by nás na chvíli „ztratili“).
        val keepRegistration = discoveryOnly && registrationListener != null

        discoveryListener?.let { old -> runCatchingCancellable { nsd.stopServiceDiscovery(old) } }
        if (!keepRegistration) registrationListener?.let { old -> runCatchingCancellable { nsd.unregisterService(old) } }
        synchronized(nsdResolveLock) {
            nsdResolveQueue.clear()
            nsdResolving = false
        }

        // Bezpečnostní audit M3: žádná trvalá adresa v mDNS, jen náhodné jméno pro tuto relaci.
        val ownServiceName = lanServiceName ?: LanPeerAuth.randomServiceName().also { lanServiceName = it }
        val serviceInfo = NsdServiceInfo().apply {
            serviceType = "_pulse4._tcp"
            serviceName = ownServiceName
            setPort(port)
        }

        if (!keepRegistration) {
            registrationListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    // NSD může jméno při kolizi upravit; pamatujeme si skutečné, abychom neobjevovali sami sebe.
                    serviceInfo.serviceName?.let { lanServiceName = it }
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            runCatchingCancellable { nsd.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener) }
        }

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceType.contains("_pulse4") && info.serviceName != lanServiceName) {
                    synchronized(nsdResolveLock) {
                        if (nsdResolveQueue.size < 64) {
                            nsdResolveQueue.addLast(info)
                        }
                    }
                    drainNsdResolveQueue(nsd, selfHash)
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                lanPendingPeers.forget(serviceInfo.serviceName)
                lanServiceToPeer.remove(serviceInfo.serviceName)?.let { lostHash ->
                    localPeerMap.remove(lostHash)
                }
            }
        }
        // MulticastLock jen po dobu hledání: mDNS odpovědi ostatních zařízení musí projít filtrem Wi-Fi čipu.
        acquireMulticast()
        runCatchingCancellable { nsd.discoverServices("_pulse4._tcp", NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
        nsdBurstJob?.cancel()
        nsdBurstJob = scope.launch {
            delay(NSD_BURST_MS)
            stopNsdDiscovery()
        }
    }

    @Synchronized
    private fun stopNsdDiscovery() {
        nsdBurstJob?.cancel()
        nsdBurstJob = null
        releaseMulticast()
        val nsd = nsdManager ?: return
        discoveryListener?.let { old -> runCatchingCancellable { nsd.stopServiceDiscovery(old) } }
        discoveryListener = null
    }

    private val lastLanDiscoveryBurstMs = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * C-V04: hledání na Wi-Fi běží jen 15 s po startu nebo připojení k síti, takže telefon, který už na síti byl,
     * později příchozí kontakt nenajde. Tohle spustí další krátké kolo hledání (nejvýš jednou za
     * [LAN_DISCOVERY_MIN_INTERVAL_MS]); vlastní ohlášení se nemění.
     * @return `true`, když se kolo hledání spustilo.
     */
    internal fun requestLanDiscoveryBurst(nowMs: Long = System.currentTimeMillis()): Boolean {
        val selfHash = info?.deliveryHash
        if (selfHash == null || !currentNetworkMode().usesLocalNetwork) return false
        val last = lastLanDiscoveryBurstMs.get()
        val due = last == 0L || nowMs - last >= LAN_DISCOVERY_MIN_INTERVAL_MS
        if (!due || !lastLanDiscoveryBurstMs.compareAndSet(last, nowMs)) return false
        scope.launch { runCatchingCancellable { startNsd(selfHash, discoveryOnly = true) } }
        return true
    }

    /**
     * C-V04: v režimu jen místní Wi-Fi není jiná cesta. Když fronta čeká na kontakt, jehož adresu na Wi-Fi
     * neznáme, zkusí ho pump na začátku běhu znovu najít.
     */
    fun discoverLocalPeersFor(recipients: Collection<String>): Boolean {
        if (currentNetworkMode() != NetworkMode.LOCAL_ONLY) return false
        val missing = recipients.any { r ->
            val primary = legacyToPrimaryContact[r] ?: r
            registeredContacts.containsKey(primary) && !localPeerMap.containsKey(primary)
        }
        return missing && requestLanDiscoveryBurst()
    }

    /** Režim bez místní sítě: přestat se na Wi-Fi ohlašovat i hledat a zapomenout tam nalezené telefony. */
    @Synchronized
    private fun stopLocalNetworkPresence() {
        stopNsdDiscovery()
        registrationListener?.let { old -> runCatchingCancellable { nsdManager?.unregisterService(old) } }
        registrationListener = null
        synchronized(nsdResolveLock) {
            nsdResolveQueue.clear()
            nsdResolving = false
        }
        // Jen telefony nalezené přes mDNS; ručně zaregistrované endpointy (registerLocalPeer) zůstávají.
        for (peerHash in lanServiceToPeer.values.toList()) localPeerMap.remove(peerHash)
        lanServiceToPeer.clear()
        lanPendingPeers.clear()
    }

    /** Návrat do režimu s místní sítí za běhu: ohlášení a hledání se obnoví hned, ne až po restartu aplikace. */
    private fun resumeLocalNetworkPresence() {
        val selfHash = info?.deliveryHash ?: return
        if (registrationListener == null) startNsd(selfHash)
    }

    /**
     * Telefon nalezený na Wi-Fi. Bez jediného kontaktu se mu nic neposílá a jen se zapamatuje; nepovedené ověření
     * (protistrana nás ještě nemá) taky. Kontakt musí prokázat znalost párového klíče (audit M2, challenge-response).
     */
    internal fun onLanServiceResolved(endpoint: LanPendingPeers.Endpoint, selfHash: String) {
        if (registeredContacts.isEmpty()) {
            lanPendingPeers.remember(endpoint)
            return
        }
        scope.launch { identifyAndAcceptLanPeer(endpoint, selfHash) }
    }

    private fun identifyAndAcceptLanPeer(found: LanPendingPeers.Endpoint, selfHash: String, sighted: Boolean = true) {
        val peerHash = identifyLanPeer(found.host, found.port)
        if (peerHash == null) {
            // Jen čerstvý nález z hledání; nepovedený opakovaný pokus stáří položky neobnovuje (jinak by nevypršela
            // nikdy a vrátila by se i služba, která mezitím ze sítě zmizela).
            if (sighted) lanPendingPeers.remember(found)
            return
        }
        lanPendingPeers.forget(found.serviceName)
        val full = !localPeerMap.containsKey(peerHash) && localPeerMap.size >= LanPendingPeers.MAX_LAN_PEERS
        if (peerHash != selfHash && !full) acceptLanPeer(found, peerHash)
    }

    private fun acceptLanPeer(found: LanPendingPeers.Endpoint, peerHash: String) {
        val hostPart = if (':' in found.host) "[${found.host}]" else found.host
        val endpoint = "http://$hostPart:${found.port}"
        lanServiceToPeer[found.serviceName] = peerHash
        val prev = localPeerMap.put(peerHash, endpoint)
        if (prev != endpoint) {
            onLocalPeerDiscovered?.invoke(peerHash)
        }
    }

    /** Nový kontakt nebo zpráva od kontaktu bez známé adresy: dosud neověřené telefony z Wi-Fi zkusit znovu. */
    private suspend fun retryPendingLanPeers() {
        val selfHash = info?.deliveryHash ?: return
        if (!currentNetworkMode().usesLocalNetwork || registeredContacts.isEmpty()) return
        LanPendingPeers.retryAll(lanPendingPeers.snapshot()) { identifyAndAcceptLanPeer(it, selfHash, sighted = false) }
    }

    private fun drainNsdResolveQueue(nsd: NsdManager, selfHash: String) {
        val next = synchronized(nsdResolveLock) {
            if (nsdResolving || nsdResolveQueue.isEmpty()) return
            nsdResolving = true
            nsdResolveQueue.removeFirst()
        }
        runCatchingCancellable {
            @Suppress("DEPRECATION")
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(nsdResolveLock) { nsdResolving = false }
                    drainNsdResolveQueue(nsd, selfHash)
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    runCatchingCancellable {
                        val inetAddr = serviceInfo.host
                        val host = inetAddr?.hostAddress
                        val peerPort = serviceInfo.port
                        val serviceName = serviceInfo.serviceName
                        // Audit M-3: jen privátní LAN IP (RFC1918/ULA; zákaz loopback/link-local).
                        val isAllowedLanHost = inetAddr != null && isPrivateLanAddress(inetAddr)
                        if (isAllowedLanHost && !host.isNullOrBlank() && peerPort in 1..65535 && serviceName != lanServiceName) {
                            onLanServiceResolved(LanPendingPeers.Endpoint(serviceName, host, peerPort), selfHash)
                        }
                    }
                    synchronized(nsdResolveLock) { nsdResolving = false }
                    drainNsdResolveQueue(nsd, selfHash)
                }
            })
        }.onFailure {
            synchronized(nsdResolveLock) { nsdResolving = false }
            drainNsdResolveQueue(nsd, selfHash)
        }
    }

    /**
     * [announceSec] je 5B časová značka announce (RNS random hash), ze kterého ratchet pochází; 0 = neznámá (starý
     * záznam). Audit 2026-12 (5): starší announce už uložený ratchet nepřepíše.
     */
    private class PeerRatchet(val pub32: ByteArray, val receivedSec: Long, val announceSec: Long = 0L)

    @Serializable
    private data class StoredPeerRatchet(val dest: String, val pub: String, val at: Long, val ts: Long = 0L)

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    private fun peerRatchetFile(): java.io.File? =
        runCatchingCancellable { java.io.File(resolveFilesDir(), "rns_peer_ratchets.json") }.getOrNull()

    private fun loadOwnRatchets() {
        if (root != null) return
        synchronized(ownRatchetsLock) {
            if (ownRatchets.isNotEmpty()) return
            val stored = runCatchingCancellable { secrets?.get(SecretStore.RNS_RATCHETS) }.getOrNull()
            ownRatchets = stored?.let { RnsRatchets.decode(it).also { _ -> stored.fill(0) } } ?: emptyList()
            rotateOwnRatchetsIfDueLocked()
        }
    }

    /** Aktuální vlastní ratchet; při announce se otočí, pokud uplynul interval (RNS `rotate_ratchets`). */
    private fun currentOwnRatchet(): RnsRatchets.Key? {
        if (root != null) return root.currentOwnRatchet()
        return synchronized(ownRatchetsLock) {
            rotateOwnRatchetsIfDueLocked()
            ownRatchets.firstOrNull()
        }
    }

    private fun ratchetRing(): List<RnsRatchets.Key> = root?.ratchetRing() ?: ownRatchets

    private fun rotateOwnRatchetsIfDueLocked() {
        val (ring, changed) = RnsRatchets.rotateIfDue(ownRatchets, nowSec())
        if (!changed) return
        ownRatchets = ring
        val encoded = RnsRatchets.encode(ring)
        try {
            secrets?.put(SecretStore.RNS_RATCHETS, encoded)
        } catch (e: Exception) {
            PLog.w("PulseSync") { "Uložení RNS ratchetů selhalo (${e.javaClass.simpleName})" }
        } finally {
            encoded.fill(0)
        }
    }

    private fun ownRatchetPrivForId(ridHex: String): ByteArray? {
        val id = runCatchingCancellable { hexToBytes(ridHex) }.getOrNull() ?: return null
        return RnsRatchets.findById(ratchetRing(), id)?.priv32?.copyOf()
    }

    /** Uloží ratchet z ověřeného announce kontaktu; announce ověřil podpis i hash destinace. */
    private fun rememberPeerRatchet(destLower: String, pubKey64: ByteArray, ratchetPub32: ByteArray, announceSec: Long) {
        val known = registeredContacts[destLower] ?: return
        val knownPub = runCatchingCancellable { Base64.getDecoder().decode(known) }.getOrNull()
        if (knownPub == null || !knownPub.contentEquals(pubKey64)) return
        val now = nowSec()
        val update = synchronized(peerRatchets) {
            val prev = peerRatchets[destLower]
            when (val decision = RnsRatchets.peerRatchetUpdate(prev?.pub32, prev?.announceSec ?: 0L, ratchetPub32, announceSec, now)) {
                null -> false
                else -> {
                    peerRatchets[destLower] = PeerRatchet(ratchetPub32.copyOf(), decision, announceSec.coerceAtLeast(0L))
                    true
                }
            }
        }
        if (update) persistPeerRatchets()
    }

    /** Ratchet kontaktu, pokud je dost čerstvý; jinak null a šifruje se na statický klíč identity. */
    private fun freshPeerRatchet(destHash: String): ByteArray? {
        val primary = legacyToPrimaryContact[destHash] ?: destHash
        val r = peerRatchets[primary] ?: return null
        val age = nowSec() - r.receivedSec
        return if (age in 0..RnsRatchets.PEER_RATCHET_MAX_AGE_SEC) r.pub32 else null
    }

    private fun loadPeerRatchets() {
        if (root != null) return
        val f = peerRatchetFile() ?: return
        if (!f.exists()) return
        runCatchingCancellable {
            json.decodeFromString<List<StoredPeerRatchet>>(f.readText()).forEach { r ->
                val pub = Base64.getDecoder().decode(r.pub)
                if (pub.size == 32 && r.dest.length == 32) peerRatchets.putIfAbsent(r.dest, PeerRatchet(pub, r.at, r.ts))
            }
        }
    }

    private fun persistPeerRatchets() {
        if (root != null) return root.persistPeerRatchets()
        val f = peerRatchetFile() ?: return
        val list = peerRatchets.entries.map { (dest, r) ->
            StoredPeerRatchet(dest, Base64.getEncoder().encodeToString(r.pub32), r.receivedSec, r.announceSec)
        }
        runCatchingCancellable {
            synchronized(peerRatchets) {
                val tmp = java.io.File(f.parentFile, "${f.name}.tmp")
                tmp.writeText(json.encodeToString(list))
                if (!tmp.renameTo(f)) {
                    f.delete()
                    tmp.renameTo(f)
                }
            }
        }
    }

    /** Primární (lxmf.delivery) hashe kontaktů, bez legacy aliasů. */
    private fun primaryContactHashes(): List<String> =
        registeredContacts.keys.filter { !legacyToPrimaryContact.containsKey(it) }

    /**
     * Párový LAN klíč s kontaktem. Osmý audit (36): volající s ním umí jen spočítat tag, nic mu ho pod rukama
     * nezmění, a dostane ho jen pro klíč, pod kterým je kontakt právě registrovaný ([LanPairKeyCache]).
     */
    private fun lanPairKeyFor(contactHash: String): LanPairKey? {
        val primary = legacyToPrimaryContact[contactHash] ?: contactHash
        val xPriv = x25519PrivKey ?: return null
        return lanPairKeys.get(primary, xPriv, { registeredContacts[primary] }) { contactKey ->
            BridgeEnvelopeCrypto.decodePeerKeys64(contactKey)?.let { pub ->
                runCatchingCancellable { LanPeerAuth.pairKey(xPriv, pub.x25519Pub32) }.getOrNull()
            }
        }
    }

    /**
     * Odpověď na `/pulse4/who`: HMAC tag pro každý kontakt nad nonce klienta, doplněný výplní na pevný počet tagů
     * a v náhodném pořadí, aby odpověď neprozradila počet kontaktů (šestý audit, nález 10).
     */
    private fun buildWhoResponse(nonceHex: String, endpointKey: String): ByteArray {
        if (!LanPeerAuth.isValidNonceHex(nonceHex) || nonceHex in ownWhoNonces) {
            return "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8)
        }
        val tags = primaryContactHashes()
            .shuffled(SecureRandom())
            .take(LanPeerAuth.MAX_TAGS)
            .mapNotNull { h -> lanPairKeyFor(h)?.whoTagBound(nonceHex, endpointKey) }
        val decoyKey = x25519PrivKey?.let { LanPeerAuth.decoyKey(it) } ?: lanDecoyFallbackKey
        val body = LanPeerAuth.whoResponseBody(tags, decoyKey, nonceHex, endpointKey).toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        return header.toByteArray(Charsets.UTF_8) + body
    }

    /** Zeptá se objeveného peeru, kým je; vrací hash kontaktu jen při platném tagu. */
    private fun identifyLanPeer(host: String, port: Int): String? = runCatchingCancellable {
        // Audit 2026-12 (4): the tag must be bound to the address we connect to, not just to the nonce.
        val endpointKey = LanPeerAuth.endpointKey(
            java.net.InetAddress.getByName(host.removePrefix("[").removeSuffix("]")).address,
            port,
        )
        val nonce = LanPeerAuth.newNonceHex()
        ownWhoNonces.add(nonce)
        val response = try {
            lanHttpPost(host, port, LAN_WHO_PATH, nonce.toByteArray(Charsets.UTF_8), maxBodyBytes = 8 * 1024)
        } finally {
            ownWhoNonces.remove(nonce)
        }
        val (status, _, body) = response ?: return null
        if (status != 200) return null
        val offered = LanPeerAuth.parseTags(body.toString(Charsets.UTF_8))
        if (offered.isEmpty()) return null
        primaryContactHashes().firstOrNull { contact ->
            val key = lanPairKeyFor(contact) ?: return@firstOrNull false
            val expected = key.whoTagBound(nonce, endpointKey)
            offered.any { LanPeerAuth.tagsEqual(expected, it) }
        }
    }.getOrNull()

    /** Minimální HTTP/1.1 POST přes raw socket; vrací (status, hlavičky malými písmeny, tělo). */
    private fun lanHttpPost(
        host: String,
        port: Int,
        path: String,
        body: ByteArray,
        maxBodyBytes: Int = 0,
    ): Triple<Int, Map<String, String>, ByteArray>? {
        val hostHeader = if (':' in host && !host.startsWith("[")) "[$host]" else host
        val header = "POST $path HTTP/1.1\r\nHost: $hostHeader:$port\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            // Audit 2026-12 (4): an overall deadline for the whole exchange, so a peer that trickles its answer one
            // byte at a time cannot hold the send (and its gateway fallback) for longer than LAN_POST_DEADLINE_MS.
            val deadlineNs = System.nanoTime() + LAN_POST_DEADLINE_MS * 1_000_000L
            // Audit 2026-12-23 (10, finding 30): writes have no socket timeout, so a peer that stops reading would hold
            // the send for ever. The socket is closed at the deadline whatever step it is in.
            val watchdog = lanPostWatchdog.schedule({ runCatchingCancellable { socket.close() } }, LAN_POST_DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            try {
                socket.soTimeout = 8_000
                socket.connect(InetSocketAddress(host.removePrefix("[").removeSuffix("]"), port), 5_000)
                val out = socket.getOutputStream()
                out.write(header)
                out.write(body)
                out.flush()
                val input = DeadlineInputStream(socket, socket.getInputStream(), deadlineNs)
                val statusLine = readHttpLine(input, 1024) ?: return null
                val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: return null
                val headers = HashMap<String, String>()
                var lines = 0
                while (true) {
                    val line = readHttpLine(input, MAX_LOCAL_HEADER_BYTES) ?: break
                    if (line.isEmpty()) break
                    if (++lines > MAX_LOCAL_HEADER_LINES) return null
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len < 0 || len > maxBodyBytes) return Triple(status, headers, ByteArray(0))
                val buf = ByteArray(len)
                var read = 0
                while (read < len) {
                    val r = input.read(buf, read, len - read)
                    if (r == -1) break
                    read += r
                }
                return Triple(status, headers, buf.copyOf(read))
            } finally {
                watchdog.cancel(false)
            }
        }
    }

    private val lanPostWatchdog: java.util.concurrent.ScheduledExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lan-post-watchdog").apply { isDaemon = true } }
    }

    private fun isPrivateLanAddress(addr: java.net.InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return false
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            return addr.isSiteLocalAddress
        }
        // IPv6 ULA (fc00::/7)
        if (bytes.size == 16) {
            val first = bytes[0].toInt() and 0xFE
            return first == 0xFC
        }
        return false
    }

    /** Manuální registrace peer endpointu (užitečné při spojení emulátor-telefon bez mDNS) */
    fun registerLocalPeer(destHash: String, endpointUrl: String) {
        localPeerMap[destHash] = endpointUrl
        PLog.i("PulseSync") { "Manuálně zaregistrován peer endpoint: $destHash -> $endpointUrl" }
    }

    fun clearLocalPeers() {
        localPeerMap.clear()
        PLog.i("PulseSync") { "Vyčištěna tabulka lokálních peerů" }
    }

    /**
     * Připraví spojení s internetovým uzlem před odesíláním (volá pump na začátku běhu), nejdéle [maxWaitMs]:
     *  - C-V02: po studeném startu nebo během znovupřipojení počká, až se rozdělané spojení naváže, místo aby
     *    se fronta hned odložila jako „uzel nedostupný“;
     *  - C-05: spojení, po kterém dlouho nic nepřišlo (Doze: server ho mezitím zavřel a jeho FIN se k nám
     *    nedostal), prověří zápisem prázdného rámce; mrtvé spojení zápis shodí a hned se naváže nové.
     * @return `true`, když je spojení s uzlem k dispozici.
     */
    fun awaitGatewayReady(maxWaitMs: Long, isCancelled: () -> Boolean = { false }): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        // Spojení se všemi servery se navazují souběžně, tady se na ně jen čeká.
        sides.all().forEach { it.wakeConnection() }
        val ready = awaitOwnGateway(maxWaitMs, isCancelled)
        return sides.all().fold(ready) { any, side -> side.awaitOwnGateway(deadline - System.currentTimeMillis(), isCancelled) || any }
    }

    private fun wakeConnection() {
        if (isGatewayOnline) return
        connectRequested = true
        networkWakeSignal.trySend(Unit)
    }

    private fun awaitOwnGateway(maxWaitMs: Long, isCancelled: () -> Boolean): Boolean {
        if (!currentNetworkMode().usesGateway || !hasRelayServer()) return isGatewayOnline
        val deadline = System.currentTimeMillis() + maxWaitMs
        if (isGatewayOnline && System.currentTimeMillis() - lastGatewayInboundMs > GATEWAY_STALE_MS) {
            probeQuietGatewaySocket()
            val probeDeadline = minOf(deadline, System.currentTimeMillis() + GATEWAY_PROBE_WAIT_MS)
            while (isGatewayOnline && System.currentTimeMillis() < probeDeadline && !isCancelled()) Thread.sleep(GATEWAY_READY_POLL_MS)
            if (isGatewayOnline) lastGatewayInboundMs = System.currentTimeMillis()
        }
        if (!isGatewayOnline) wakeConnection() else reannounceIfDue()
        // Po delším výpadku je stav UNREACHABLE i ve chvíli, kdy vyžádaný pokus teprve začíná; bez čekání na něj by se
        // fronta odložila o 5 minut, i když se spojení za okamžik naváže.
        while (!isGatewayOnline && System.currentTimeMillis() < deadline && !isCancelled() &&
            (connectRequested || attemptKey != null || _gatewayHealth.value.state == GatewayHealthState.CONNECTING)
        ) {
            Thread.sleep(GATEWAY_READY_POLL_MS)
        }
        return isGatewayOnline
    }

    /** Prázdný rámec (samotný HDLC_FLAG) rnsd ignoruje; na spojení, které server už zavřel, vrátí síť RST. */
    private fun probeQuietGatewaySocket() {
        val writer = tcpWriter ?: return
        val socket = tcpSocket ?: return
        try {
            synchronized(writer) {
                writer.write(byteArrayOf(HDLC_FLAG))
                writer.flush()
            }
        } catch (e: java.io.IOException) {
            PLog.i("PulseSync") { "Spojení s bránou je mrtvé (${e.javaClass.simpleName}), navazuji nové" }
            runCatchingCancellable { socket.close() }
        }
    }

    /** Spustí klientské spojení k Reticulum TCP uzlu v internetu */
    @Synchronized
    fun startGatewayClient() {
        val relay = pickRelay()
        if (!hasRelayServer()) {
            tcpJob?.cancel()
            gatewayGeneration.incrementAndGet()
            runCatchingCancellable { teardownGatewaySessionState() }
            val oldSocket = tcpSocket
            tcpSocket = null
            tcpWriter = null
            isGatewayOnline = false
            attemptKey = null
            routingState.onConnectionChanged(clearEndpoint = true)
            _gatewayHealth.value = GatewayHealth(state = GatewayHealthState.UNCONFIGURED)
            runCatchingCancellable { oldSocket?.close() }
            return
        }
        if (tcpJob?.isActive == true &&
            isGatewayOnline &&
            tcpSocket?.isConnected == true &&
            tcpSocket?.isClosed == false &&
            relay != null && routingState.isSameGatewayEndpoint(relay.host, relay.port)
        ) {
            return
        }

        tcpJob?.cancel()
        gatewayGeneration.incrementAndGet()
        val oldSocket = tcpSocket
        tcpSocket = null
        tcpWriter = null
        isGatewayOnline = false
        // Stav starého spojení uklidit hned a synchronně; jeho dobíhající job už to po změně generace neudělá.
        runCatchingCancellable { teardownGatewaySessionState() }
        routingState.onConnectionChanged()
        _gatewayHealth.value = if (relay != null) relayHealth(relay, GatewayHealthState.CONNECTING) else noAllowedRelayHealth()
        runCatchingCancellable { oldSocket?.close() }

        val gen = gatewayGeneration.incrementAndGet()
        tcpJob = scope.launch {
            var failures = 0
            while (isActive && gatewayGeneration.get() == gen) {
                // Pořadí uživatele: první server povolený na této síti, který nedávno neselhal.
                val target = pickRelay()
                if (target == null) {
                    _gatewayHealth.value = noAllowedRelayHealth()
                    awaitNetwork()
                    continue
                }
                val host = target.host
                val port = target.port
                if (routingState.onGatewayEndpointSelected(host, port) && failures > 0) {
                    _gatewayHealth.value = relayHealth(target, GatewayHealthState.CONNECTING)
                }
                if (!hasActiveNetwork(host)) {
                    _gatewayHealth.value = GatewayHealth(
                        host = host,
                        port = port,
                        state = GatewayHealthState.UNREACHABLE,
                        consecutiveFailures = failures,
                        lastError = tr("Čeká na síť", "Waiting for the network"),
                    )
                    awaitNetwork()
                    continue
                }
                var currentSocket: Socket? = null
                var wasConnectedThisAttempt = false
                var connectedAtMs = 0L
                var returnWatch: Job? = null
                val returning = AtomicBoolean(false)
                try {
                    PLog.i("PulseSync") { "Připojování k Reticulum gateway $host:$port..." }
                    val s = Socket()
                    currentSocket = s
                    s.tcpNoDelay = true
                    s.keepAlive = true
                    s.soTimeout = GATEWAY_IDLE_PROBE_MS.toInt()
                    attemptKey = target.key
                    connectRequested = false
                    s.connect(InetSocketAddress(host, port), 6000)
                    wasConnectedThisAttempt = true
                    // Server se ozval: dřívější neúspěch už neplatí ani po pozdějším záměrném odpojení.
                    relayCooldown.markOk(target.key)
                    connectedAtMs = System.currentTimeMillis()
                    // C-04: connect() nejde zrušit. Spojení, které mezitím nahradil nový výběr uzlu, se nesmí
                    // zveřejnit: přepsalo by živé spojení a jeho úklid by ho pak nechal „offline“.
                    val published = synchronized(this@ReticulumBridge) {
                        val current = isActive && gatewayGeneration.get() == gen
                        if (current) {
                            tcpSocket = s
                            tcpWriter = s.getOutputStream()
                            lastGatewayInboundMs = connectedAtMs
                            isGatewayOnline = true
                            attemptKey = null
                        }
                        current
                    }
                    if (!published) return@launch
                    _gatewayHealth.value = GatewayHealth(host = host, port = port, state = GatewayHealthState.ONLINE)
                    PLog.i("PulseSync") { "Úspěšně připojeno k Reticulum gateway $host:$port" }

                    returnWatch = scope.launch { returnToPreferredRelay(target, s, returning) }

                    // Odešli úvodní Announce paket a Path Request pro schránky (vlastní i kontaktů) a registrované kontakty
                    ownAnnounceSchedule.onConnected()
                    sendRnsAnnounce()
                    val mailboxHashes = PreferredOrder.usable(ownMailboxes(), currentTransport()).map { it.hash } + contactMailboxes.values.flatten()
                    for (hash in mailboxHashes.distinct()) {
                        if (hash.length == 32) requestPathIfNeeded(hash, force = true)
                    }
                    for (contactDest in registeredContacts.keys) {
                        if (!legacyToPrimaryContact.containsKey(contactDest)) {
                            requestPathIfNeeded(contactDest, force = true)
                        }
                    }

                    val inputStream = s.getInputStream()
                    val frameBuffer = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    val maxFrameBytes = 1024 * 1024
                    var discardUntilFlag = false
                    while (isActive && !s.isClosed) {
                        val read = try {
                            inputStream.read(buf)
                        } catch (idle: SocketTimeoutException) {
                            // Ticho není chyba: místo zavření a nového připojení jen ověřit, že spojení žije.
                            // Prázdný rámec (samotný HDLC_FLAG) protistrana (rnsd) ignoruje; mrtvé spojení zápis shodí.
                            val out = s.getOutputStream()
                            synchronized(out) {
                                out.write(byteArrayOf(HDLC_FLAG))
                                out.flush()
                            }
                            reannounceIfDue()
                            continue
                        }
                        if (read == -1) break
                        lastGatewayInboundMs = System.currentTimeMillis()
                        reannounceIfDue(lastGatewayInboundMs)
                        for (i in 0 until read) {
                            val b = buf[i]
                            if (b == HDLC_FLAG) {
                                if (discardUntilFlag) {
                                    discardUntilFlag = false
                                    frameBuffer.reset()
                                } else if (frameBuffer.size() > 0) {
                                    val frame = frameBuffer.toByteArray()
                                    frameBuffer.reset()
                                    val unescaped = hdlcUnescape(frame)
                                    try {
                                        handleIncomingRnsPacket(unescaped, dispatchResourceAsync = true)
                                    } catch (t: Throwable) {
                                        PLog.e("PulseSync", t) { "Chyba zpracování příchozího RNS paketu" }
                                    }
                                }
                            } else if (discardUntilFlag) {
                                // Zahodit zbytek příliš velkého rámce až do dalšího HDLC_FLAG.
                            } else if (frameBuffer.size() < maxFrameBytes) {
                                frameBuffer.write(b.toInt())
                            } else {
                                // Ochrana proti přetečení paměti při poškozeném streamu (RNS 1.5 bounded deframer)
                                frameBuffer.reset()
                                discardUntilFlag = true
                            }
                        }
                    }
                } catch (e: Exception) {
                    val replaced = gatewayGeneration.get() != gen
                    if (replaced) {
                        // C-04: nahrazené spojení stav nového spojení nepřepisuje.
                    } else if (wasConnectedThisAttempt) {
                        // Běžné odpojení běžící relace (např. Doze / změna Wi-Fi) – nepovažovat hned za neexistující uzel
                        _gatewayHealth.value = GatewayHealth(host = host, port = port, state = GatewayHealthState.CONNECTING)
                    } else {
                        failures++
                        if (failures >= 3) {
                            _gatewayHealth.value = GatewayHealth(
                                host = host,
                                port = port,
                                state = GatewayHealthState.UNREACHABLE,
                                consecutiveFailures = failures,
                                lastError = e.message ?: tr("Spojení se nezdařilo", "The connection failed"),
                            )
                        }
                    }
                    // Zavření socketu aplikací (síť nikdo nepotřebuje, jiný server) skončí ve čtení stejnou výjimkou jako výpadek.
                    if (replaced) {
                        PLog.i("PulseSync") { "Spojení s Reticulum gateway ukončila aplikace" }
                    } else {
                        PLog.w("PulseSync") { "Chyba Reticulum gateway spojení (${e.javaClass.simpleName})" }
                    }
                } finally {
                    returnWatch?.cancel()
                    synchronized(this@ReticulumBridge) {
                        if (tcpSocket === currentSocket) {
                            isGatewayOnline = false
                            tcpSocket = null
                            tcpWriter = null
                        }
                    }
                    // Starší generace (nahrazená novým spojením) sdílený stav nového spojení nesmí bořit.
                    if (gatewayGeneration.get() == gen) {
                        attemptKey = null
                        teardownGatewaySessionState()
                    }
                    runCatchingCancellable { currentSocket?.close() }
                }
                // Spojení ukončila aplikace sama (síť nikdo nepotřebuje, jiný server): server neselhal.
                if (gatewayGeneration.get() != gen) return@launch
                if (wasConnectedThisAttempt) {
                    // Stabilní relace backoff nuluje; spojení, které hned spadne (i čistým EOF), ho naopak zvyšuje.
                    failures = failuresAfterSession(failures, System.currentTimeMillis() - connectedAtMs)
                }
                if (returning.get()) {
                    // Záložní server se neporouchal, jen se vracíme na preferovaný.
                    failures = 0
                    continue
                }
                if (failures > 0 && hasActiveNetwork(host)) {
                    relayCooldown.markFailed(target.key)
                    // Další server v pořadí se zkusí hned; prodleva je až mezi celými koly.
                    if (pickRelay()?.let { relayCooldown.isCooling(it.key) } == false) continue
                }
                val backoffMs = gatewayBackoffMs(failures)
                withTimeoutOrNull(backoffMs) {
                    networkWakeSignal.receive()
                }
            }
        }
    }

    /**
     * Čeká na změnu sítě, ale občas se podívá i sám: ohlášení nové sítě přijde někdy dřív, než ji systém vydává za
     * aktivní, a další už nepřijde. Vyžádaný pokus tím skončil, síť není.
     */
    private suspend fun awaitNetwork() {
        connectRequested = false
        withTimeoutOrNull(NETWORK_RECHECK_MS) { networkWakeSignal.receive() }
    }

    private fun closeMailboxLink(session: MailboxSession, sendClose: Boolean) {
        session.keepaliveJob?.cancel()
        session.keepaliveJob = null
        synchronized(session.linkLock) {
            session.link?.let { link ->
                if (sendClose) link.buildLinkClosePacket()?.let { sendRawRnsPacket(it) }
                link.close()
            }
            session.link = null
            session.connecting = false
        }
    }

    private fun relayHealth(relay: RelayServer, state: GatewayHealthState) = GatewayHealth(host = relay.host, port = relay.port, state = state)

    /** Servery jsou nastavené, ale žádný se nesmí použít na síti, na které telefon právě je. */
    private fun noAllowedRelayHealth() = GatewayHealth(state = GatewayHealthState.UNREACHABLE, lastError = tr("Čeká na povolenou síť", "Waiting for an allowed network"))

    /**
     * Dokud běží záložní server [current], občas ověří servery před ním v pořadí. Jakmile některý odpovídá a nic se
     * nepřenáší, ukončí spojení [socket] a hlavní smyčka se připojí k preferovanému.
     */
    private suspend fun returnToPreferredRelay(current: RelayServer, socket: Socket, returning: AtomicBoolean) {
        while (!socket.isClosed) {
            val better = PreferredOrder.usable(relayServers(), currentTransport()).takeWhile { it.key != current.key }
            if (better.isEmpty()) {
                // Na této síti není lepší volba; na jiné (Wi-Fi místo mobilních dat) být může, i když spojení přečká.
                relayReturnSignal.receive()
                continue
            }
            val now = System.currentTimeMillis()
            val waitMs = better.minOf { (relayCooldown.failedUntilMs(it.key) ?: now) - now }
            delay(maxOf(waitMs, relayReturnCheckMs))
            if (hasTransferInProgress()) continue
            val ready = better.firstOrNull { !relayCooldown.isCooling(it.key) } ?: continue
            if (testNodeConnection(ready.host, ready.port).reachable) {
                PLog.i("PulseSync") { "Preferovaný server ${ready.key} zase odpovídá, vracím se ze zálohy ${current.key}" }
                returning.set(true)
                runCatchingCancellable { socket.close() }
                return
            }
            relayCooldown.markFailed(ready.key)
        }
    }

    @Volatile
    internal var relayReturnCheckMs = RELAY_RETURN_CHECK_MS

    /** Změnila se síť, takže se může smět použít jiný server. */
    private val relayReturnSignal = Channel<Unit>(Channel.CONFLATED)

    private fun hasTransferInProgress(): Boolean =
        pendingLinkProofs.isNotEmpty() || pendingPostProofDeposits.isNotEmpty() || mailboxes.values.any { it.hasPendingGet() } ||
            runOnResourceDispatcher { mailboxes.values.any { it.resources.activeOutboundCount() + it.resources.activeInboundCount() > 0 } }

    /** Čím je telefon připojený; rozhoduje o serverech a schránkách omezených na Wi-Fi nebo mobilní data. */
    @Volatile
    internal var transportOverride: (() -> CurrentTransport)? = null

    private fun currentTransport(): CurrentTransport {
        if (root != null) return root.currentTransport()
        transportOverride?.let { return it() }
        val cm = systemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return CurrentTransport.UNKNOWN
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities) ?: return CurrentTransport.NONE
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                CurrentTransport.WIFI_LIKE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> CurrentTransport.CELLULAR
            else -> CurrentTransport.UNKNOWN
        }
    }

    /**
     * Telefon přešel na jinou síť: dřívější neúspěchy už neplatí a server povolený jen na té předchozí se nesmí dál
     * používat. Spojení, které zůstává první volbou, se nechává být (C-10).
     */
    internal fun onDefaultNetworkChanged() {
        relayCooldown.clear()
        mailboxCooldown.clear()
        relayReturnSignal.trySend(Unit)
        if (!isGatewayOnline || !currentNetworkMode().usesGateway) return
        val active = _gatewayHealth.value
        val stillAllowed = PreferredOrder.usable(relayServers(), currentTransport()).any { it.host == active.host && it.port == active.port }
        if (!stillAllowed) startGatewayClient()
    }

    /**
     * Stav položek seznamů pro obrazovku Připojení: která se používá, které nedávno selhaly, ke které se právě
     * připojuje a které se na současné síti použít nesmějí.
     */
    data class EndpointUse(
        val activeKey: String?,
        val failedKeys: Set<String>,
        val connectingKey: String? = null,
        val waitingKeys: Set<String> = emptySet(),
    )

    private fun <T : PreferredEndpoint> waitingForNetwork(items: List<T>): Set<String> {
        val transport = currentTransport()
        return items.filter { transport == CurrentTransport.NONE || !it.network.allows(transport) }.mapTo(HashSet()) { it.key }
    }

    fun relayUse(): EndpointUse {
        val health = _gatewayHealth.value
        val servers = relayServers()
        val active = servers.firstOrNull { it.host == health.host && it.port == health.port && isGatewayOnline }
        val failed = servers.map { it.key }.filterTo(HashSet()) { relayCooldown.isCooling(it) }
        return EndpointUse(active?.key, failed, attemptKey, waitingForNetwork(servers))
    }

    fun mailboxUse(): EndpointUse {
        val own = ownMailboxes()
        val active = currentPropagationNode().takeIf { it.isNotEmpty() && isGatewayOnline && !mailboxCooldown.isCooling(it) }
        return EndpointUse(active, own.map { it.hash }.filterTo(HashSet()) { mailboxCooldown.isCooling(it) }, waitingKeys = waitingForNetwork(own))
    }

    /** Úklid stavu vázaného na jedno TCP spojení s bránou; volá jen aktuální generace klienta. */
    private fun teardownGatewaySessionState() {
        for (session in mailboxes.values) {
            closeMailboxLink(session, sendClose = false)
            session.retryAtMs = 0L
        }
        clearLinkTracking(emitFailures = true, failureReason = "LINK_CLOSED")
        for (session in mailboxes.values) clearResourceCoordinator(session, emitFailures = true, failureReason = "LINK_CLOSED")
        directLinks.closeAll(sendClose = false)
        for (session in mailboxes.values) session.cancelPendingGet()
        routingState.onConnectionChanged(clearEndpoint = true)
    }

    private fun hasActiveNetwork(host: String): Boolean {
        if (host == "127.0.0.1" || host.equals("localhost", ignoreCase = true)) return true
        val cm = systemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    internal fun handleIncomingRnsPacketForTest(packet: ByteArray) {
        try {
            handleIncomingRnsPacket(packet, dispatchResourceAsync = false)
        } catch (t: Throwable) {
            PLog.e("PulseSync", t) { "Chyba testovacího zpracování RNS paketu" }
        }
    }

    private fun isResourceLinkContext(contextByte: Byte): Boolean = when (contextByte) {
        RnsContext.RESOURCE,
        RnsContext.RESOURCE_ADV,
        RnsContext.RESOURCE_REQ,
        RnsContext.RESOURCE_HMU,
        RnsContext.RESOURCE_ICL,
        RnsContext.RESOURCE_RCL -> true
        else -> false
    }

    /**
     * Announce, který stojí za ověření: známá schránka (naše i kontaktu), registrovaný kontakt (i jeho legacy cíl) nebo cíl, na
     * jehož cestu jsme se nedávno ptali. Nic jiného z announce nečteme (viz zpracování níže).
     */
    private fun isAnnounceRelevant(destLower: String): Boolean =
        isKnownMailbox(destLower) ||
            registeredContacts.containsKey(destLower) ||
            legacyToPrimaryContact.containsKey(destLower) ||
            routingState.wasPathRequested(destLower)

    /** Ověřený announce vlastní schránky nebo schránky kontaktu: limity, cena stampu a dostupnost. */
    private fun onMailboxAnnounce(session: MailboxSession, parsed: ParsedRnsAnnounce) {
        // Audit M-7: odmítnout starší / přehrátý PN announce (monotónní 5B timestamp z randomHash).
        val prevSec = session.lastAnnounceSec
        if (prevSec != null && parsed.announceTimestampSec > 0L && parsed.announceTimestampSec < prevSec) return
        val info = LxmfCodec.parsePropagationAnnounceAppData(parsed.appData) ?: return
        val prevInfo = session.info
        if (prevInfo != null && info.timebaseSec > 0L && prevInfo.timebaseSec > 0L && info.timebaseSec < prevInfo.timebaseSec) return
        if (parsed.announceTimestampSec > 0L) session.lastAnnounceSec = parsed.announceTimestampSec
        session.info = info
        val prevMaxBytes = prevInfo?.maxDepositBytes()
        val newMaxBytes = info.maxDepositBytes()
        if (prevMaxBytes != null && (newMaxBytes == null || newMaxBytes > prevMaxBytes)) {
            runCatchingCancellable { (root ?: this).onPropagationChanged?.invoke() }
        }
        val effectiveCost = effectiveRequiredStampCost(session)
        if (effectiveCost > LxmfStamper.MAX_ACCEPTABLE_STAMP_COST) {
            setMailboxStatus(session, unusableStampCost(effectiveCost))
            mailboxCooldown.markFailed(session.hash)
        } else {
            mailboxCooldown.markOk(session.hash)
            if (session.status.state == PropagationAccessState.UNUSABLE_STAMP_COST) {
                setMailboxStatus(session, PropagationNodeStatus(state = PropagationAccessState.UNKNOWN, stampCost = ceil(effectiveCost).toInt()))
            }
        }
        PLog.i("PulseSync") {
            "Aktualizováno info LXMF propagation uzlu: accepting=${info.acceptingMessages}, stampCost=${info.stampCost}, transferLimit=${info.perTransferLimitKb}KB, syncLimit=${info.perSyncLimitKb}KB"
        }
    }

    private fun unusableStampCost(cost: Double) = PropagationNodeStatus(
        state = PropagationAccessState.UNUSABLE_STAMP_COST,
        detail = tr(
            "Požadovaná cena stampu ($cost) překračuje limit ${LxmfStamper.MAX_ACCEPTABLE_STAMP_COST}",
            "The requested stamp cost ($cost) exceeds the limit ${LxmfStamper.MAX_ACCEPTABLE_STAMP_COST}",
        ),
        stampCost = ceil(cost).toInt(),
    )

    private fun handleIncomingRnsPacket(packet: ByteArray, dispatchResourceAsync: Boolean = false) {
        if (packet.size < 19) return
        val flags = packet[0].toInt() and 0xFF
        val headerType = (flags and 0x40) shr 6

        val packetType = flags and 0x03
        if (packetType == RnsPacketType.ANNOUNCE) {
            // Úspora baterie: veřejný hub přeposílá announce všech cílů v síti (i desítky za minutu). Ověření podpisu
            // Ed25519 je drahé, a tak se ověřují jen announce cílů, které nás zajímají; ostatní se zahodí hned.
            val announcedDest = announceDestinationHex(packet)
            if (announcedDest != null && (packet[1].toInt() == 0 || !hasOwnMailbox()) && heardMailboxes.wants(packet, announcedDest)) {
                RnsAnnounceParser.parse(packet)?.takeIf { it.verified }?.let {
                    val server = _gatewayHealth.value
                    heardMailboxes.note(it, packet[1].toInt() and 0xFF, RelayServer(server.host, server.port).key)
                }
            }
            if (announcedDest == null || !isAnnounceRelevant(announcedDest)) {
                ignoredAnnounceCount.incrementAndGet()
                return
            }
            val parsed = RnsAnnounceParser.parse(packet)
            if (parsed != null && parsed.verified) {
                val destLower = parsed.destinationHash.lowercase()
                val mailbox = destLower.takeIf(::isKnownMailbox)?.let(::mailboxSession)
                // Audit H-9: gatewayTransportId nastavíme jen z kryptograficky ověřeného HEADER_2 ANNOUNCE
                // známé schránky nebo registrovaného kontaktu, a po dobu TCP spojení ho zamkneme.
                if (headerType == RnsHeaderType.HEADER_2 && packet.size >= 18 &&
                    routingState.gatewayTransportId == null &&
                    (mailbox != null || registeredContacts.containsKey(destLower))
                ) {
                    val tId = packet.copyOfRange(2, 18)
                    if (routingState.updateGatewayTransportId(tId)) {
                        PLog.i("PulseSync") { "Zjištěno ověřené Transport ID internetové brány: ${bytesToHex(tId)}" }
                    }
                }
                routingState.recordDiscoveredDestination(destLower, parsed.publicKey64, parsed.linkCost)
                ownAnnounceSchedule.onAnnounceReceived(destLower)
                if (mailbox != null) {
                    mailbox.hops = packet[1].toInt() and 0xFF
                    mailbox.retryAtMs = 0L
                }
                parsed.ratchetPub32?.let { rememberPeerRatchet(destLower, parsed.publicKey64, it, parsed.announceTimestampSec) }
                if (registeredContacts.containsKey(destLower)) {
                    onContactAnnounce(destLower, packet, headerType, dispatchResourceAsync)
                }
                if (mailbox != null) onMailboxAnnounce(mailbox, parsed)
            }
            return
        }

        val destHex: String
        val contextByte: Byte
        val payload: ByteArray

        if (headerType == RnsHeaderType.HEADER_2) { // HEADER_2 (transport-routed paket s 16B transport_id)
            if (packet.size < 35) return
            val destBytes = packet.copyOfRange(18, 34)
            destHex = bytesToHex(destBytes)
            contextByte = packet[34]
            payload = packet.copyOfRange(35, packet.size)
        } else { // HEADER_1 (přímý 1-hop paket)
            val destBytes = packet.copyOfRange(2, 18)
            destHex = bytesToHex(destBytes)
            contextByte = packet[18]
            payload = packet.copyOfRange(19, packet.size)
        }

        if (isDirectLinkPacket(packetType, destHex)) {
            dispatchDirectLinkWork(dispatchResourceAsync) {
                directLinks.handlePacket(packet, packetType, destHex, contextByte, payload)
            }
            return
        }

        if (packetType == RnsPacketType.PROOF) { // PROOF (0x03: LRPROOF nebo packet proof)
            val session = sessionOfLink(destHex)
            val link = session?.link
            if (session != null && link != null) {
                if (contextByte == RnsContext.LRPROOF) {
                    val rttPkt = link.handleLinkProof(payload)
                    if (rttPkt != null) {
                        sendRawRnsPacket(rttPkt)
                        startPropagationKeepalive(session, link)
                        PLog.i("PulseSync") { "RNS Link k LXMF uzlu aktivní (id=${link.linkIdHex}, mtu=${link.negotiatedMtu})" }
                    }
                } else if (contextByte == RnsContext.NONE && payload.size >= 96) {
                    val pktHashHex = bytesToHex(payload.copyOfRange(0, 32))
                    // Audit 2026-12-22 (9, finding 12): the waiting entry goes only once its proof has been verified. A forged
                    // proof used to take it away, and with it the STORED event and the PROOF_TIMEOUT retry.
                    val pending = pendingLinkProofs[pktHashHex]
                    if (pending != null && pending.linkIdHex == link.linkIdHex && link.verifyPacketProof(payload, pending.packetHash32) &&
                        pendingLinkProofs.remove(pktHashHex, pending)
                    ) {
                        removeActivePacketDeposit(link.linkIdHex, pending.eventId)
                        // C-V05: uložený deposit se nemaže. Opakování po 6 h pošle stejné bajty, které uzel pozná
                        // jako duplikát; maže se až po aplikačním ACK nebo konečném stavu (purgeDepositCache).
                        emitEvent(BridgeEvent.Delivery(pending.eventId, "STORED", null))
                    }
                } else if (contextByte == RnsContext.RESOURCE_PRF) {
                    val handlePrf = {
                        try {
                            handleInboundResourceProof(session, link, contextByte, payload)
                        } catch (t: Throwable) {
                            PLog.e("PulseSync", t) { "Chyba zpracování RESOURCE_PRF" }
                        }
                    }
                    if (dispatchResourceAsync) {
                        launchOnResourceDispatcher { handlePrf() }
                    } else {
                        runOnResourceDispatcher { handlePrf() }
                    }
                }
            }
            return
        }

        if (packetType != RnsPacketType.DATA) return // LINKREQUEST / jiné řídicí pakety

        val session = sessionOfLink(destHex)
        val activeLink = session?.link
        if (session != null && activeLink != null) {
            if (contextByte == RnsContext.KEEPALIVE) { // KEEPALIVE (0xFA) - nešifrovaný
                if (payload.size == 1 && (payload[0] == 0xFF.toByte() || payload[0] == 0xFE.toByte())) {
                    activeLink.touchInbound()
                    if (payload[0] == 0xFF.toByte()) {
                        activeLink.buildKeepaliveResponsePacket()?.let { sendRawRnsPacket(it) }
                    }
                }
                return
            }
            if (contextByte == RnsContext.LINKCLOSE) { // LINKCLOSE (0xFC) - jen po dešifrování a ověření link_id
                val handleClose = {
                    try {
                        if (activeLink.verifyAndHandleLinkClose(payload)) {
                            tearDownPropagationLink(session, activeLink, remoteClosed = true)
                        }
                    } catch (t: Throwable) {
                        PLog.e("PulseSync", t) { "Chyba zpracování LINKCLOSE" }
                    }
                }
                if (dispatchResourceAsync) {
                    launchOnResourceDispatcher { handleClose() }
                } else {
                    runOnResourceDispatcher { handleClose() }
                }
                return
            }
            if (isResourceLinkContext(contextByte)) {
                val pktHash = runCatchingCancellable { RnsCrypto.packetHash(packet) }.getOrNull()
                val handleRes = {
                    try {
                        // Audit H-6: na link schránky přijímat jen odpovědi na /get (adv.isResponse == true).
                        val (consumedResource, completedResource) = session.resources.handleLinkData(
                            link = activeLink,
                            contextByte = contextByte,
                            rawPayload = payload,
                            packetHash = pktHash,
                            allowUnsolicitedDirectInbound = false,
                            onFailure = { handleResourceFailure(session, it) },
                            sendPacket = ::sendRawRnsPacket,
                        )
                        if (consumedResource) {
                            completedResource?.let { handleCompletedInboundResource(session, it) }
                        }
                    } catch (t: Throwable) {
                        PLog.e("PulseSync", t) { "Chyba zpracování RNS Resource paketu" }
                    }
                }
                if (dispatchResourceAsync) {
                    launchOnResourceDispatcher { handleRes() }
                } else {
                    runOnResourceDispatcher { handleRes() }
                }
                return
            }
            val decrypted = activeLink.decryptLinkPayload(payload, enforceReplayProtection = true) ?: return
            handlePropagationLinkPayload(session, activeLink, contextByte, decrypted)
            return
        }

        val selfHash = info?.deliveryHash ?: return
        val legacyHash = legacyDeliveryHash
        if (destHex.equals(selfHash, ignoreCase = true) ||
            (legacyHash != null && destHex.equals(legacyHash, ignoreCase = true))
        ) {
            val body = String(payload, Charsets.UTF_8)
            PLog.i("PulseSync") { "Příchozí RNS DATA paket určen pro naši adresu ($destHex, len=${payload.size}), předávám k dešifrování..." }
            processIncomingEncryptedEnvelope(body, selfHash)
        } else {
            // Na sdíleném uzlu jich chodí tisíce denně; po jednom by z logu Diagnostiky vytlačily všechno ostatní.
            val skipped = skippedForeign.incrementAndGet()
            if (skipped % FOREIGN_LOG_EVERY == 1L) PLog.d("PulseSync") { "Přeskočen RNS paket pro jinou adresu: $destHex (naše=$selfHash), od spuštění $skipped" }
        }
    }

    private fun handleInboundResourceProof(session: MailboxSession, link: RnsLinkSession, contextByte: Byte, payload: ByteArray) {
        val resProof = session.resources.handleProof(
            contextByte = contextByte,
            payload = payload,
            onFailure = { handleResourceFailure(session, it) },
            sendPacket = ::sendRawRnsPacket,
        ) ?: return
        val cacheKey = depositProgress[resProof.eventId]?.cacheKeys?.get(session.hash).orEmpty()
        val postProof = PostProofDeposit(
            eventId = resProof.eventId,
            linkIdHex = link.linkIdHex,
            cacheKey = cacheKey,
            provedAtMs = System.currentTimeMillis(),
        )
        pendingPostProofDeposits[resProof.resourceHashHex] = postProof
        val graceMs = postProofGraceOverrideMs ?: computePostProofGraceMs(link)
        if (graceMs <= 0L) {
            pendingPostProofDeposits.remove(resProof.resourceHashHex)
            if (link.state == RnsLinkSession.State.ACTIVE && session.link === link) {
                emitEvent(BridgeEvent.Delivery(resProof.eventId, "STORED", null))
            }
        } else {
            scope.launch {
                delay(graceMs)
                val stillPending = pendingPostProofDeposits.remove(resProof.resourceHashHex) ?: return@launch
                val currentLink = session.link
                if (currentLink != null &&
                    currentLink === link &&
                    currentLink.linkIdHex == stillPending.linkIdHex &&
                    currentLink.state == RnsLinkSession.State.ACTIVE
                ) {
                    emitEvent(BridgeEvent.Delivery(stillPending.eventId, "STORED", null))
                }
            }
        }
    }

    private fun parseGetResponseValue(raw: Any?): GetResponse {
        return when (raw) {
            is Number -> GetResponse.Error(raw.toInt())
            is List<*> -> GetResponse.Messages(raw)
            else -> GetResponse.NullOrInvalid
        }
    }

    /** Předá odpověď na `/get` čekajícímu volání, když patří k jeho požadavku. */
    private fun completePendingGet(session: MailboxSession, requestId: ByteArray?, response: GetResponse) {
        val matched = synchronized(session.getLock) {
            val expectedId = session.pendingGetRequestId
            val matches = expectedId != null && requestId != null && MessageDigest.isEqual(expectedId, requestId)
            if (matches) {
                session.pendingGetRequestId = null
                session.pendingGetResponse?.complete(response)
                session.pendingGetResponse = null
            }
            matches
        }
        if (matched) runOnResourceDispatcher { session.resources.clearPendingResponse(requestId) }
    }

    private fun handleCompletedInboundResource(session: MailboxSession, result: LinkResourceCoordinator.ResourceInboundResult) {
        if (result.isResponse) {
            val decoded = runCatchingCancellable { MsgPack.decode(result.data).first }.getOrNull()
            val decodedList = decoded as? List<*>
            val embeddedReqId = (decodedList?.takeIf { it.size == 2 && it[0] is ByteArray }?.get(0)) as? ByteArray
            val actualId = result.requestId ?: embeddedReqId
            val payloadValue: Any? = if (decodedList != null && decodedList.size == 2 && decodedList[0] is ByteArray) {
                decodedList[1]
            } else {
                decoded
            }
            val parsedResponse = parseGetResponseValue(payloadValue)
            completePendingGet(session, actualId, parsedResponse)
            return
        }

        val selfHash = info?.deliveryHash ?: return
        val lxmfMsg = LxmfCodec.unpack(result.data)
        if (lxmfMsg != null) {
            val senderPub = contactKey(lxmfMsg.sourceHash)?.let { decodeContactPubKey64(it) }
            val verified = senderPub?.let { LxmfCodec.unpack(result.data, it.second.encoded)?.signatureValid } ?: false
            if (senderPub != null && verified) {
                processIncomingEncryptedEnvelope(String(lxmfMsg.content, Charsets.UTF_8), selfHash)
            } else if (senderPub == null) {
                noteUnknownSender(String(lxmfMsg.content, Charsets.UTF_8), selfHash, lxmfMsg.sourceHash)
            }
            return
        }
        processIncomingEncryptedEnvelope(String(result.data, Charsets.UTF_8), selfHash)
    }

    private fun handlePropagationLinkPayload(session: MailboxSession, link: RnsLinkSession, contextByte: Byte, plaintext: ByteArray) {
        if (contextByte == RnsContext.NONE) {
            val list = runCatchingCancellable { MsgPack.decode(plaintext).first as? List<*> }.getOrNull()
            val code = (list?.firstOrNull() as? Number)?.toInt()
            if (code == LxmfCodec.ERROR_INVALID_STAMP) {
                val affected = mutableListOf<Pair<String, String>>()
                activeLinkPacketDeposits.remove(link.linkIdHex)?.let { affected.addAll(it) }
                pendingLinkProofs.entries.removeIf { entry ->
                    if (entry.value.linkIdHex == link.linkIdHex) {
                        affected.add(entry.value.eventId to entry.value.cacheKey)
                        true
                    } else false
                }
                pendingPostProofDeposits.entries.removeIf { entry ->
                    if (entry.value.linkIdHex == link.linkIdHex) {
                        affected.add(entry.value.eventId to entry.value.cacheKey)
                        true
                    } else false
                }
                for ((evId, cacheKey) in affected.distinctBy { it.first }) {
                    removeCachedDepositByKey(cacheKey, evId)
                    emitEvent(BridgeEvent.Delivery(evId, "FAILED", "ERROR_INVALID_STAMP"))
                }
                PLog.w("PulseSync") { "LXMF propagation node odmítl stamp (ERROR_INVALID_STAMP)" }
            }
            return
        }
        if (contextByte == RnsContext.RESPONSE) { // RNS Link RESPONSE [requestId, responseData]
            val decoded = runCatchingCancellable { MsgPack.decode(plaintext).first }.getOrNull() as? List<*> ?: return
            val respReqId = decoded.getOrNull(0) as? ByteArray
            val parsedResponse = parseGetResponseValue(decoded.getOrNull(1))
            completePendingGet(session, respReqId, parsedResponse)
        }
    }

    internal fun requestPathIfNeeded(
        destHashHex: String,
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val pkt = routingState.buildPathRequestIfNeeded(
            destHashHex = destHashHex,
            isGatewayOnline = isGatewayOnline,
            force = force,
            nowMs = nowMs,
        ) ?: return false
        return sendRawRnsPacket(pkt).also { sent ->
            if (sent) {
                routingState.markPathRequested(destHashHex, nowMs)
                if (registeredContacts.containsKey(destHashHex)) ownAnnounceSchedule.onPathRequested(destHashHex, nowMs)
            }
        }
    }

    private fun sendRawRnsPacket(rawPacket: ByteArray): Boolean {
        rawPacketSenderOverride?.let { return it(rawPacket) }
        val writer = tcpWriter ?: return false
        val s = tcpSocket ?: return false
        if (!s.isConnected || s.isClosed) return false
        return try {
            val framed = byteArrayOf(HDLC_FLAG) + hdlcEscape(rawPacket) + byteArrayOf(HDLC_FLAG)
            synchronized(writer) {
                writer.write(framed)
                writer.flush()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun clearLinkTracking(
        linkIdHex: String? = null,
        emitFailures: Boolean = false,
        failureReason: String = "LINK_CLOSED",
        deleteCacheOnPostProofFailure: Boolean = false,
    ) {
        val failedProofs = mutableListOf<PendingDeposit>()
        pendingLinkProofs.entries.removeIf { entry ->
            if (linkIdHex == null || entry.value.linkIdHex == linkIdHex) {
                failedProofs.add(entry.value)
                true
            } else {
                false
            }
        }
        val failedPostProofs = mutableListOf<PostProofDeposit>()
        pendingPostProofDeposits.entries.removeIf { entry ->
            if (linkIdHex == null || entry.value.linkIdHex == linkIdHex) {
                failedPostProofs.add(entry.value)
                true
            } else {
                false
            }
        }
        if (linkIdHex == null) {
            activeLinkPacketDeposits.clear()
        } else {
            activeLinkPacketDeposits.remove(linkIdHex)
        }
        if (emitFailures) {
            for (p in failedProofs) {
                emitEvent(BridgeEvent.Delivery(p.eventId, "FAILED", failureReason))
            }
            for (p in failedPostProofs) {
                if (deleteCacheOnPostProofFailure && p.cacheKey.isNotEmpty()) {
                    removeCachedDepositByKey(p.cacheKey, p.eventId)
                }
                emitEvent(BridgeEvent.Delivery(p.eventId, "FAILED", failureReason))
            }
        }
    }

    private fun removeActivePacketDeposit(linkIdHex: String, eventId: String) {
        activeLinkPacketDeposits[linkIdHex]?.let { list ->
            synchronized(list) {
                list.removeIf { it.first == eventId }
            }
        }
    }

    private fun handleResourceFailure(session: MailboxSession, f: LinkResourceCoordinator.ResourceFailedResult) {
        if (f.eventId != null) {
            pendingPostProofDeposits.entries.removeIf { it.value.eventId == f.eventId }
            emitEvent(BridgeEvent.Delivery(f.eventId, "FAILED", depositFailureReason(session, f.eventId, f.reason)))
        }
        if (f.isResponse) {
            synchronized(session.getLock) {
                val expectedId = session.pendingGetRequestId
                if (expectedId != null && f.requestId != null && MessageDigest.isEqual(expectedId, f.requestId)) session.cancelPendingGet()
            }
        }
    }

    /**
     * C-03: zrušení přenosu příjemcem (RESOURCE_RCL) je přechodné: uzel tak končí i přenos, kterému přestaly
     * chodit části. Trvalé odmítnutí se z něj stane, až když uzel tutéž zprávu zruší [MAX_TRANSFER_CANCELS]×
     * po sobě (uzel se skutečným limitem nižším, než ohlašuje).
     */
    private fun depositFailureReason(session: MailboxSession, eventId: String, reason: String): String {
        if (reason != TransportReasons.TRANSFER_CANCELLED) return reason
        val progress = depositProgress.computeIfAbsent(eventId) { DepositProgress() }
        val count = progress.cancels.merge(session.hash, 1, Int::plus) ?: 1
        if (count < MAX_TRANSFER_CANCELS) return reason
        if (progress.hasAlternative) {
            // Zbývá jiná schránka: odmítnutí jednou z nich není konečné, další pokus půjde do té další.
            progress.refusedBy += session.hash
            return reason
        }
        depositProgress.remove(eventId)
        return app.pulse4.sync.TransportResult.REJECTED_BY_NODE
    }

    private fun clearResourceCoordinator(session: MailboxSession, emitFailures: Boolean, failureReason: String = "LINK_TEARDOWN") {
        val cancelled = runOnResourceDispatcher { session.resources.clear(failureReason) }
        if (emitFailures) {
            for (f in cancelled) {
                handleResourceFailure(session, f)
            }
        }
    }

    private fun tearDownPropagationLink(session: MailboxSession, link: RnsLinkSession? = null, remoteClosed: Boolean = false) {
        val closedLinkId: String?
        synchronized(session.linkLock) {
            val current = session.link ?: return
            if (link != null && current !== link) return
            closedLinkId = current.linkIdHex
            if (!remoteClosed && current.state == RnsLinkSession.State.ACTIVE) {
                current.buildLinkClosePacket()?.let { sendRawRnsPacket(it) }
            }
            current.close()
            session.link = null
            session.connecting = false
        }
        val reason = if (remoteClosed) "LINK_CLOSED_AFTER_PROOF" else "LINK_TEARDOWN"
        clearLinkTracking(
            linkIdHex = closedLinkId,
            emitFailures = true,
            failureReason = reason,
            deleteCacheOnPostProofFailure = remoteClosed,
        )
        clearResourceCoordinator(session, emitFailures = true, failureReason = reason)
        session.cancelPendingGet()
        session.keepaliveJob?.cancel()
        session.keepaliveJob = null
    }

    private fun startPropagationKeepalive(session: MailboxSession, link: RnsLinkSession) {
        session.linkLastUseMs = System.currentTimeMillis()
        session.keepaliveJob?.cancel()
        session.keepaliveJob = scope.launch {
            while (isActive && link.state == RnsLinkSession.State.ACTIVE && session.link === link) {
                val now = System.currentTimeMillis()
                val intervalMs = link.keepaliveIntervalMs.coerceAtLeast(5_000L)
                // NEW-4 / N-13: rely on RnsLinkSession.lastInboundMs for stale detection
                val inboundIdleMs = now - link.lastInboundMs
                if (inboundIdleMs > intervalMs * 2 + 10_000L) {
                    tearDownPropagationLink(session, link)
                    break
                }
                // NEW-4: tear down link if an outbound deposit PROOF is missing beyond 30s on THIS link
                val staleProof = pendingLinkProofs.entries.firstOrNull {
                    it.value.linkIdHex == link.linkIdHex && now - it.value.sentAtMs > 30_000L
                }
                if (staleProof != null) {
                    pendingLinkProofs.remove(staleProof.key)
                    emitEvent(BridgeEvent.Delivery(staleProof.value.eventId, "FAILED", "PROOF_TIMEOUT"))
                    tearDownPropagationLink(session, link)
                    break
                }
                // R3-10 / N-10: Resource watchdog tick exclusively on single-threaded resourceDispatcher
                val (resourceFailures, hasActiveResources) = withResourceDispatcher {
                    val failures = session.resources.tickWatchdog(now, ::sendRawRnsPacket)
                    val active = session.resources.activeOutboundCount() > 0 || session.resources.activeInboundCount() > 0
                    failures to active
                }
                for (f in resourceFailures) {
                    handleResourceFailure(session, f)
                }
                if (hasActiveResources) session.linkLastUseMs = now
                // Úspora baterie: nevyužitý link zavřít. Další deposit / syncInbox ho levně otevře znovu.
                val busy = hasActiveResources ||
                    pendingLinkProofs.values.any { it.linkIdHex == link.linkIdHex } ||
                    session.hasPendingGet()
                if (!busy && now - session.linkLastUseMs >= PROPAGATION_LINK_IDLE_MS) {
                    PLog.i("PulseSync") { "Propagační link nečinný, zavírám" }
                    tearDownPropagationLink(session, link)
                    break
                }
                if (now - link.lastActivityMs >= intervalMs) {
                    link.buildKeepalivePacket()?.let { sendRawRnsPacket(it) }
                }
                val sleepMs = if (hasActiveResources) {
                    500L
                } else {
                    minOf(intervalMs / 2, 10_000L).coerceAtLeast(1_000L)
                }
                delay(sleepMs)
            }
        }
    }

    private fun ensurePropagationLink(session: MailboxSession, timeoutMs: Long = PROPAGATION_LINK_MAX_WAIT_MS): RnsLinkSession? {
        session.linkLastUseMs = System.currentTimeMillis()
        dropUnusedMailboxes()
        return ensurePropagationLinkInternal(session, timeoutMs)?.also {
            session.linkLastUseMs = System.currentTimeMillis()
            mailboxCooldown.markOk(session.hash)
        }
    }

    /** Schránka neodpovídá: chvíli ji nezkoušet a mezitím použít další v pořadí. Výpadek spojení se serverem za to nemůže. */
    private fun markMailboxUnreachable(session: MailboxSession) {
        session.retryAtMs = System.currentTimeMillis() + PROPAGATION_LINK_RETRY_MS
        if (isGatewayOnline) mailboxCooldown.markFailed(session.hash)
    }

    private fun ensurePropagationLinkInternal(session: MailboxSession, timeoutMs: Long): RnsLinkSession? {
        val propHash = session.hash
        if (propHash.length != 32 || !isGatewayOnline) return null

        val active = session.link?.takeIf {
            it.state == RnsLinkSession.State.ACTIVE && it.destinationHash.equals(propHash, ignoreCase = true)
        }
        if (active != null) return active
        // C-06: po marném pokusu chvíli nezkoušet znovu, aby každá další položka pumpu nečekala celý timeout.
        if (System.currentTimeMillis() < session.retryAtMs) return null

        var propPubKey = routingState.getDiscoveredPublicKey(propHash)
        if (propPubKey == null) {
            requestPathIfNeeded(propHash, force = true)
            // C-06: odpověď na dotaz na cestu může přes pomalou síť trvat déle než dřívější 2 s.
            val pathDeadline = System.currentTimeMillis() + minOf(timeoutMs, PROPAGATION_PATH_WAIT_MS)
            while (System.currentTimeMillis() < pathDeadline) {
                propPubKey = routingState.getDiscoveredPublicKey(propHash)
                if (propPubKey != null) break
                Thread.sleep(50)
            }
            if (propPubKey == null) {
                markMailboxUnreachable(session)
                return null
            }
        }

        // RNS 1.6+: efemérní klíč link requestu musí splnit keystamp (link cost uzlu). Generování může trvat,
        // proto klíče připravíme mimo linkLock, a jen když se bude nový link opravdu navazovat.
        val reusable = session.link?.let {
            it.destinationHash.equals(propHash, ignoreCase = true) && it.state == RnsLinkSession.State.PENDING &&
                session.connecting && System.currentTimeMillis() < session.establishDeadlineMs
        } == true
        val linkCost = routingState.linkCostFor(propHash)
        val preparedKeys = if (reusable) {
            null
        } else {
            RnsLinkKeys.prepare(propHash, linkCost, maxDurationMs = 15_000L, isCancelled = { bridgeStopped.get() })
        }
        if (preparedKeys != null && !preparedKeys.stamped) {
            PLog.w("PulseSync") { "Keystamp pro link na propagation uzel (cost $linkCost) nestihl vzniknout, uzel na RNS 1.6.2+ link odmítne" }
        }

        var candidate: RnsLinkSession? = null
        var isInitiator = false
        while (true) {
            var oldLinkToTearDown: RnsLinkSession? = null
            synchronized(session.linkLock) {
                val existing = session.link
                if (existing != null && existing.destinationHash.equals(propHash, ignoreCase = true)) {
                    if (existing.state == RnsLinkSession.State.ACTIVE) {
                        return existing
                    }
                    // C-06: rozdělaný link, kterému ještě běží lhůta na LRPROOF, se nezahazuje; čeká se na něj dál.
                    val stillEstablishing = existing.state == RnsLinkSession.State.PENDING && session.connecting &&
                        System.currentTimeMillis() < session.establishDeadlineMs
                    if (stillEstablishing) {
                        candidate = existing
                    } else {
                        oldLinkToTearDown = existing
                    }
                } else if (existing != null) {
                    oldLinkToTearDown = existing
                } else {
                    val newSession = RnsLinkSession(propHash, propPubKey, linkCost = linkCost, keys = preparedKeys)
                    session.link = newSession
                    session.connecting = true
                    session.establishDeadlineMs =
                        System.currentTimeMillis() + DirectLinkManager.establishmentTimeoutMs(session.hops)
                    candidate = newSession
                    isInitiator = true
                }
                if (isInitiator) {
                    val reqPkt = candidate!!.buildLinkRequestPacket(gatewayTransportId)
                    if (!sendRawRnsPacket(reqPkt)) {
                        session.connecting = false
                        session.link = null
                        return null
                    }
                }
            }
            if (oldLinkToTearDown != null) {
                tearDownPropagationLink(session, oldLinkToTearDown)
                continue
            }
            break
        }
        val activeSession = candidate ?: return null
        // C-06: čeká se do lhůty linku (první hop + 6 s na hop, jako RNS.Link), nejdéle [timeoutMs] na jedno volání.
        val callerDeadline = System.currentTimeMillis() + timeoutMs
        while (activeSession.state == RnsLinkSession.State.PENDING &&
            System.currentTimeMillis() < minOf(callerDeadline, session.establishDeadlineMs)
        ) {
            Thread.sleep(50)
        }
        synchronized(session.linkLock) {
            if (session.link === activeSession) {
                when {
                    activeSession.state == RnsLinkSession.State.ACTIVE -> session.connecting = false
                    System.currentTimeMillis() >= session.establishDeadlineMs -> {
                        // Uzel v lhůtě neodpověděl: link zahodit a chvíli to nezkoušet.
                        session.connecting = false
                        activeSession.close()
                        session.link = null
                        markMailboxUnreachable(session)
                    }
                    // Jinak vypršelo jen čekání volajícího: link zůstává rozdělaný a pozdní LRPROOF ho aktivuje.
                    else -> Unit
                }
            }
        }
        return activeSession.takeIf { it.state == RnsLinkSession.State.ACTIVE }
    }

    // --- Přímé doručení kontaktu přes RNS Link na jeho lxmf.delivery destinaci (LXMF DIRECT; revize C-V01) ---

    /** Jen pro testy: posun času přímých linků (vypršení handshake bez skutečného čekání). */
    @Volatile
    internal var directLinkClockForTest: (() -> Long)? = null
    private val directLinks = DirectLinkManager(DirectLinkEnv()) { directLinkClockForTest?.invoke() ?: System.currentTimeMillis() }
    private val directLinkTickerLock = Any()
    private var directLinkTickerJob: Job? = null
    private val contactReachableAtMs = ConcurrentHashMap<String, Long>()

    /**
     * Kontakt je právě dosažitelný přímo přes internetový uzel (navázal se link, nebo přišel jeho čerstvý announce).
     * Bez vlastního posluchače se použije [onLocalPeerDiscovered]: fronta pro kontakt se má zkusit hned.
     */
    var onContactReachable: ((String) -> Unit)? = null

    /** Kontakty, se kterými je právě navázaný přímý link přes internetový uzel. */
    fun directlyLinkedPeers(): Set<String> = directLinks.linkedPeers()

    /**
     * Začne navazovat přímé linky k příjemcům [recipients] (neblokuje). Fronta pak na všechny čeká souběžně a ne
     * postupně na každý zvlášť.
     */
    fun warmUpDirectLinks(recipients: Collection<String>) {
        for ((side, theirs) in recipients.groupBy { sides.routeOf(primaryOf(it)) }) if (side != null) side.warmUpDirectLinks(theirs)
        if (!isGatewayOnline || currentNetworkMode() == NetworkMode.LOCAL_ONLY) return
        for (recipient in recipients) {
            val primary = legacyToPrimaryContact[recipient] ?: recipient
            if (sides.routeOf(primary) == null && registeredContacts.containsKey(primary)) directLinks.warmUp(primary)
        }
    }

    @Suppress("TooManyFunctions") // implementace portu DirectLinkManager.Env
    private inner class DirectLinkEnv : DirectLinkManager.Env {
        override fun sendPacket(raw: ByteArray): Boolean = sendRawRnsPacket(raw)
        override fun ownDeliveryHash(): String? = info?.deliveryHash
        override fun ownPublicKey64(): ByteArray? = info?.publicKeyB64?.let(::decodePub64)
        override fun ownSigningKey(): Ed25519PrivateKeyParameters? = ed25519PrivKey
        override fun contactPublicKey(peerHash: String): ByteArray? = contactKey(peerHash)?.let(::decodePub64)

        override fun contactHashOf(pub64: ByteArray): String? =
            derivePrimaryDeliveryHash(Base64.getEncoder().encodeToString(pub64))
                .takeIf { contactPublicKey(it)?.contentEquals(pub64) == true }

        override fun gatewayTransportId(): ByteArray? = routingState.gatewayTransportId
        override fun linkCostFor(peerHash: String): Double = routingState.linkCostFor(peerHash)

        override fun requestPath(peerHash: String) {
            requestPathIfNeeded(peerHash, force = true)
        }

        override fun onPayload(peerHash: String, data: ByteArray) = handleDirectLinkPayload(peerHash, data)
        override fun onPeerLinked(peerHash: String, inbound: Boolean) = notifyContactReachable(peerHash)

        override fun onLinkUnanswered(peerHash: String) {
            // Bez schránky zbývá pro starší verzi aplikace u příjemce nepotvrzený paket: zkusit frontu hned.
            if (!hasMailboxFor(peerHash)) notifyContactReachable(peerHash)
        }

        override fun onLinksChanged() = ensureDirectLinkTicker()
    }

    private fun decodePub64(publicKeyB64: String): ByteArray? =
        runCatchingCancellable { Base64.getDecoder().decode(publicKeyB64) }.getOrNull()?.takeIf { it.size == 64 }

    private fun isDirectLinkPacket(packetType: Int, destHex: String): Boolean = when (packetType) {
        RnsPacketType.LINKREQUEST ->
            currentNetworkMode() != NetworkMode.LOCAL_ONLY && destHex.equals(info?.deliveryHash, ignoreCase = true)
        RnsPacketType.PROOF, RnsPacketType.DATA -> directLinks.ownsLink(destHex)
        else -> false
    }

    /** Práce přímých linků běží ve stejné sekvenční frontě jako RNS Resource rámce (pořadí paketů zůstává). */
    private fun dispatchDirectLinkWork(async: Boolean, work: () -> Unit) {
        val guarded = {
            try {
                work()
            } catch (t: Throwable) {
                PLog.e("PulseSync", t) { "Chyba zpracování paketu přímého linku" }
            }
        }
        if (async) launchOnResourceDispatcher(guarded) else runOnResourceDispatcher { guarded() }
    }

    /**
     * Ověřený announce registrovaného kontaktu slouží přímým linkům jen jako informace o cestě. Pravost protistrany
     * link ověřuje sám proti klíči kontaktu z párování, takže na stáří ani původu announce tady nezáleží.
     */
    private fun onContactAnnounce(destLower: String, packet: ByteArray, headerType: Int, async: Boolean) {
        val primary = legacyToPrimaryContact[destLower] ?: destLower
        val contextIndex = if (headerType == RnsHeaderType.HEADER_2) HEADER_2_CONTEXT_INDEX else HEADER_1_CONTEXT_INDEX
        val live = packet.getOrNull(contextIndex) != RnsContext.PATH_RESPONSE
        val hops = packet[1].toInt() and 0xFF
        dispatchDirectLinkWork(async) { directLinks.onContactAnnounced(primary, hops, live) }
        if (live) notifyContactReachable(primary)
    }

    private fun notifyContactReachable(peerHash: String) {
        val now = System.currentTimeMillis()
        val last = contactReachableAtMs[peerHash]
        if (last != null && now - last < CONTACT_REACHABLE_MIN_INTERVAL_MS) return
        contactReachableAtMs[peerHash] = now
        if (root != null) return root.notifyContactReachable(peerHash)
        val callback = onContactReachable ?: onLocalPeerDiscovered ?: return
        scope.launch(Dispatchers.IO) { runCatchingCancellable { callback(peerHash) } }
    }

    private fun ensureDirectLinkTicker() {
        synchronized(directLinkTickerLock) {
            if (directLinkTickerJob?.isActive == true) return
            directLinkTickerJob = scope.launch {
                while (isActive) {
                    delay(DIRECT_LINK_TICK_MS)
                    runCatchingCancellable { directLinks.tick() }
                    val idle = synchronized(directLinkTickerLock) {
                        (!directLinks.hasLinks()).also { if (it) directLinkTickerJob = null }
                    }
                    if (idle) break
                }
            }
        }
    }

    /** LXMF zpráva přijatá po přímém linku od kontaktu [peerHash], který se na linku prokázal. */
    private fun handleDirectLinkPayload(peerHash: String, data: ByteArray) {
        val selfHash = info?.deliveryHash
        val peerEdPub32 = contactKey(peerHash)?.let { decodeContactPubKey64(it) }?.second?.encoded
        val message = peerEdPub32?.let { LxmfCodec.unpack(data, it) }?.takeIf { it.signatureValid }
        if (selfHash == null || message == null) {
            PLog.w("PulseSync") { "Zpráva z přímého linku od $peerHash nemá platný LXMF podpis kontaktu, zahazuji" }
            return
        }
        processIncomingEncryptedEnvelope(String(message.content, Charsets.UTF_8), selfHash)
    }

    /**
     * Doručení přes internetový uzel. Pořadí: přímý link ke kontaktu (doručení prokazuje příjemce), schránka, a jen
     * pro příjemce se starší verzí aplikace nepotvrzený paket omezené velikosti.
     * @return `true`, když byl výsledek ohlášen, nebo ho ohlásí probíhající přenos.
     */
    private fun sendOverInternet(destHash: String, payload: ByteArray, propagated: Boolean, eventId: String): Boolean {
        sides.routeOf(primaryOf(destHash))?.let { return it.sendOverInternet(destHash, payload, propagated, eventId) }
        if (!isGatewayOnline) return false
        if (root != null) {
            failedDuringSend.remove(eventId)
            storedDuringSend.remove(eventId)
        }
        val primary = legacyToPrimaryContact[destHash] ?: destHash
        val mailbox = propagated && hasMailboxFor(primary)
        val linked = directLinks.hasUsableLink(primary) || (!mailbox && directLinks.awaitLink(primary, DIRECT_LINK_WAIT_MS))
        val handled = (linked && deliverOverDirectLink(primary, destHash, payload, propagated, eventId)) ||
            depositToMailbox(destHash, payload, propagated, eventId) ||
            sendLegacyDirect(primary, payload, eventId)
        if (!handled) {
            val reason = if (mailbox) TransportReasons.MAILBOX_UNAVAILABLE else TransportReasons.RECIPIENT_OFFLINE
            emitEvent(BridgeEvent.Delivery(eventId, "FAILED", reason))
        }
        return true
    }

    private fun deliverOverDirectLink(primary: String, destHash: String, payload: ByteArray, propagated: Boolean, eventId: String): Boolean {
        val selfInfo = info
        val edPriv = ed25519PrivKey
        if (selfInfo == null || edPriv == null) return false
        val lxmf = LxmfCodec.pack(destinationHash = primary, sourceHash = selfInfo.deliveryHash, edPriv = edPriv, content = payload)
        return directLinks.deliver(primary, eventId, lxmf) { delivered, reason ->
            if (delivered) {
                // Příjemce přijetí prokázal (packet proof / RESOURCE_PRF); potvrzení aplikací přijde jako ACK.
                emitEvent(BridgeEvent.Delivery(eventId, "HANDED", null))
            } else {
                // Link spadl nebo příjemce nepotvrdil: zkusit schránku, jinak ohlásit přechodné selhání.
                scope.launch(Dispatchers.IO) {
                    val stored = runCatchingCancellable { depositToMailbox(destHash, payload, propagated, eventId) }.getOrDefault(false)
                    if (!stored) emitEvent(BridgeEvent.Delivery(eventId, "FAILED", reason ?: TransportReasons.DIRECT_LINK_CLOSED))
                }
            }
        }
    }

    /**
     * Uloží zprávu do schránky (LXMF propagation uzel).
     * @return `true`, když byl výsledek ohlášen (HANDED a později STORED, nebo FAILED s důvodem).
     */
    private fun depositToMailbox(destHash: String, payload: ByteArray, propagated: Boolean, eventId: String): Boolean {
        if (!propagated || !isGatewayOnline || !hasMailboxFor(destHash)) return false
        return when (sendViaLxmfPropagationDetailed(destHash, payload, eventId)) {
            DepositAttemptResult.SKIPPED -> false
            DepositAttemptResult.FAILED_EMITTED -> true
            DepositAttemptResult.STARTED -> {
                // STORED se emituje až po obdržení RNS PROOF paketu od uzlu; zápis na TCP je vždy jen HANDED.
                // R4-8: uzel mohl deposit odmítnout (RCL) dřív, než jsme se sem dostali – pak HANDED neemitovat.
                // C-02: stejně tak když uzel uložení potvrdil dřív (STORED): pozdní HANDED by stav vrátil zpět.
                val alreadyStored = storedDuringSend.remove(eventId) != null
                if (failedDuringSend.remove(eventId) != null) {
                    PLog.i("PulseSync") { "LXMF deposit $eventId selhal před HANDED, HANDED se neemituje" }
                } else if (alreadyStored) {
                    PLog.i("PulseSync") { "LXMF deposit $eventId potvrzen uzlem před HANDED, HANDED se neemituje" }
                } else {
                    emitEvent(BridgeEvent.Delivery(eventId, "HANDED", null))
                }
                true
            }
        }
    }

    /**
     * Příjemce se starší verzí aplikace RNS Link neumí: zbývá původní „syrový“ paket. Příjemce ho nepotvrzuje a
     * uzly větší rámce bez hlášení zahazují, proto má pevný strop a nikdy se nehlásí jako předaný (HANDED).
     */
    private fun sendLegacyDirect(primary: String, payload: ByteArray, eventId: String): Boolean {
        val reason = when {
            !directLinks.legacyFallbackAllowed(primary) -> null
            payload.size > LEGACY_DIRECT_MAX_BYTES - LEGACY_DIRECT_HEADER_BYTES -> TransportReasons.DIRECT_TOO_LARGE
            sendLegacyRawPacket(primary, payload) -> TransportReasons.DIRECT_UNCONFIRMED
            else -> null
        }
        if (reason != null) emitEvent(BridgeEvent.Delivery(eventId, "FAILED", reason))
        return reason != null
    }

    /** „Syrový“ RNS DATA paket na destinaci kontaktu; jen se známým transport ID brány (jinak ho uzel nepřepošle). */
    private fun sendLegacyRawPacket(destHashHex: String, payloadBytes: ByteArray): Boolean {
        val destBytes = runCatchingCancellable { hexToBytes(destHashHex) }.getOrNull()?.takeIf { it.size == 16 }
        val tId = gatewayTransportId
        if (destBytes == null || tId == null) return false
        // HEADER_2 (bit 6=1), TRANSPORT (bit 4=1), SINGLE dest (bits 2..3=0), DATA (bits 0..1=0) -> 0x50
        val rawPacket = byteArrayOf(0x50.toByte(), 0x00) + tId + destBytes + byteArrayOf(RnsContext.NONE) + payloadBytes
        return sendRawRnsPacket(rawPacket).also { sent ->
            if (sent) PLog.i("PulseSync") { "Odeslán nepotvrzený RNS paket ${rawPacket.size}B pro $destHashHex (starší verze aplikace u příjemce)" }
        }
    }

    /** Sestaví podepsaný announce vlastní lxmf.delivery destinace (s aktuálním ratchetem). */
    internal fun buildOwnAnnouncePacket(): ByteArray? {
        val selfInfo = info ?: return null
        val destBytes = hexToBytes(selfInfo.deliveryHash)
        val nameHash = MessageDigest.getInstance("SHA-256")
            .digest(LxmfCodec.DELIVERY_APP_NAME.toByteArray(Charsets.UTF_8))
            .copyOf(10)

        // Reticulum standardní random_hash: 5 náhodných bajtů + 5 bajtů big-endian unix timestamp (sekundy)
        val randomBytes = ByteArray(5).also { SecureRandom().nextBytes(it) }
        val nowSec = System.currentTimeMillis() / 1000L
        val timeBytes = byteArrayOf(
            ((nowSec shr 32) and 0xFF).toByte(),
            ((nowSec shr 24) and 0xFF).toByte(),
            ((nowSec shr 16) and 0xFF).toByte(),
            ((nowSec shr 8) and 0xFF).toByte(),
            (nowSec and 0xFF).toByte()
        )
        val randomHash = randomBytes + timeBytes

        // §8.4 #10: Prázdná app-data (ne displayName) pro ochranu soukromí ve veřejné síti
        val appData = ByteArray(0)

        val pubBytes = runCatchingCancellable { Base64.getDecoder().decode(selfInfo.publicKeyB64) }.getOrNull() ?: ByteArray(32)
        val pubKey64 = if (pubBytes.size >= 64) pubBytes.copyOf(64) else {
            val padded = ByteArray(64)
            System.arraycopy(pubBytes, 0, padded, 0, minOf(pubBytes.size, 64))
            padded
        }

        // Bezpečnostní audit M5: announce nese aktuální ratchet (RNS context flag), takže nás odesílatelé šifrují
        // na rotující klíč a ne na statický klíč identity.
        val ratchetPub = currentOwnRatchet()?.pub32
        // RNS 1.6.2 announce bez stampu zahazuje. Dokud stamp není spočítaný, posíláme announce bez něj
        // (starší uzly ho přijmou) a po dopočtení announce zopakujeme.
        val stamp = ownAnnounceStampOrSchedule(destBytes, pubKey64, nameHash)
        val rawPacket = RnsAnnounceBuilder.build(
            dest16 = destBytes,
            pubKey64 = pubKey64,
            nameHash10 = nameHash,
            randomHash10 = randomHash,
            ratchetPub32 = ratchetPub,
            appData = appData,
            sign = ::signAnnounceData,
            stamp = stamp,
        )
        return rawPacket
    }

    @Volatile
    private var ownAnnounceStamp: Pair<String, ByteArray>? = null
    private val announceStampJobRunning = AtomicBoolean(false)
    @Volatile
    private var announceStampFailedAtMs = 0L

    /**
     * Stamp vlastního announce (RNS 1.6+, cílová hodnota [RnsStamps.DESTINATION_VALUE]). Je vázaný na destinaci,
     * takže se počítá jen jednou (desítky sekund CPU) a ukládá do [SecretStore]. Když ještě není k dispozici,
     * spustí výpočet na pozadí a vrátí null; po dokončení se announce pošle znovu.
     */
    private fun ownAnnounceStampOrSchedule(dest16: ByteArray, pubKey64: ByteArray, nameHash10: ByteArray): ByteArray? {
        // Stamp patří identitě, ne serveru: počítá ho jen hlavní most, jinak by každý další server stál desítky sekund CPU.
        if (root != null) return root.ownAnnounceStampOrSchedule(dest16, pubKey64, nameHash10)
        val destHex = bytesToHex(dest16)
        ownAnnounceStamp?.let { if (it.first == destHex) return it.second }
        val material = RnsStamps.announceMaterial(dest16, pubKey64, nameHash10)
        val stored = runCatchingCancellable { secrets?.get(SecretStore.RNS_ANNOUNCE_STAMP) }.getOrNull()
        if (stored != null && stored.size == 16 + RnsStamps.STAMP_LENGTH && stored.copyOf(16).contentEquals(dest16)) {
            val st = stored.copyOfRange(16, stored.size)
            if (RnsStamps.isValid(material, st, RnsStamps.DESTINATION_VALUE)) {
                ownAnnounceStamp = destHex to st
                return st
            }
        }
        val now = System.currentTimeMillis()
        if (announceStampFailedAtMs != 0L && now - announceStampFailedAtMs < ANNOUNCE_STAMP_RETRY_MS) return null
        if (!announceStampJobRunning.compareAndSet(false, true)) return null
        scope.launch(Dispatchers.Default) {
            try {
                val startMs = System.currentTimeMillis()
                val stamp = RnsStamps.generate(
                    workblock = material,
                    cost = RnsStamps.DESTINATION_VALUE,
                    maxDurationMs = ANNOUNCE_STAMP_MAX_MS,
                    isCancelled = { bridgeStopped.get() || !isActive },
                )
                if (stamp == null) {
                    announceStampFailedAtMs = System.currentTimeMillis()
                    PLog.w("PulseSync") { "Stamp pro RNS announce se nepodařilo spočítat, zkusím později" }
                    return@launch
                }
                runCatchingCancellable { secrets?.put(SecretStore.RNS_ANNOUNCE_STAMP, dest16 + stamp) }
                    .onFailure { PLog.w("PulseSync") { "Uložení stampu announce selhalo (${it.javaClass.simpleName})" } }
                ownAnnounceStamp = destHex to stamp
                announceStampFailedAtMs = 0L
                PLog.i("PulseSync") {
                    "Stamp pro RNS announce spočítán (hodnota ${RnsStamps.value(material, stamp)}) za ${System.currentTimeMillis() - startMs} ms"
                }
                if (!bridgeStopped.get()) (sides.all() + this@ReticulumBridge).forEach { it.sendRnsAnnounce() }
            } finally {
                announceStampJobRunning.set(false)
            }
        }
        return null
    }

    private val ownAnnounceSchedule = OwnAnnounceSchedule()

    /**
     * C-V06: během dlouhého spojení announce zopakovat (pravidelně a po nezodpovězeném dotazu na cestu ke
     * kontaktu), viz [OwnAnnounceSchedule]. Volá čtecí smyčka spojení s bránou a pump.
     */
    internal fun reannounceIfDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isGatewayOnline || !ownAnnounceSchedule.isDue(nowMs)) return false
        sendRnsAnnounce(nowMs)
        return true
    }

    fun sendRnsAnnounce(nowMs: Long = System.currentTimeMillis()) {
        val writer = tcpWriter ?: return
        val selfInfo = info ?: return
        try {
            val rawPacket = buildOwnAnnouncePacket() ?: return
            val framed = byteArrayOf(HDLC_FLAG) + hdlcEscape(rawPacket) + byteArrayOf(HDLC_FLAG)
            synchronized(writer) {
                writer.write(framed)
                writer.flush()
            }
            ownAnnounceSchedule.onAnnounceSent(nowMs)
            PLog.i("PulseSync") { "Odeslán RNS Announce pro ${selfInfo.deliveryHash} (${rawPacket.size}B)" }
        } catch (e: Exception) {
            PLog.w("PulseSync") { "Chyba při odesílání RNS Announce: ${e.message}" }
        }
    }

    /**
     * Detached Ed25519 signature over [bytes] with the own identity key (guardian-consent decisions, revocations
     * and age releases carry their own domain header inside [bytes]). Starts the bridge first so the key is loaded.
     */
    fun signDetached(bytes: ByteArray): ByteArray {
        ensureStarted()
        val priv = synchronized(this) { ed25519PrivKey } ?: error("Own identity key is not available")
        val privBytes = priv.encoded
        return try {
            app.pulse4.sync.E2eeCrypto.signDetached(privBytes, bytes)
        } finally {
            privBytes.fill(0)
        }
    }

    private fun signAnnounceData(data: ByteArray): ByteArray {
        val priv = ed25519PrivKey ?: run {
            val privB64 = readIdentitySecret()?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Missing Ed25519 identity key for announce signing")
            val privBytes = runCatchingCancellable { Base64.getDecoder().decode(privB64) }.getOrNull()
                ?.takeIf { it.size == 32 }
                ?: throw IllegalStateException("Invalid Ed25519 identity key length for announce signing")
            try {
                Ed25519PrivateKeyParameters(privBytes, 0).also { ed25519PrivKey = it }
            } finally {
                privBytes.fill(0)
            }
        }
        val signer = Ed25519Signer()
        signer.init(true, priv)
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    /** Pošle zprávu jen přes server [serverKey], i když se s kontaktem zatím používá jiný (zkouška domluveného serveru). */
    fun sendVia(serverKey: String, destHash: String, content: String, eventId: String): Boolean {
        val self = info ?: return false
        val via = sides[serverKey] ?: takeIf { relayUse().activeKey == serverKey } ?: return false
        if (!via.isGatewayOnline) return false
        val payload = BridgeEnvelopeCrypto.encode(encryptPayload(self.deliveryHash, destHash, content, eventId)).toByteArray(Charsets.UTF_8)
        mailboxTargets(destHash).forEach { via.awaitMailboxInfo(via.mailboxSession(it)) }
        return via.deliverHere(destHash, payload, eventId)
    }

    private fun deliverHere(destHash: String, payload: ByteArray, eventId: String): Boolean =
        ((directLinks.hasUsableLink(destHash) || directLinks.awaitLink(destHash, DIRECT_LINK_HEAD_START_MS)) &&
            deliverOverDirectLink(destHash, destHash, payload, true, eventId)) || depositToMailbox(destHash, payload, true, eventId)

    /** Uplatní změnu režimu připojení nebo seznamu serverů a schránek. */
    fun applyPropagationNode() {
        sides.all().forEach { it.applyPropagationNode() }
        relayCooldown.clear()
        mailboxCooldown.clear()
        dropUnusedMailboxes()
        _propagationStatus.value = mailboxes[currentPropagationNode()]?.status ?: PropagationNodeStatus()
        val mode = currentNetworkMode()
        // H2-07: „Vlastní vybraný uzel“ se připojuje jen k nastavenému uzlu; na místní Wi-Fi se neohlašuje ani nehledá.
        if (mode.usesLocalNetwork) resumeLocalNetworkPresence() else stopLocalNetworkPresence()
        if (mode.usesGateway) {
            startGatewayClient()
            if (root == null) runCatchingCancellable { onPropagationChanged?.invoke() }
        } else {
            tcpJob?.cancel()
            attemptKey = null
            gatewayGeneration.incrementAndGet()
            runCatchingCancellable { teardownGatewaySessionState() }
            runCatchingCancellable { tcpSocket?.close() }
            tcpSocket = null
            tcpWriter = null
            isGatewayOnline = false
            routingState.onConnectionChanged(clearEndpoint = true)
            _gatewayHealth.value = GatewayHealth(state = GatewayHealthState.UNCONFIGURED)
        }
    }

    /** Zkouška serveru na přání uživatele; její výsledek platí i pro stav v seznamu, aby si neodporovaly. */
    fun checkServer(host: String, port: Int): NodeTestResult {
        val result = testNodeConnection(host, port)
        val key = RelayServer(result.host, port).key
        when {
            result.reachable -> relayCooldown.markOk(key)
            relayUse().activeKey == key -> probeQuietGatewaySocket()
            else -> relayCooldown.markFailed(key)
        }
        return result
    }

    fun testNodeConnection(host: String, port: Int, timeoutMs: Int = 3000): NodeTestResult {
        val cleanHost = host.trim()
        if (cleanHost.isBlank() || port !in 1..65535) {
            return NodeTestResult(cleanHost, port, false, 0L, tr("Neplatná adresa nebo port", "Invalid address or port"))
        }
        val startedNs = System.nanoTime()
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(cleanHost, port), timeoutMs)
            val ms = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            NodeTestResult(cleanHost, port, true, ms, tr("TCP spojení OK ($ms ms)", "TCP connection OK ($ms ms)"))
        } catch (e: Exception) {
            val ms = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            NodeTestResult(cleanHost, port, false, ms, reason)
        } finally {
            runCatchingCancellable { socket.close() }
        }
    }

    fun announce() {
        val inf = info ?: return
        startNsd(inf.deliveryHash)
        sendRnsAnnounce()
    }

    /** Registruje kontakt (veřejný klíč z QR) a vrací odvozenou adresu lxmf.delivery */
    fun addContact(publicKeyB64: String): String {
        val (destHex, legacyDestHex) = deriveDeliveryHashes(publicKeyB64)
        val previousKey = registeredContacts.put(destHex, publicKeyB64)
        registeredContacts[legacyDestHex] = publicKeyB64
        legacyToPrimaryContact[legacyDestHex] = destHex
        // C-V03: registrace běží při každém pumpu i přijaté zprávě. Odvozený klíč pro Wi-Fi se zahodí jen při změně
        // klíče kontaktu a nikdy se nenuluje: jiné vlákno s ním může právě počítat ACK tag (nulový klíč = neplatný
        // ACK a odesílatel by Wi-Fi cestu zahodil; osmý audit, nález 36: a tag pod nulovým klíčem umí spočítat kdokoli).
        if (previousKey != null && previousKey != publicKeyB64) lanPairKeys.forget(destHex)
        // Nový kontakt: telefon z Wi-Fi, který dosud nešel ověřit, může být právě on (párování po startu aplikace).
        if (previousKey == null) lanPendingRetry.fire()
        if (isGatewayOnline && currentNetworkMode() != NetworkMode.LOCAL_ONLY) {
            requestPathIfNeeded(destHex)
        }
        return destHex
    }

    fun removeContact(deliveryHash: String) {
        val primary = legacyToPrimaryContact[deliveryHash] ?: deliveryHash
        registeredContacts.remove(primary)
        // Bezpečnostní audit L4: odebrat i legacy alias, jinak by zprávy od odebraného kontaktu dál prošly bránou.
        legacyToPrimaryContact.entries.removeIf { (legacy, p) ->
            (p == primary).also { if (it) registeredContacts.remove(legacy) }
        }
        localPeerMap.remove(primary)
        lanServiceToPeer.entries.removeIf { it.value == primary }
        lanPairKeys.forget(primary)
        if (root == null && peerRatchets.remove(primary) != null) persistPeerRatchets()
        contactMailboxes.remove(primary)
        directLinks.closePeer(primary)
        sides.removeContact(primary)
        nearbyLinks[primary]?.let(::detachNearby)
    }

    /**
     * Jako [probeRecipient], navíc říká, co s frontou nedostupného příjemce: odložit ([RecipientProbe.retryAfterMs]
     * > 0), nebo jen tentokrát přeskočit (příjemce není online a schránka není nastavená; fronta se zkusí hned, jak
     * se příjemce ozve).
     */
    fun probeRecipientDetailed(destHash: String, usePropagation: Boolean, timeoutMs: Int = 1200): RecipientProbe {
        if (nearbyLinks[destHash]?.isOpen == true) return RecipientProbe(reachable = true)
        val localEndpoint = localPeerMap[destHash]
        if (localEndpoint != null) {
            val reachable = runCatchingCancellable {
                val uri = java.net.URI(localEndpoint)
                val port = if (uri.port > 0) uri.port else 80
                java.net.Socket().use { sock ->
                    sock.connect(java.net.InetSocketAddress(uri.host, port), timeoutMs)
                }
                true
            }.getOrDefault(false)
            if (reachable) return RecipientProbe(reachable = true)
            localPeerMap.remove(destHash, localEndpoint)
        }
        return probeOverInternet(destHash, usePropagation)
    }

    private fun probeOverInternet(destHash: String, usePropagation: Boolean): RecipientProbe {
        sides.routeOf(primaryOf(destHash))?.let { return it.probeOverInternet(destHash, usePropagation) }
        if (currentNetworkMode() == NetworkMode.LOCAL_ONLY || !isGatewayOnline) {
            // C-V02: „právě se připojuje“ není „nedostupný“: zkusit za chvíli, ne až za 5 minut.
            val connecting = currentNetworkMode().usesGateway && _gatewayHealth.value.state == GatewayHealthState.CONNECTING
            return RecipientProbe(
                reachable = false,
                retryAfterMs = if (connecting) GATEWAY_CONNECTING_RETRY_MS else RECIPIENT_UNREACHABLE_RETRY_MS,
            )
        }
        requestPathIfNeeded(destHash)
        val propReady = usePropagation && hasMailboxFor(destHash)
        val primary = legacyToPrimaryContact[destHash] ?: destHash
        val isContact = registeredContacts.containsKey(primary)
        // Přímý link ke kontaktu; se schránkou má jen krátký náskok, bez ní je to jediná cesta.
        val direct = isContact && (
            directLinks.awaitLink(primary, if (propReady) DIRECT_LINK_HEAD_START_MS else DIRECT_LINK_WAIT_MS) ||
                directLinks.legacyFallbackAllowed(primary)
            )
        return RecipientProbe(reachable = direct || propReady, retryAfterMs = if (isContact) 0L else RECIPIENT_UNREACHABLE_RETRY_MS)
    }

    /**
     * Odešle zprávu příjemci.
     * 1. Pokusí se o bleskový přímý přenos po lokální Wi-Fi (pokud je peer online v místní síti).
     * 2. Pokusí se o směrování přes Reticulum (RNS) TCP uzel a volitelně uložení do LXMF Propagation uzlu.
     */
    fun send(destHash: String, content: String, propagated: Boolean, eventId: String, forceGateway: Boolean = false) {
        val selfInfo = ensureStarted()
        failedDuringSend.remove(eventId)
        storedDuringSend.remove(eventId)
        val encryptedEnvelope = encryptPayload(selfInfo.deliveryHash, destHash, content, eventId)
        val jsonPayload = BridgeEnvelopeCrypto.encode(encryptedEnvelope)

        // 0. Právě běžící předání přes Bluetooth, které uživatel spustil.
        val nearby = if (forceGateway) null else nearbyLinks[destHash]
        if (nearby != null && nearby.send(jsonPayload.toByteArray(Charsets.UTF_8))) {
            emitEvent(BridgeEvent.Delivery(eventId, "HANDED", null))
            return
        }

        // 1. Zkouška přímého přenosu po lokální Wi-Fi (raw Socket, nepodléhá Android cleartext HTTP omezení)
        val localEndpoint = if (forceGateway) null else localPeerMap[destHash]
        if (localEndpoint != null) {
            val directDelivered = sendLocalRawHttp(localEndpoint, jsonPayload, destHash)
            if (directDelivered) {
                PLog.i("PulseSync") { "Zpráva pro $destHash úspěšně doručena přímo přes lokální Wi-Fi: $localEndpoint" }
                // Audit M-3: nemazat propagation deposit cache jen na HTTP 200 od LAN peera (maže se až po aplikačním ACK).
                emitEvent(BridgeEvent.Delivery(eventId, "HANDED", null))
                return
            } else {
                // Odstranit mrtvý endpoint, aby další zprávy ve frontě nečekaly na opakované 5s timeouty
                localPeerMap.remove(destHash, localEndpoint)
            }
        }

        // 2. Přenos přes Reticulum (RNS) TCP uzel v internetu: přímý RNS Link ke kontaktu, jinak LXMF schránka.
        if (currentNetworkMode() != NetworkMode.LOCAL_ONLY &&
            sendOverInternet(destHash, jsonPayload.toByteArray(Charsets.UTF_8), propagated, eventId)
        ) {
            return
        }

        emitEvent(BridgeEvent.Delivery(eventId, "FAILED", tr("Žádná dostupná transportní cesta", "No transport path available")))
    }

    private fun sendLocalRawHttp(localEndpoint: String, jsonPayload: String, destHash: String): Boolean {
        return runCatchingCancellable {
            val uri = java.net.URI(localEndpoint)
            val host = uri.host ?: return false
            val port = if (uri.port > 0) uri.port else 80
            val bodyBytes = jsonPayload.toByteArray(Charsets.UTF_8)
            // Bezpečnostní audit M2: doručení se počítá jen s ACK tagem, který umí spočítat jen skutečný kontakt.
            val key = lanPairKeyFor(destHash) ?: return false
            // C-V03: jeden neplatný ACK ještě není důvod Wi-Fi cestu zahodit; zkusit jednou znovu (příjemce
            // opakovanou zprávu pozná jako duplikát).
            var ok = false
            var attempt = 0
            while (!ok && attempt < LAN_SEND_ATTEMPTS) {
                attempt++
                val (status, headers, _) = lanHttpPost(host, port, "/pulse4/sync", bodyBytes) ?: return false
                if (status != 200 && status != 204) return false
                ok = LanPeerAuth.tagsEqual(key.ackTag(bodyBytes), headers[LAN_ACK_HEADER.lowercase()])
            }
            if (!ok) PLog.w("PulseSync") { "LAN peer nepotvrdil doručení platným ACK, pokračuji přes bránu" }
            ok
        }.onFailure { e ->
            PLog.w("PulseSync") { "Přímé Wi-Fi odeslání selhalo (${e.javaClass.simpleName})" }
        }.getOrDefault(false)
    }

    private fun depositCacheDir(): java.io.File =
        java.io.File(resolveFilesDir(), "rns_deposit_cache").apply { mkdirs() }

    private fun depositCacheKey(eventId: String, recipientHash: String, pnHash: String): String {
        val raw = "$eventId:${recipientHash.lowercase()}:${pnHash.lowercase()}"
        return bytesToHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)))
    }

    private fun depositCacheFileByKey(cacheKey: String): java.io.File =
        java.io.File(depositCacheDir(), "$cacheKey.lxd")

    private fun getCachedDepositByKey(cacheKey: String, eventId: String): ByteArray? {
        cachedPropagationDeposits[cacheKey]?.let { return it }
        val f = runCatchingCancellable { depositCacheFileByKey(cacheKey) }.getOrNull() ?: return null
        if (!f.exists()) return null
        return runCatchingCancellable { f.readBytes() }.getOrNull()?.also {
            cachedPropagationDeposits[cacheKey] = it
            eventToCacheKeys.computeIfAbsent(eventId) { ConcurrentHashMap.newKeySet() }.add(cacheKey)
        }
    }

    private fun putCachedDepositByKey(cacheKey: String, eventId: String, bytes: ByteArray) {
        if (cachedPropagationDeposits.size > 256) {
            cachedPropagationDeposits.clear()
        }
        cachedPropagationDeposits[cacheKey] = bytes
        eventToCacheKeys.computeIfAbsent(eventId) { ConcurrentHashMap.newKeySet() }.add(cacheKey)
        runCatchingCancellable { depositCacheFileByKey(cacheKey).writeBytes(bytes) }
    }

    private fun removeCachedDepositByKey(cacheKey: String, eventId: String? = null) {
        if (cacheKey.isNotEmpty()) {
            cachedPropagationDeposits.remove(cacheKey)
            runCatchingCancellable { depositCacheFileByKey(cacheKey).delete() }
        }
        if (eventId != null && cacheKey.isNotEmpty()) {
            eventToCacheKeys[eventId]?.remove(cacheKey)
        }
    }

    /** Názvy uložených vkladů; úklid mnoha položek najednou díky nim nesahá na soubory, které neexistují. */
    internal fun depositCacheFiles(): Set<String> = depositCacheDir().list().orEmpty().toHashSet()

    /** [files] = vklady na disku ([depositCacheFiles]); `null` = smazat bez dívání. */
    fun purgeDepositCache(eventId: String, recipientHash: String? = null, files: Set<String>? = null) {
        sides.all().forEach { it.purgeDepositCache(eventId, recipientHash, files) }
        depositProgress.remove(eventId)
        eventToCacheKeys.remove(eventId)?.forEach { key ->
            removeCachedDepositByKey(key, eventId)
        }
        if (recipientHash != null && files?.isEmpty() != true) {
            val primaryDest = legacyToPrimaryContact[recipientHash] ?: recipientHash
            // Po restartu procesu paměťová evidence chybí: klíče se dopočítají pro všechny schránky, kam zpráva mohla jít.
            for (hash in (mailboxTargets(primaryDest) + ownMailboxes().map { it.hash }).distinct()) {
                val key = depositCacheKey(eventId, primaryDest, hash)
                if (files == null || "$key.lxd" in files) removeCachedDepositByKey(key, eventId)
            }
        }
    }

    internal fun pruneDepositCache(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 30L * 24L * 3600L * 1000L,
    ): Int {
        val dir = runCatchingCancellable { java.io.File(resolveFilesDir(), "rns_deposit_cache") }.getOrNull() ?: return 0
        if (!dir.exists()) return 0
        val cutoff = nowMs - maxAgeMs
        var deleted = 0
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".lxd") && file.lastModified() in 1L until cutoff) {
                val key = file.name.removeSuffix(".lxd")
                cachedPropagationDeposits.remove(key)
                if (runCatchingCancellable { file.delete() }.getOrDefault(false)) {
                    deleted++
                }
            }
        }
        return deleted
    }

    private fun pruneDepositCacheIfDue(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - lastCachePruneMs < 3_600_000L) return
        lastCachePruneMs = nowMs
        runCatchingCancellable { pruneDepositCache(nowMs) }
    }

    private fun effectiveRequiredStampCost(session: MailboxSession): Double =
        session.info?.minimumStampCost ?: UNKNOWN_MAILBOX_STAMP_COST

    /**
     * Pre-computes encrypted LXMF + PoW stamp for [eventId] outside `pumpLock` (NEW-5, NEW-7), for the mailbox the message
     * will be offered to first.
     */
    fun preparePropagationDeposit(destHash: String, content: String, eventId: String) {
        sides.routeOf(primaryOf(destHash))?.let { return it.preparePropagationDeposit(destHash, content, eventId) }
        val selfInfo = info ?: return
        val primaryDestHash = legacyToPrimaryContact[destHash] ?: destHash
        // Přímé spojení má při odeslání přednost, stamp by byl zbytečná práce. Když nevyjde, spočítá se až pro zálohu.
        if (directLinks.hasUsableLink(primaryDestHash)) return
        val targets = mailboxTargets(primaryDestHash).map(::mailboxSession)
        val first = targets.firstOrNull() ?: return
        // Cena stampu je v announce schránky; bez něj by se práce mohla spočítat zbytečně levně a uzel by ji odmítl.
        awaitMailboxInfo(first)
        val session = targets.firstOrNull { it.info != null } ?: first
        if (getCachedDepositByKey(depositCacheKey(eventId, primaryDestHash, session.hash), eventId) != null) return
        val encryptedEnvelope = runCatchingCancellable { encryptPayload(selfInfo.deliveryHash, primaryDestHash, content, eventId) }.getOrNull()
            ?: return
        val payloadBytes = BridgeEnvelopeCrypto.encode(encryptedEnvelope).toByteArray(Charsets.UTF_8)
        buildOrLoadPropagationLxd(session, primaryDestHash, payloadBytes, eventId)
    }

    /** Krátce počká na announce schránky, o které ještě nic nevíme; nejvýš jednou za [MAILBOX_INFO_RETRY_MS]. */
    private fun awaitMailboxInfo(session: MailboxSession) {
        val now = System.currentTimeMillis()
        if (session.info != null || !isGatewayOnline || now < session.infoWaitAfterMs) return
        session.infoWaitAfterMs = now + MAILBOX_INFO_RETRY_MS
        requestPathIfNeeded(session.hash)
        while (session.info == null && isGatewayOnline && System.currentTimeMillis() < now + MAILBOX_INFO_WAIT_MS) Thread.sleep(50)
    }

    private fun buildOrLoadPropagationLxd(session: MailboxSession, primaryDestHash: String, payloadBytes: ByteArray, eventId: String): ByteArray? {
        val cacheKey = depositCacheKey(eventId, primaryDestHash, session.hash)
        val lock = depositBuildLocks.computeIfAbsent(eventId) { Any() }
        return synchronized(lock) {
            getCachedDepositByKey(cacheKey, eventId)?.let { return@synchronized it }
            val targetCost = effectiveRequiredStampCost(session)
            if (targetCost > LxmfStamper.MAX_ACCEPTABLE_STAMP_COST) {
                setMailboxStatus(session, unusableStampCost(targetCost))
                return@synchronized null
            }
            // Zpráva připravená pro jinou schránku se použije znovu: stejné bajty = stejný identifikátor, takže
            // schránky, které si zprávy předávají mezi sebou, ji nedrží dvakrát. Počítá se jen nový stamp.
            val encrypted = encryptedForAnotherMailbox(session, primaryDestHash, eventId)
                ?: encryptForMailbox(primaryDestHash, payloadBytes)
                ?: return@synchronized null
            stampFor(session, encrypted, targetCost)?.let { encrypted + it }?.also { putCachedDepositByKey(cacheKey, eventId, it) }
        }
    }

    private fun stampFor(session: MailboxSession, encrypted: ByteArray, targetCost: Double): ByteArray? = runBlocking(Dispatchers.Default) {
        LxmfStamper.generateStamp(
            material = LxmfStamper.transientId(encrypted),
            targetCost = targetCost,
            // LXMF 1.3.2: lxmd ≥ 1.3.1 přijímá stamp bez rozšířeného workblocku, starší jen s 1000 koly.
            expandRounds = session.info?.propagationStampWorkblockRounds() ?: LxmfStamper.PN_WORKBLOCK_ROUNDS,
            isCancelled = { bridgeStopped.get() || !scope.isActive || !isKnownMailbox(session.hash) },
        )
    }

    /**
     * Zkouška schránky [hash]: uloží do ní malou zprávu sám sobě, ověří, že ji schránka nabízí zpátky, a hned
     * ji smaže. Blokující, i půl minuty (práce za uložení). Schránka ještě nemusí být nastavená.
     */
    fun checkMailbox(hash: String): MailboxCheck {
        var result = MailboxCheck.NO_SERVER
        for (bridge in listOf(this) + sides.all()) {
            if (!bridge.isGatewayOnline) continue
            bridge.checkedMailbox = hash
            result = try {
                bridge.checkMailboxHere(bridge.mailboxSession(hash))
            } finally {
                bridge.checkedMailbox = null
            }
            if (result != MailboxCheck.SILENT) break
        }
        if (result == MailboxCheck.WORKS) mailboxCooldown.markOk(hash)
        return result
    }

    private fun checkMailboxHere(session: MailboxSession): MailboxCheck {
        val self = info?.deliveryHash ?: return MailboxCheck.NO_SERVER
        val deadline = System.currentTimeMillis() + MAILBOX_CHECK_WAIT_MS
        if (session.info == null) requestPathIfNeeded(session.hash, force = true)
        while (session.info == null && isGatewayOnline && System.currentTimeMillis() < deadline) Thread.sleep(GATEWAY_READY_POLL_MS)
        val offer = session.info ?: return MailboxCheck.SILENT
        if (!offer.isUsable()) return MailboxCheck.REFUSES
        val encrypted = encryptForMailbox(self, MAILBOX_CHECK_TEXT.toByteArray()) ?: return MailboxCheck.NOT_RETURNED
        val stamp = stampFor(session, encrypted, effectiveRequiredStampCost(session)) ?: return MailboxCheck.NOT_RETURNED
        val id = LxmfStamper.transientId(encrypted)
        return synchronized(session.syncLock) {
            session.retryAtMs = 0L
            val link = ensurePropagationLink(session) ?: return MailboxCheck.SILENT
            // Kdyby zkouška skončila dřív, smaže zprávu nejbližší vyzvednutí; jako příchozí se nikdy nezpracuje.
            markInboxMessageForPurge(session, bytesToHex(id))
            sendIdentifyOnLink(link)
            link.buildEncryptedLinkPacket(RnsContext.NONE, LxmfCodec.packPropagationDepositRaw(encrypted + stamp))?.let(::sendRawRnsPacket)
            var returned = false
            for (attempt in 1..MAILBOX_CHECK_ATTEMPTS) {
                Thread.sleep(MAILBOX_CHECK_PAUSE_MS)
                val listed = executeGetWithErrorHandling(session, link, LxmfCodec.buildGetMessagesRequest(null, null)) ?: break
                returned = listed.items.any { it is ByteArray && it.contentEquals(id) }
                if (returned) break
            }
            if (returned) executeGetWithErrorHandling(session, link, LxmfCodec.buildGetMessagesRequest(emptyList(), listOf(id)))
            when {
                returned -> MailboxCheck.WORKS
                session.status.state == PropagationAccessState.NO_ACCESS -> MailboxCheck.NO_ACCESS
                else -> MailboxCheck.NOT_RETURNED
            }
        }
    }

    private fun encryptedForAnotherMailbox(session: MailboxSession, primaryDestHash: String, eventId: String): ByteArray? =
        mailboxTargets(primaryDestHash).asSequence()
            .filter { it != session.hash }
            .mapNotNull { getCachedDepositByKey(depositCacheKey(eventId, primaryDestHash, it), eventId) }
            .firstOrNull { it.size > LxmfStamper.STAMP_SIZE }
            ?.let { it.copyOf(it.size - LxmfStamper.STAMP_SIZE) }

    private fun encryptForMailbox(primaryDestHash: String, payloadBytes: ByteArray): ByteArray? {
        val selfInfo = info ?: return null
        val edPriv = ed25519PrivKey ?: return null
        val recipientKey = if (primaryDestHash == selfInfo.deliveryHash) selfInfo.publicKeyB64 else registeredContacts[primaryDestHash]
        val recPubBytes = recipientKey?.let { Base64.getDecoder().decode(it) }?.takeIf { it.size >= 64 } ?: return null
        // Bezpečnostní audit M5: na ratchet příjemce, pokud ho známe z čerstvého announce (jako RNS Identity.encrypt).
        val recXPub32 = freshPeerRatchet(primaryDestHash) ?: recPubBytes.copyOfRange(0, 32)
        val recIdent16 = MessageDigest.getInstance("SHA-256").digest(recPubBytes.copyOf(64)).copyOf(16)
        val lxmfWire = LxmfCodec.pack(
            destinationHash = primaryDestHash,
            sourceHash = selfInfo.deliveryHash,
            edPriv = edPriv,
            content = payloadBytes,
        )
        return LxmfCodec.encryptPropagationPayload(
            lxmfWire = lxmfWire,
            recipientX25519Pub32 = recXPub32,
            recipientIdentityHash16 = recIdent16,
        )
    }

    private enum class DepositAttemptResult { STARTED, SKIPPED, FAILED_EMITTED }

    /** Výsledek pokusu u jedné schránky; konečné selhání se hlásí, až když nezbývá žádná jiná. */
    private sealed interface MailboxAttempt {
        data object Started : MailboxAttempt
        data object Unavailable : MailboxAttempt
        data class TooLarge(val actualBytes: Int, val maxBytes: Long) : MailboxAttempt
    }

    /** Největší deposit, který uzel přijme: per-sync limit `[4]` (LXMRouter.py:2555-2559), viz [LxmfPropagationNodeInfo.maxDepositBytes]. */
    internal fun maxPropagationEnvelopeBytes(pnInfo: LxmfPropagationNodeInfo? = propagationNodeInfo): Long? =
        pnInfo?.maxDepositBytes()

    private fun failDepositOverPnLimit(eventId: String, attempt: MailboxAttempt.TooLarge): DepositAttemptResult {
        val sizeKb = (attempt.actualBytes.toLong() + 999L) / 1000L
        val limitKb = attempt.maxBytes / 1000L
        PLog.w("PulseSync") { "LXMF deposit $eventId překročil limit uzlu: ${attempt.actualBytes}B > ${attempt.maxBytes}B" }
        // TOO_LARGE = trvalé selhání: outbox položku neopakuje (FAILED_PERMANENT) a UI ukáže důvod.
        emitEvent(BridgeEvent.Delivery(eventId, "FAILED", "${app.pulse4.sync.TransportResult.TOO_LARGE}: ${sizeKb} KB > ${limitKb} KB"))
        return DepositAttemptResult.FAILED_EMITTED
    }

    private fun sendViaLxmfPropagation(destHash: String, payloadBytes: ByteArray, eventId: String): Boolean =
        sendViaLxmfPropagationDetailed(destHash, payloadBytes, eventId) == DepositAttemptResult.STARTED

    /** Nabídne zprávu schránkám podle [mailboxTargets], dokud ji některá nezačne přijímat. */
    private fun sendViaLxmfPropagationDetailed(
        destHash: String,
        payloadBytes: ByteArray,
        eventId: String,
    ): DepositAttemptResult {
        val primaryDestHash = legacyToPrimaryContact[destHash] ?: destHash
        if (depositProgress.size > 4096) depositProgress.clear()
        val progress = depositProgress.computeIfAbsent(eventId) { DepositProgress() }
        val targets = mailboxTargets(primaryDestHash).filter { it !in progress.refusedBy }
        var tooLarge: MailboxAttempt.TooLarge? = null
        var unavailable = false
        for ((index, hash) in targets.withIndex()) {
            progress.hasAlternative = index < targets.lastIndex
            val attempt = runCatchingCancellable { depositTo(mailboxSession(hash), progress, primaryDestHash, payloadBytes, eventId) }
                .getOrDefault(MailboxAttempt.Unavailable)
            when (attempt) {
                MailboxAttempt.Started -> return DepositAttemptResult.STARTED
                MailboxAttempt.Unavailable -> unavailable = true
                is MailboxAttempt.TooLarge -> tooLarge = attempt
            }
        }
        return tooLarge?.takeIf { !unavailable }?.let { failDepositOverPnLimit(eventId, it) } ?: DepositAttemptResult.SKIPPED
    }

    private fun depositTo(
        session: MailboxSession,
        progress: DepositProgress,
        primaryDestHash: String,
        payloadBytes: ByteArray,
        eventId: String,
    ): MailboxAttempt {
        val maxEnvelopeBytes = maxPropagationEnvelopeBytes(session.info)
        if (maxEnvelopeBytes != null && payloadBytes.size.toLong() > maxEnvelopeBytes) return overLimit(session, payloadBytes.size, maxEnvelopeBytes)
        val cacheKey = depositCacheKey(eventId, primaryDestHash, session.hash)
        val lxd = buildOrLoadPropagationLxd(session, primaryDestHash, payloadBytes, eventId) ?: return MailboxAttempt.Unavailable
        progress.cacheKeys[session.hash] = cacheKey

        val depositEnvelope = LxmfCodec.packPropagationDepositRaw(lxd)
        if (maxEnvelopeBytes != null && depositEnvelope.size.toLong() > maxEnvelopeBytes) {
            return overLimit(session, depositEnvelope.size, maxEnvelopeBytes)
        }
        val link = ensurePropagationLink(session) ?: return MailboxAttempt.Unavailable
        val started = if (depositEnvelope.size > link.mdu) {
            startResourceDeposit(session, link, depositEnvelope, eventId)
        } else {
            sendPacketDeposit(link, depositEnvelope, eventId, cacheKey)
        }
        return if (started) MailboxAttempt.Started else MailboxAttempt.Unavailable
    }

    private fun overLimit(session: MailboxSession, actualBytes: Int, maxBytes: Long): MailboxAttempt.TooLarge {
        val detail = tr(
            "Zpráva překračuje limit propagation uzlu (${(actualBytes.toLong() + 999L) / 1000L} KB > ${maxBytes / 1000L} KB)",
            "The message exceeds the mailbox limit (${(actualBytes.toLong() + 999L) / 1000L} KB > ${maxBytes / 1000L} KB)",
        )
        setMailboxStatus(session, session.status.copy(detail = detail))
        return MailboxAttempt.TooLarge(actualBytes, maxBytes)
    }

    private fun startResourceDeposit(session: MailboxSession, link: RnsLinkSession, deposit: ByteArray, eventId: String): Boolean {
        val resHashHex = runOnResourceDispatcher {
            session.resources.startOutbound(link = link, data = deposit, eventId = eventId, sendPacket = ::sendRawRnsPacket)
        } ?: return false
        PLog.i("PulseSync") { "Zahájen RNS Resource deposit (${deposit.size}B > MDU ${link.mdu}B, res=${resHashHex.take(8)})" }
        return true
    }

    private fun sendPacketDeposit(link: RnsLinkSession, deposit: ByteArray, eventId: String, cacheKey: String): Boolean {
        val pkt = link.buildEncryptedLinkPacket(context = RnsContext.NONE, plaintext = deposit) ?: return false
        val pktHash = RnsCrypto.packetHash(pkt)
        val pktHashHex = bytesToHex(pktHash)
        pendingLinkProofs[pktHashHex] = PendingDeposit(
            eventId = eventId,
            packetHash32 = pktHash,
            sentAtMs = System.currentTimeMillis(),
            linkIdHex = link.linkIdHex,
            cacheKey = cacheKey,
        )
        val linkList = activeLinkPacketDeposits.computeIfAbsent(link.linkIdHex) { mutableListOf() }
        synchronized(linkList) { linkList.add(eventId to cacheKey) }
        val sent = sendRawRnsPacket(pkt)
        if (sent) {
            PLog.i("PulseSync") { "Odeslán LXMF deposit (${deposit.size}B, čeká na PROOF)" }
        } else {
            pendingLinkProofs.remove(pktHashHex)
            removeActivePacketDeposit(link.linkIdHex, eventId)
        }
        return sent
    }

    private fun sendIdentifyOnLink(link: RnsLinkSession, force: Boolean = false): Boolean {
        if (!force && link.identified) return true
        val xPriv = x25519PrivKey ?: return false
        val xPub = xPriv.generatePublicKey().encoded
        val edPriv = ed25519PrivKey ?: return false
        val edPub = edPriv.generatePublicKey().encoded
        val idPkt = link.buildIdentifyPacket(xPub + edPub, edPriv) ?: return false
        return sendRawRnsPacket(idPkt)
    }

    private fun awaitGetResponse(session: MailboxSession, link: RnsLinkSession, reqData: List<Any?>, timeoutMs: Long = 15_000L): GetResponse? {
        val future = CompletableFuture<GetResponse>()
        val request = link.buildRequestPacket(LxmfCodec.MESSAGE_GET_PATH, reqData)
        if (request == null) {
            // C-01: požadavek se nevešel do MDU linku (nebo link není aktivní); dřív se to dělo potichu.
            PLog.w("PulseSync") { "LXMF /get požadavek nejde odeslat (MDU linku ${link.mdu}B, stav ${link.state})" }
            return null
        }
        val (reqId, reqPkt) = request
        synchronized(session.getLock) {
            session.pendingGetResponse?.cancel(false)
            session.pendingGetResponse = future
            session.pendingGetRequestId = reqId
        }
        runOnResourceDispatcher {
            session.resources.registerPendingResponse(reqId, maxResponseSize = RnsResourceConstants.DEFAULT_MAX_DECOMPRESSED_SIZE)
        }
        if (!sendRawRnsPacket(reqPkt)) {
            synchronized(session.getLock) {
                if (session.pendingGetResponse === future) {
                    session.pendingGetResponse = null
                    session.pendingGetRequestId = null
                }
            }
            runOnResourceDispatcher { session.resources.clearPendingResponse(reqId) }
            tearDownPropagationLink(session, link)
            return null
        }

        // R4-8: místo pevného 60s stropu idle timeout – postupující stahování (až 2 MB) se neutne.
        val result: GetResponse? = IdleTimeoutWaiter.await(
            future = future,
            lastActivityMs = { runOnResourceDispatcher { session.resources.activeResponseLastActivityMs(reqId) } },
            responseTimeoutMs = timeoutMs,
        )
        synchronized(session.getLock) {
            if (session.pendingGetResponse === future) {
                session.pendingGetResponse = null
                session.pendingGetRequestId = null
            }
        }
        runOnResourceDispatcher { session.resources.clearPendingResponse(reqId) }
        if (result == null) {
            tearDownPropagationLink(session, link)
        }
        return result
    }

    private fun executeGetWithErrorHandling(
        session: MailboxSession,
        link: RnsLinkSession,
        reqData: List<Any?>,
        allowRetryOnNoIdentity: Boolean = true,
    ): GetResponse.Messages? {
        val resp = awaitGetResponse(session, link, reqData) ?: return null
        return when (resp) {
            is GetResponse.Messages -> {
                session.throttleBackoffMs = 0L
                session.throttledUntilMs = 0L
                if (session.status.state != PropagationAccessState.UNUSABLE_STAMP_COST) {
                    setMailboxStatus(
                        session,
                        PropagationNodeStatus(
                            state = PropagationAccessState.OK,
                            stampCost = ceil(effectiveRequiredStampCost(session)).toInt(),
                        ),
                    )
                }
                resp
            }
            is GetResponse.NullOrInvalid -> {
                PLog.w("PulseSync") { "LXMF propagation node vrátil prázdnou (null) odpověď na /get" }
                null
            }
            is GetResponse.Error -> when (resp.code) {
                LxmfCodec.ERROR_NO_IDENTITY -> {
                    setMailboxStatus(
                        session,
                        PropagationNodeStatus(
                            state = PropagationAccessState.NO_IDENTITY,
                            detail = tr("Uzel požaduje identifikaci linku (NO_IDENTITY)", "The mailbox requires link identification (NO_IDENTITY)"),
                        ),
                    )
                    if (allowRetryOnNoIdentity && sendIdentifyOnLink(link, force = true)) {
                        executeGetWithErrorHandling(session, link, reqData, allowRetryOnNoIdentity = false)
                    } else {
                        tearDownPropagationLink(session, link)
                        null
                    }
                }
                LxmfCodec.ERROR_NO_ACCESS -> {
                    setMailboxStatus(
                        session,
                        PropagationNodeStatus(
                            state = PropagationAccessState.NO_ACCESS,
                            detail = tr("Uzel odepřel přístup ke schránce (NO_ACCESS)", "The server denied access to the mailbox (NO_ACCESS)"),
                        ),
                    )
                    PLog.w("PulseSync") { "LXMF propagation node vrátil ERROR_NO_ACCESS (0xF1)" }
                    mailboxCooldown.markFailed(session.hash)
                    tearDownPropagationLink(session, link)
                    null
                }
                LxmfCodec.ERROR_THROTTLED -> {
                    val nextBackoff = if (session.throttleBackoffMs <= 0L) 30_000L else minOf(session.throttleBackoffMs * 2L, 300_000L)
                    session.throttleBackoffMs = nextBackoff
                    val untilMs = System.currentTimeMillis() + nextBackoff
                    session.throttledUntilMs = untilMs
                    setMailboxStatus(
                        session,
                        PropagationNodeStatus(
                            state = PropagationAccessState.THROTTLED,
                            detail = tr("Uzel omezil rychlost požadavků (THROTTLED)", "The server is limiting requests (THROTTLED)"),
                            throttledUntilMs = untilMs,
                        ),
                    )
                    PLog.w("PulseSync") { "LXMF propagation node vrátil ERROR_THROTTLED (0xF6), backoff ${nextBackoff}ms" }
                    null
                }
                else -> {
                    PLog.w("PulseSync") { "LXMF propagation node vrátil chybu /get: 0x${resp.code.toString(16)}" }
                    null
                }
            }
        }
    }

    /**
     * Vyzvedne čekající zašifrované zprávy z vlastních schránek. Ze schránky, která je na řadě, při každém volání;
     * z ostatních jednou za [BACKUP_INBOX_SYNC_MS], protože tam kontakty ukládají, jen když se k první nedostanou.
     */
    fun syncInbox(budgetMs: Long = INBOX_SYNC_BUDGET_MS, onEnvelope: ((BridgeEvent.Message) -> Boolean)? = null) {
        val startedAtMs = System.currentTimeMillis()
        syncOwnInbox(budgetMs, onEnvelope)
        // Přes ostatní servery už jen schránky, ke kterým se tentokrát nedostal žádný předchozí.
        for (side in sides.all()) side.syncMissedInbox(startedAtMs, budgetMs, onEnvelope)
    }

    private fun syncMissedInbox(sinceMs: Long, budgetMs: Long, onEnvelope: ((BridgeEvent.Message) -> Boolean)?) {
        if (!isGatewayOnline || info == null) return
        val deadline = System.currentTimeMillis() + budgetMs
        for (mailbox in PreferredOrder.usable(ownMailboxes(), currentTransport())) {
            if (System.currentTimeMillis() >= deadline) return
            val missed = (lastInboxSyncAtMs[mailbox.hash] ?: 0L) < sinceMs
            if (missed && !mailboxCooldown.isCooling(mailbox.hash)) syncMailbox(mailboxSession(mailbox.hash), deadline, onEnvelope)
        }
    }

    private fun syncOwnInbox(budgetMs: Long, onEnvelope: ((BridgeEvent.Message) -> Boolean)?) {
        if (currentNetworkMode() == NetworkMode.LOCAL_ONLY || !isGatewayOnline || info == null) return
        val deadline = System.currentTimeMillis() + budgetMs
        val visited = HashSet<String>()
        var next = currentPropagationNode()
        while (next.length == 32 && visited.add(next)) {
            syncMailbox(mailboxSession(next), deadline, onEnvelope)
            // Když schránka na řadě právě selhala, je na řadě další; jinak se dojde k zálohám níže.
            next = currentPropagationNode()
        }
        for (backup in PreferredOrder.usable(ownMailboxes(), currentTransport())) {
            val now = System.currentTimeMillis()
            if (now >= deadline) return
            val due = now - (lastInboxSyncAtMs[backup.hash] ?: 0L) >= BACKUP_INBOX_SYNC_MS
            if (due && !mailboxCooldown.isCooling(backup.hash) && visited.add(backup.hash)) {
                syncMailbox(mailboxSession(backup.hash), deadline, onEnvelope)
            }
        }
    }

    /**
     * Jedna schránka přes aktivní RNS Link (dvoufázový /get + purge).
     *
     * Po jednom výpisu (fáze 1) stahuje po dávkách, dokud něco zbývá a není [deadline] (C-08); každá dávka se
     * ořízne na MDU linku (C-01) a stažené zprávy se na uzlu mažou hned v dalším kole, ne až při příštím pumpu.
     */
    private fun syncMailbox(session: MailboxSession, deadline: Long, onEnvelope: ((BridgeEvent.Message) -> Boolean)?) =
        synchronized(session.syncLock) { syncMailboxLocked(session, deadline, onEnvelope) }

    private fun syncMailboxLocked(session: MailboxSession, deadline: Long, onEnvelope: ((BridgeEvent.Message) -> Boolean)?) {
        if (System.currentTimeMillis() < session.throttledUntilMs) return
        val link = ensurePropagationLink(session) ?: return
        sendIdentifyOnLink(link, force = false)

        // Fáze 1: [null, null] -> seznam dostupných transient ID
        val phase1 = executeGetWithErrorHandling(session, link, LxmfCodec.buildGetMessagesRequest(null, null)) ?: return
        lastInboxSyncAtMs[session.hash] = System.currentTimeMillis()
        val availableIds = phase1.items.mapNotNull { it as? ByteArray }
        // Tutéž zprávu mohla mít i jiná schránka: co je stažené odjinud, se tady jen smaže.
        val alreadyHere = synchronized(downloadedTransientIds) { availableIds.map(::bytesToHex).filter { it in downloadedTransientIds } }
        synchronized(session.pendingPurgeIds) { session.pendingPurgeIds.addAll(alreadyHere) }
        val queue = ArrayDeque(
            synchronized(downloadedTransientIds) { availableIds.filter { bytesToHex(it) !in downloadedTransientIds } },
        )
        // Zprávy, které uzel v odpovědi vynechal (nevešly se do limitu odpovědi): zkusí se znovu po ostatních.
        val skipped = ArrayList<ByteArray>()
        var progressInPass = false
        while (true) {
            if (System.currentTimeMillis() >= deadline) {
                // Čas vypršel: už jen smazat na uzlu, co je stažené; zbytek počká na další pump.
                queue.clear()
                skipped.clear()
            }
            if (queue.isEmpty() && progressInPass) {
                queue.addAll(skipped)
                skipped.clear()
                progressInPass = false
            }
            val haves = synchronized(session.pendingPurgeIds) { session.pendingPurgeIds.map { hexToBytes(it) } }
            // Fáze 2: [wants, haves, limit] -> stažení nových zpráv (limit v KB dle LXMRouter.py:1746) a purge zpracovaných
            val batch = LxmfInboxBatch.plan(queue, haves, INBOX_TRANSFER_LIMIT_KB, link.mdu)
            if (batch.isEmpty) return
            val phase2 = executeGetWithErrorHandling(session, link, batch.requestData(INBOX_TRANSFER_LIMIT_KB)) ?: return
            // N-4: purge IDs only after Phase 2 succeeds without error
            if (batch.haves.isNotEmpty()) {
                synchronized(session.pendingPurgeIds) {
                    batch.haves.forEach { session.pendingPurgeIds.remove(bytesToHex(it)) }
                }
            }
            repeat(batch.wants.size) { queue.removeFirst() }
            val returned = HashSet<String>()
            for (item in phase2.items) {
                val storedBytes = item as? ByteArray ?: continue
                val tidHex = bytesToHex(LxmfStamper.transientId(storedBytes))
                returned += tidHex
                if (processInboxMessage(storedBytes, onEnvelope)) markInboxMessageForPurge(session, tidHex)
            }
            batch.wants.filterTo(skipped) { bytesToHex(it) !in returned }
            if (returned.isNotEmpty()) progressInPass = true
        }
    }

    private fun markInboxMessageForPurge(session: MailboxSession, tidHex: String) {
        synchronized(downloadedTransientIds) {
            downloadedTransientIds.add(tidHex)
            if (downloadedTransientIds.size > 1024) {
                downloadedTransientIds.iterator().let { it.next(); it.remove() }
            }
        }
        synchronized(session.pendingPurgeIds) {
            session.pendingPurgeIds.add(tidHex)
            if (session.pendingPurgeIds.size > 1024) {
                session.pendingPurgeIds.iterator().let { it.next(); it.remove() }
            }
        }
    }

    /**
     * Zpracuje jednu zprávu staženou ze schránky.
     * @return `true`, když se má na uzlu smazat: byla přijata, nebo je trvale nezpracovatelná (audit H-7: chyba
     * dešifrování/podpisu či neznámý kontakt nesmí schránku natrvalo zablokovat). `false` = zkusit příště znovu.
     */
    private fun processInboxMessage(storedBytes: ByteArray, onEnvelope: ((BridgeEvent.Message) -> Boolean)?): Boolean {
        val selfInfo = info
        val xPriv = x25519PrivKey
        if (selfInfo == null || xPriv == null) return false
        val lxmfWire = LxmfCodec.unpackPropagationMessage(
            storedBytes,
            xPriv,
            hexToBytes(selfInfo.identityHash),
            ratchetPrivs = ratchetRing().map { it.privateKey },
        )
        val msg = lxmfWire?.let { LxmfCodec.unpack(it) }
        val senderEdPub = msg?.let { m -> contactKey(m.sourceHash)?.let { decodeContactPubKey64(it) } }?.second
        val decoded = if (lxmfWire != null && msg != null && senderEdPub != null &&
            LxmfCodec.unpack(lxmfWire, senderEdPub.encoded)?.signatureValid == true
        ) {
            decodeIncomingEncryptedEnvelope(String(msg.content, Charsets.UTF_8), selfInfo.deliveryHash)
        } else {
            noteInboxStranger(msg?.takeIf { senderEdPub == null }, selfInfo.deliveryHash)
            null
        }
        return when {
            decoded == null -> true
            onEnvelope != null -> onEnvelope(decoded)
            else -> {
                emitEvent(decoded)
                true
            }
        }
    }

    private fun decodeIncomingEncryptedEnvelope(rawJson: String, selfHash: String): BridgeEvent.Message? {
        val xPriv = x25519PrivKey ?: return null
        val expectedRecipients = buildSet {
            add(selfHash)
            legacyDeliveryHash?.let(::add)
        }
        val result = BridgeEnvelopeCrypto.decryptToBridgeMessage(
            rawJson = rawJson,
            xPriv = xPriv,
            expectedRecipients = expectedRecipients,
            lookupContactPubKeyB64 = ::contactKey,
            normalizeSource = ::primaryOf,
            ratchetPrivForId = ::ownRatchetPrivForId,
        )
        return if (result != null) {
            val (dec, msg) = result
            PLog.i("PulseSync") { "Úspěšně dešifrována zpráva od ${msg.source} (v=${dec.version}, len=${msg.content.length})" }
            msg
        } else {
            PLog.w("PulseSync") { "Dešifrování nebo ověření podpisu příchozí obálky selhalo" }
            noteUnknownSender(rawJson, selfHash)
            null
        }
    }

    /**
     * H2-01: zprávu od odesílatele mimo kontakty nejde přijmout ani nechat ve schránce (audit H-7), ale aplikace se o ní
     * dozví: ověřený pozdrav jako žádost o spárování, cokoli jiného jako stopa „ozval se neznámý odesílatel“.
     */
    private fun noteUnknownSender(rawJson: String, selfHash: String, lxmfSource: String? = null) {
        val handler = (root ?: this).onUnknownSender
        val xPriv = x25519PrivKey
        if (handler == null || xPriv == null) return
        val expectedRecipients = buildSet {
            add(selfHash)
            legacyDeliveryHash?.let(::add)
        }
        val stranger = runCatchingCancellable {
            BridgeEnvelopeCrypto.triageUnknownSender(
                rawJson, xPriv, expectedRecipients, System.currentTimeMillis(), { derivePrimaryDeliveryHash(it) }, ::ownRatchetPrivForId,
            )
        }.getOrNull() ?: return
        val known = contactKey(stranger.address) != null
        if (!known && (lxmfSource == null || lxmfSource.equals(stranger.address, ignoreCase = true))) {
            runCatchingCancellable { handler(stranger) }
        }
    }

    /** Zpráva ze schránky od odesílatele, jehož klíč neznáme (podpis proto ověřit nejde); `null` = není co hlásit. */
    private fun noteInboxStranger(msg: LxmfMessage?, selfHash: String) {
        if (msg != null) noteUnknownSender(String(msg.content, Charsets.UTF_8), selfHash, msg.sourceHash)
    }

    /** Vrací primární hash ověřeného odesílatele, nebo null. */
    private fun processIncomingEncryptedEnvelope(rawJson: String, selfHash: String): String? {
        val msg = decodeIncomingEncryptedEnvelope(rawJson, selfHash) ?: return null
        emitEvent(msg)
        return msg.source
    }

    private fun decodeContactPubKey64(pubKeyB64: String): Pair<X25519PublicKeyParameters, Ed25519PublicKeyParameters>? = runCatchingCancellable {
        val raw = Base64.getDecoder().decode(pubKeyB64)
        if (raw.size != 64) return null
        X25519PublicKeyParameters(raw, 0) to Ed25519PublicKeyParameters(raw, 32)
    }.getOrNull()

    internal fun encryptPayload(sender: String, recipient: String, content: String, eventId: String): EncryptedEnvelope {
        val recPubKeyB64 = registeredContacts[recipient]
            ?: throw IllegalStateException("Unknown recipient public key for E2EE v3")
        val edPriv = ed25519PrivKey
            ?: throw IllegalStateException("Missing Ed25519 identity key for E2EE v3")
        return BridgeEnvelopeCrypto.encrypt(
            sender = sender,
            recipient = recipient,
            content = content,
            eventId = eventId,
            edPriv = edPriv,
            recipientPubKeyB64 = recPubKeyB64,
            recipientRatchetPub32 = freshPeerRatchet(recipient),
        )
    }

    internal fun decryptPayload(env: EncryptedEnvelope): String? = runCatchingCancellable {
        val xPriv = x25519PrivKey ?: return null
        val selfHash = info?.deliveryHash ?: return null
        val expectedRecipients = buildSet {
            add(selfHash)
            legacyDeliveryHash?.let(::add)
        }
        BridgeEnvelopeCrypto.decrypt(
            envelope = env,
            xPriv = xPriv,
            expectedRecipients = expectedRecipients,
            lookupContactPubKeyB64 = ::contactKey,
            ratchetPrivForId = ::ownRatchetPrivForId,
        )?.content
    }.getOrNull()

    fun drainEvents(): List<BridgeEvent> {
        synchronized(pendingEvents) {
            val list = pendingEvents.toList()
            pendingEvents.clear()
            return list
        }
    }

    internal fun setGatewayOnlineForTest(online: Boolean) {
        isGatewayOnline = online
    }

    internal fun setPropagationLinkForTest(link: RnsLinkSession?) {
        val session = mailboxSession(link?.destinationHash?.lowercase() ?: currentPropagationNode())
        synchronized(session.linkLock) { session.link = link }
    }

    internal fun addPendingPurgeIdForTest(tidHex: String) {
        val session = mailboxSession(currentPropagationNode())
        synchronized(session.pendingPurgeIds) { session.pendingPurgeIds.add(tidHex) }
    }

    internal fun pendingPurgeIdsSnapshotForTest(): Set<String> {
        val session = mailboxSession(currentPropagationNode())
        return synchronized(session.pendingPurgeIds) { session.pendingPurgeIds.toSet() }
    }

    internal fun pendingLinkProofsCountForTest(): Int = pendingLinkProofs.size
    internal fun pendingPostProofsCountForTest(): Int = pendingPostProofDeposits.size
    internal fun activeOutboundResourceCountForTest(): Int = runOnResourceDispatcher {
        mailboxes.values.sumOf { it.resources.activeOutboundCount() }
    }

    internal fun sendViaLxmfPropagationForTest(destHash: String, payloadBytes: ByteArray, eventId: String): Boolean =
        sendViaLxmfPropagation(destHash, payloadBytes, eventId)

    fun statusJson(): String {
        val hasLocal = localServerSocket != null && !localServerSocket!!.isClosed
        val peerCount = localPeerMap.size
        val gwOnline = isGatewayOnline
        val lxmfReady = mailboxes[currentPropagationNode()]?.link?.state == RnsLinkSession.State.ACTIVE
        val propStatus = _propagationStatus.value
        return """{"status":"online","propagationAccess":"${propStatus.state.name}","interfaces":[{"name":"Local Wi-Fi (mDNS)","online":$hasLocal,"peers":$peerCount},{"name":"Reticulum TCP Gateway","online":$gwOnline},{"name":"LXMF Propagation","online":$lxmfReady,"accessState":"${propStatus.state.name}"}]}"""
    }
}

/**
 * Audit 2026-12 (4): reads under one overall monotonic deadline. Before each read the socket timeout is set to the time
 * that is left, and an expired deadline ends the read with a timeout.
 */
internal class DeadlineInputStream(
    private val socket: java.net.Socket,
    private val inner: java.io.InputStream,
    private val deadlineNs: Long,
) : java.io.InputStream() {
    private fun arm() {
        val remMs = (deadlineNs - System.nanoTime()) / 1_000_000L
        if (remMs <= 0) throw java.net.SocketTimeoutException("LAN exchange deadline exceeded")
        socket.soTimeout = remMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    override fun read(): Int {
        arm()
        return inner.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        arm()
        return inner.read(b, off, len)
    }

    override fun available(): Int = inner.available()
    override fun close() = inner.close()
}
