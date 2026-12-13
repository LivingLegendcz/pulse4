package app.pulse4.garmin.ble

import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Spojení s hodinkami z pohledu protokolu: zápis paketu a proud notifikací. Android implementace je nad
 * `BluetoothGatt`, testy používají simulátor hodinek ([app.pulse4.garmin.ble.sim.FakeGarminWatch]).
 */
interface GattLink {
    /** Maximální délka jednoho zápisu (ATT MTU − 3). */
    val maxWriteSize: Int

    /** Zápis jednoho paketu (write without response). Implementace musí dodržet pořadí. */
    suspend fun write(packet: ByteArray)

    /** Notifikace z hodinek v pořadí příchodu. Uzavření kanálu = odpojení. */
    val incoming: ReceiveChannel<ByteArray>
}

/** Záznam provozu (diagnostika). Výchozí implementace nic nezapisuje. */
interface TrafficRecorder {
    fun tx(packet: ByteArray) {}
    fun rx(packet: ByteArray) {}
    fun note(text: String) {}

    object None : TrafficRecorder
}

/** Nastavení relace. Časové limity jsou volné, protože hodinky během synchronizace občas na chvíli „zamrznou“. */
data class GfdiSessionConfig(
    /** Náhodné 64bitové ID klienta pro ML; stejné ID mezi spojeními umožní hodinkám zavřít staré kanály. */
    val clientId: Long,
    val host: HostInformation = HostInformation(),
    val zone: ZoneId = ZoneId.systemDefault(),
    val handshakeTimeoutMs: Long = 20_000,
    val responseTimeoutMs: Long = 15_000,
    /** První spárování: po handshaku se pošlou události dokončení párování a průvodce nastavením. */
    val firstPairing: Boolean = false,
)

/** Výsledek navázání relace. */
data class GfdiConnected(val device: DeviceInformation, val watchConfiguration: Configuration?, val gfdiHandle: Int)

/**
 * Relace GFDI nad vrstvou ML. Postup navázání (každý krok je v záznamu provozu, viz [TrafficRecorder]):
 * 1. zavřít případné staré kanály tohoto klienta (CLOSE_ALL),
 * 2. zaregistrovat službu GFDI a dostat handle,
 * 3. přijmout DEVICE_INFORMATION a odpovědět údaji hostitele,
 * 4. vyměnit si CONFIGURATION,
 * 5. oznámit SYNC_READY (u prvního párování i PAIR_COMPLETE a SETUP_WIZARD_COMPLETE).
 *
 * Zprávy, na které hodinky čekají odpověď a které nesouvisí s přenosem souborů (čas, ověření, protobuf), vyřizuje
 * [dispatch] automaticky. Ostatní jdou do schránky, ze které si je bere [expect].
 */
class GfdiSession(
    private val link: GattLink,
    private val config: GfdiSessionConfig,
    private val recorder: TrafficRecorder = TrafficRecorder.None,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val writeMutex = Mutex()
    // Horní meze: hodinky (nebo útočník vydávající se za ně) nesmí nekonečným proudem zpráv vyčerpat paměť.
    private val mgmt = Channel<MlMgmt>(MAX_MGMT)
    private val inbox = Channel<GfdiMessage>(MAX_INBOX)
    private val stash = ArrayDeque<GfdiMessage>()
    private val assembler = CobsFrameAssembler()
    private var dispatchJob: Job? = null

    @Volatile var gfdiHandle: Int = -1
        private set

    @Volatile var syncRequested: Boolean = false
        private set

    /** Počet rámců, které nešly dekódovat (CRC, délka). Diagnostika do UI. */
    @Volatile var badFrames: Int = 0
        private set

    fun start(scope: CoroutineScope) {
        check(dispatchJob == null) { "Relace už běží" }
        dispatchJob = scope.launch { dispatch() }
    }

    fun stop() {
        dispatchJob?.cancel()
        inbox.close()
        mgmt.close()
    }

    suspend fun connect(): GfdiConnected {
        withTimeoutOrNull(RELAXED_MS) {
            sendMgmt(MlMgmt.CloseAllRequest(config.clientId))
            // Starší firmware na CLOSE_ALL neodpovídá; po krátké pauze pokračujeme registrací.
            var closed = false
            while (!closed) closed = mgmt.receive() is MlMgmt.CloseAllResponse
        } ?: recorder.note("CLOSE_ALL bez odpovědi, pokračuji")

        sendMgmt(MlMgmt.RegisterRequest(config.clientId, MlService.GFDI.code))
        val reg = withTimeout(config.handshakeTimeoutMs) {
            var r: MlMgmt.RegisterResponse? = null
            while (r == null) {
                val m = mgmt.receive()
                if (m is MlMgmt.RegisterResponse && m.service == MlService.GFDI.code) r = m
            }
            r
        }
        if (!reg.ok || reg.handle == 0) throw GarminProtocolException("Hodinky odmítly registraci GFDI (stav ${reg.status})")
        if (reg.clientId != config.clientId) recorder.note("Odpověď na registraci pro jiné ID klienta (${reg.clientId})")
        if (reg.reliable != 0) recorder.note("Hodinky nabízejí spolehlivý režim MLR, používám nespolehlivý ML (neověřeno)")
        gfdiHandle = reg.handle
        recorder.note("GFDI handle=${reg.handle}")

        val infoMsg = expect(config.handshakeTimeoutMs) { it.id == GfdiId.DEVICE_INFORMATION }
        val info = DeviceInformation.parse(infoMsg)
        send(config.host.toResponse())
        recorder.note("Hodinky: ${info.deviceModel} (${info.deviceName}), produkt ${info.productNumber}, FW ${info.softwareVersionLabel}")

        val watchConfig = expectOrNull(config.handshakeTimeoutMs) { it.id == GfdiId.CONFIGURATION }?.let {
            send(GfdiResponse.ack(GfdiId.CONFIGURATION).toMessage())
            Configuration.parse(it)
        }
        send(Configuration.host().toMessage())
        if (config.firstPairing) {
            send(SystemEvent.PAIR_COMPLETE.toMessage())
            send(SystemEvent.SETUP_WIZARD_COMPLETE.toMessage())
        }
        send(SystemEvent.SYNC_READY.toMessage())
        send(SystemEvent.HOST_DID_ENTER_FOREGROUND.toMessage())
        return GfdiConnected(info, watchConfig, reg.handle)
    }

    suspend fun send(msg: GfdiMessage) {
        check(gfdiHandle > 0) { "GFDI kanál není otevřený" }
        val wire = GfdiCodec.toWire(msg)
        writeMutex.withLock {
            for (p in MultiLink.split(gfdiHandle, wire, link.maxWriteSize)) {
                recorder.tx(p)
                link.write(p)
            }
        }
    }

    private suspend fun sendMgmt(m: MlMgmt) {
        val p = MultiLink.encode(m)
        writeMutex.withLock {
            recorder.tx(p)
            link.write(p)
        }
    }

    /** Další zpráva splňující podmínku; neodpovídající zprávy zůstanou ve schránce pro pozdější [expect]. */
    suspend fun expect(timeoutMs: Long = config.responseTimeoutMs, predicate: (GfdiMessage) -> Boolean): GfdiMessage =
        expectOrNull(timeoutMs, predicate) ?: throw GarminProtocolException("Vypršel čas čekání na odpověď hodinek ($timeoutMs ms)")

    suspend fun expectOrNull(timeoutMs: Long = config.responseTimeoutMs, predicate: (GfdiMessage) -> Boolean): GfdiMessage? {
        stash.firstOrNull(predicate)?.let {
            stash.remove(it)
            return it
        }
        return withTimeoutOrNull(timeoutMs) {
            var found: GfdiMessage? = null
            while (found == null) {
                val r = inbox.receiveCatching()
                val m = r.getOrNull() ?: throw (r.exceptionOrNull() as? GarminProtocolException ?: GarminProtocolException("Spojení s hodinkami bylo ukončeno"))
                if (predicate(m)) {
                    found = m
                } else {
                    if (stash.size >= MAX_STASH) stash.removeFirst()
                    stash.addLast(m)
                }
            }
            found
        }
    }

    suspend fun expectResponse(requestId: Int, timeoutMs: Long = config.responseTimeoutMs): GfdiResponse =
        GfdiResponse.parse(expect(timeoutMs) { it.id == GfdiId.RESPONSE && GfdiResponse.parse(it).requestId == requestId })

    private suspend fun dispatch() {
        for (packet in link.incoming) {
            recorder.rx(packet)
            if (packet.isEmpty()) continue
            val handle = packet[0].toInt() and 0xFF
            try {
                if (handle == MultiLink.MGMT_HANDLE) {
                    val m = MultiLink.decodeMgmt(packet)
                    // Handle nastavit hned tady: hodinky posílají DEVICE_INFORMATION ihned za odpovědí na registraci,
                    // dřív než se probudí connect(), a ty pakety nesmí skončit jako „neznámý handle“.
                    if (m is MlMgmt.RegisterResponse && m.service == MlService.GFDI.code && m.ok) {
                        gfdiHandle = m.handle
                        assembler.reset()
                    }
                    if (!mgmt.trySend(m).isSuccess) recorder.note("Zahozena zpráva správy kanálů (plná fronta)")
                } else if (handle == gfdiHandle) {
                    for (frame in assembler.push(packet.copyOfRange(1, packet.size))) onFrame(frame)
                } else {
                    recorder.note("Paket pro neznámý handle $handle (${packet.size} B)")
                }
            } catch (e: GarminProtocolException) {
                badFrames++
                recorder.note("Chybný paket: ${e.message}")
            }
        }
        inbox.close()
        mgmt.close()
    }

    private suspend fun onFrame(frame: ByteArray) {
        val msg = try {
            GfdiCodec.decode(frame)
        } catch (e: GarminProtocolException) {
            badFrames++
            recorder.note("Chybný rámec GFDI: ${e.message}")
            return
        }
        when (msg.id) {
            GfdiId.CURRENT_TIME_REQUEST -> send(CurrentTimeRequest.parse(msg).response(clock(), config.zone))
            GfdiId.SYNCHRONIZATION -> {
                send(GfdiResponse.ack(GfdiId.SYNCHRONIZATION).toMessage())
                val req = SynchronizationRequest.parse(msg)
                if (req.wantsSync) syncRequested = true
                toInbox(msg)
            }
            // Funkce, které pulse4 neposkytuje: zdvořile odmítnout, aby hodinky nečekaly do vypršení.
            GfdiId.AUTH_NEGOTIATION, GfdiId.PROTOBUF_REQUEST, GfdiId.WEATHER_REQUEST,
            GfdiId.FIND_MY_PHONE_REQUEST, GfdiId.MUSIC_CONTROL_CAPABILITIES, GfdiId.NOTIFICATION_SUBSCRIPTION,
            -> send(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
            // Nastavení a informační zprávy hodinek stačí potvrdit.
            GfdiId.DEVICE_SETTINGS, GfdiId.FIT_DEFINITION, GfdiId.FIT_DATA, GfdiId.SYSTEM_EVENT ->
                send(GfdiResponse.ack(msg.id).toMessage())
            else -> toInbox(msg)
        }
    }

    /** Přeplnění schránky = hodinky posílají víc, než protokol dovoluje (přenos souborů čeká na potvrzení). Relaci ukončit. */
    private fun toInbox(msg: GfdiMessage) {
        if (inbox.trySend(msg).isSuccess) return
        recorder.note("Schránka zpráv přeplněna (${MAX_INBOX}), relace se ukončuje")
        inbox.close(GarminProtocolException("Hodinky poslaly příliš mnoho nevyžádaných zpráv ($MAX_INBOX)"))
    }

    companion object {
        /** Nejvýš tolik nezpracovaných zpráv GFDI smí čekat ve schránce. */
        const val MAX_INBOX = 512
        private const val RELAXED_MS = 3_000L
        private const val MAX_STASH = 256
        private const val MAX_MGMT = 64
    }
}
