package app.pulse4.garmin.ble

import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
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
    /** Odpovědět na AUTH_NEGOTIATION (5101) standardním ACK (0, 0) pro moderní hodinky po BLE bondu. */
    val acceptAuthNegotiation: Boolean = true,
    /**
     * Poslat na začátku CLOSE_ALL (vyčistí staré kanály klienta). V koexistenčním režimu vedle Garmin Connect
     * vypnuto, aby se nerušilo cizí spojení.
     */
    val sendCloseAll: Boolean = true,
    /** Poslat po SYNC_READY událost HOST_DID_ENTER_FOREGROUND (v koexistenčním režimu vypnuto). */
    val sendForegroundEvent: Boolean = true,
)

/** Výsledek navázání relace. */
data class GfdiConnected(
    val device: DeviceInformation,
    val watchConfiguration: Configuration?,
    val gfdiHandle: Int,
    val reliableTransport: Boolean = false,
)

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
@Suppress("TooManyFunctions") // stavový koordinátor relace GFDI nad ML i spolehlivým MLR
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
    private var retransmitJob: Job? = null

    @Volatile private var mlr: MlrChannel? = null

    @Volatile var gfdiHandle: Int = -1
        private set

    val isReliableTransport: Boolean get() = mlr != null

    @Volatile var syncRequested: Boolean = false
        private set

    /** Počet rámců, které nešly dekódovat (CRC, délka). Diagnostika do UI. */
    @Volatile var badFrames: Int = 0
        private set

    fun start(scope: CoroutineScope) {
        check(dispatchJob == null) { "Relace už běží" }
        dispatchJob = scope.launch { dispatch() }
        retransmitJob = scope.launch { retransmitLoop() }
    }

    fun stop() {
        retransmitJob?.cancel()
        dispatchJob?.cancel()
        inbox.close()
        mgmt.close()
    }

    suspend fun connect(): GfdiConnected {
        closeOldChannels()
        val reg = registerGfdiChannel()
        val reliable = reg.reliable != 0
        if (reliable && mlr == null) mlr = MlrChannel(reg.handle)
        gfdiHandle = reg.handle
        recorder.note("GFDI handle=${reg.handle} transport=${if (reliable) "MLR" else "ML"}")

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
        if (config.sendForegroundEvent) send(SystemEvent.HOST_DID_ENTER_FOREGROUND.toMessage())
        return GfdiConnected(info, watchConfig, reg.handle, reliable)
    }

    private suspend fun closeOldChannels() {
        if (!config.sendCloseAll) {
            recorder.note("Koexistenční režim: přeskakuji CLOSE_ALL")
            return
        }
        withTimeoutOrNull(RELAXED_MS) {
            sendMgmt(MlMgmt.CloseAllRequest(config.clientId))
            // Starší firmware na CLOSE_ALL neodpovídá; po krátké pauze pokračujeme registrací.
            var closed = false
            while (!closed) closed = mgmt.receive() is MlMgmt.CloseAllResponse
        } ?: recorder.note("CLOSE_ALL bez odpovědi, pokračuji")
    }

    private suspend fun registerGfdiChannel(): MlMgmt.RegisterResponse {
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
        return reg
    }

    suspend fun send(msg: GfdiMessage) {
        check(gfdiHandle > 0) { "GFDI kanál není otevřený" }
        val wire = GfdiCodec.toWire(msg)
        val ch = mlr
        if (ch == null) {
            writeMutex.withLock {
                for (p in MultiLink.split(gfdiHandle, wire, link.maxWriteSize)) {
                    recorder.tx(p)
                    link.write(p)
                }
            }
            return
        }
        // V MLR respektujeme posuvné okno (6bit seq), aby se pořadová čísla nepřepsala před potvrzením.
        val chunkMax = (link.maxWriteSize - MlrHeader.HEADER_SIZE).coerceAtLeast(1)
        var offset = 0
        while (offset < wire.size) {
            waitForMlrWindow(ch)
            val end = minOf(wire.size, offset + chunkMax)
            val packets = ch.prepareData(wire.copyOfRange(offset, end), link.maxWriteSize, clock())
            writeMutex.withLock {
                for (p in packets) {
                    recorder.tx(p)
                    link.write(p)
                }
            }
            offset = end
        }
    }

    private suspend fun waitForMlrWindow(ch: MlrChannel) {
        if (!ch.windowFull) return
        val ok = withTimeoutOrNull(config.responseTimeoutMs) {
            while (ch.windowFull) delay(MLR_POLL_MS)
            true
        }
        if (ok != true) throw GarminProtocolException("Vypršel čas čekání na uvolnění MLR okna")
    }

    private suspend fun sendRaw(packet: ByteArray) {
        writeMutex.withLock {
            recorder.tx(packet)
            link.write(packet)
        }
    }

    private suspend fun retransmitLoop() {
        var running = true
        while (running) {
            delay(MLR_RETRANSMIT_POLL_MS)
            val ch = mlr
            if (ch != null && ch.hasUnacked) {
                val resend = try {
                    ch.dueRetransmits(clock())
                } catch (e: GarminProtocolException) {
                    recorder.note("MLR opakování selhalo: ${e.message}")
                    inbox.close(e)
                    running = false
                    emptyList()
                }
                for (p in resend) {
                    recorder.note("MLR opakuji nepotvrzený paket (${p.size} B)")
                    sendRaw(p)
                }
            }
        }
    }

    private suspend fun sendMgmt(m: MlMgmt) {
        sendRaw(MultiLink.encode(m))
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
            try {
                routePacket(packet)
            } catch (e: GarminProtocolException) {
                badFrames++
                recorder.note("Chybný paket: ${e.message}")
            }
        }
        inbox.close()
        mgmt.close()
    }

    private suspend fun routePacket(packet: ByteArray) {
        val b0 = packet[0].toInt() and 0xFF
        val ch = mlr
        when {
            b0 == MultiLink.MGMT_HANDLE -> onMgmtPacket(packet)
            ch != null && MlrHeader.isReliable(packet) -> onMlrPacket(ch, packet)
            b0 == gfdiHandle -> for (frame in assembler.push(packet.copyOfRange(1, packet.size))) onFrame(frame)
            else -> recorder.note("Paket pro neznámý handle $b0 (${packet.size} B)")
        }
    }

    private fun onMgmtPacket(packet: ByteArray) {
        val m = MultiLink.decodeMgmt(packet)
        // Handle i MLR nastavit hned tady: hodinky posílají DEVICE_INFORMATION ihned za odpovědí na registraci,
        // dřív než se probudí connect(), a ty pakety nesmí skončit jako „neznámý handle“.
        if (m is MlMgmt.RegisterResponse && m.service == MlService.GFDI.code && m.ok) {
            gfdiHandle = m.handle
            mlr = if (m.reliable != 0) MlrChannel(m.handle) else null
            assembler.reset()
        }
        if (!mgmt.trySend(m).isSuccess) recorder.note("Zahozena zpráva správy kanálů (plná fronta)")
    }

    private suspend fun onMlrPacket(ch: MlrChannel, packet: ByteArray) {
        val res = ch.onIncoming(packet)
        if (res.needsAck) sendRaw(ch.prepareAck())
        if (res.outOfOrder) {
            recorder.note("MLR paket mimo pořadí seq=${res.header.seqNum}, čekám ${ch.nextRcvSeq}")
            return
        }
        if (res.payload.isNotEmpty()) {
            for (frame in assembler.push(res.payload)) onFrame(frame)
        }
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
            GfdiId.AUTH_NEGOTIATION -> {
                recorder.note("AUTH_NEGOTIATION [${msg.payload.size} B] ${msg.payload.toHex()}")
                if (config.acceptAuthNegotiation) {
                    send(AuthNegotiation.ackResponse())
                } else {
                    send(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
                }
            }
            GfdiId.PROTOBUF_REQUEST -> {
                val pb = ProtobufPacket.parseOrNull(msg)
                val summary = pb?.let { "reqId=${it.requestId} off=${it.dataOffset}/${it.totalLength} ${ProtobufWire.summarize(it.payload)}" }
                    ?: msg.payload.toHex().take(48)
                recorder.note("PROTOBUF_REQUEST $summary")
                send(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
            }
            GfdiId.SYNCHRONIZATION -> {
                send(GfdiResponse.ack(GfdiId.SYNCHRONIZATION).toMessage())
                val req = SynchronizationRequest.parse(msg)
                if (req.wantsSync) syncRequested = true
                toInbox(msg)
            }
            // Funkce, které pulse4 neposkytuje: zdvořile odmítnout, aby hodinky nečekaly do vypršení.
            GfdiId.WEATHER_REQUEST,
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
        private const val MLR_POLL_MS = 20L
        private const val MLR_RETRANSMIT_POLL_MS = 250L
    }
}
