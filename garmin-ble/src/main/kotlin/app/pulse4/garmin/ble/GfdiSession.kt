package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /**
     * Pásmo pro odpověď na dotaz hodinek na čas. `null` (výchozí, tak to používá aplikace) = pásmo telefonu
     * v okamžiku dotazu, takže hodinky po přeletu dostanou čas, který ukazuje telefon. Pevná hodnota je pro testy.
     */
    val zone: ZoneId? = null,
    val handshakeTimeoutMs: Long = 20_000,
    val responseTimeoutMs: Long = 15_000,
    /** První spárování: po handshaku se pošlou události dokončení párování a průvodce nastavením. */
    val firstPairing: Boolean = false,
    /** Odpovědět na AUTH_NEGOTIATION (5101) souhlasem s ozvěnou žádosti (moderní hodinky po BLE bondu). */
    val acceptAuthNegotiation: Boolean = true,
    /** Schopnosti hlášené hodinkám v CONFIGURATION. */
    val hostCapabilities: HostCapabilities = HostCapabilities.SYNC_AND_TIME,
    /** Požádat při registraci o spolehlivý transport (MLR). Hodinky ho mohou zapnout i samy. */
    val requestReliableTransport: Boolean = false,
) {
    /** Pásmo, podle kterého se hodinkám odpovídá na dotaz na čas: pevné z [zone], jinak aktuální pásmo telefonu. */
    fun watchZone(): ZoneId = zone ?: ZoneId.systemDefault()
}

/** Výsledek navázání relace. */
data class GfdiConnected(
    val device: DeviceInformation,
    val watchConfiguration: Configuration?,
    val gfdiHandle: Int,
    val reliableTransport: Boolean = false,
    /** Typy souborů, které hodinky ohlásily; prázdné, když na dotaz neodpověděly. */
    val supportedFileTypes: List<SupportedFileType> = emptyList(),
)

/**
 * Relace GFDI nad vrstvou ML. Postup navázání (každý krok je v záznamu provozu, viz [TrafficRecorder]):
 * 1. zavřít případné staré kanály tohoto klienta (CLOSE_ALL),
 * 2. zaregistrovat službu GFDI a dostat handle,
 * 3. přijmout DEVICE_INFORMATION a odpovědět údaji hostitele,
 * 4. vyměnit si CONFIGURATION,
 * 5. oznámit TIME_UPDATED (hodinky si pak řeknou o čas) a SYNC_READY (u prvního párování i PAIR_COMPLETE
 *    a SETUP_WIZARD_COMPLETE),
 * 6. zeptat se na podporované typy souborů.
 *
 * Zprávy, na které hodinky čekají odpověď a které nesouvisí s přenosem souborů (čas, ověření, protobuf), vyřizuje
 * [dispatch] automaticky. Do schránky, ze které si je bere [expect], jdou jen zprávy, se kterými relace pracuje;
 * na každou jinou zprávu dostanou hodinky odpověď „nepodporováno“, aby na ni nečekaly.
 */
@Suppress("TooManyFunctions") // stavový koordinátor relace GFDI nad ML i spolehlivým MLR
class GfdiSession(
    private val link: GattLink,
    private val config: GfdiSessionConfig,
    private val recorder: TrafficRecorder = TrafficRecorder.None,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Zprávy trvalého spojení (upozornění, hledání). Volá se z příjmu, nesmí čekat. `null` = relace je nenabízí. */
    private val onService: ((GfdiMessage) -> Unit)? = null,
) {
    /** Celé zprávy za sebou: na spolehlivém kanálu se zpráva posílá po částech a dvě by se jinak promíchaly. */
    private val messageMutex = Mutex()
    private val replies = Channel<GfdiMessage>(MAX_INBOX)
    private val writeMutex = Mutex()
    // Horní meze: hodinky (nebo útočník vydávající se za ně) nesmí nekonečným proudem zpráv vyčerpat paměť.
    private val mgmt = Channel<MlMgmt>(MAX_MGMT)
    private val inbox = Channel<GfdiMessage>(MAX_INBOX)
    private val stash = ArrayDeque<GfdiMessage>()
    private val assembler = CobsFrameAssembler()
    private val parts = ProtobufParts()
    private var dispatchJob: Job? = null
    private var retransmitJob: Job? = null
    private var replyJob: Job? = null

    @Volatile private var mlr: MlrChannel? = null

    @Volatile var gfdiHandle: Int = -1
        private set

    @Volatile var syncRequested: Boolean = false
        private set

    /** Hodinky se přihlásily k odběru upozornění (jen s [HostCapabilities.COMPANION]). */
    @Volatile var notificationsWanted: Boolean = false
        private set

    /** Počet rámců, které nešly dekódovat (CRC, délka). Diagnostika do UI. */
    @Volatile var badFrames: Int = 0
        private set

    fun start(scope: CoroutineScope) {
        check(dispatchJob == null) { tr("Relace už běží", "The session is already running") }
        dispatchJob = scope.launch { dispatch() }
        retransmitJob = scope.launch { retransmitLoop() }
        replyJob = scope.launch { for (m in replies) send(m) }
    }

    /** Čeká na konec spojení s hodinkami. */
    suspend fun awaitEnd() {
        dispatchJob?.join()
    }

    fun stop() {
        replyJob?.cancel()
        retransmitJob?.cancel()
        dispatchJob?.cancel()
        inbox.close()
        mgmt.close()
    }

    suspend fun connect(): GfdiConnected {
        closeChannels()
        val reg = registerGfdiChannel()
        val reliable = reg.isReliable
        if (reliable && mlr == null) mlr = MlrChannel(reg.channel)
        gfdiHandle = reg.handle
        recorder.note("GFDI handle=${reg.handle} transport=${if (reliable) "MLR" else "ML"}")

        val infoMsg = expect(config.handshakeTimeoutMs) { it.id == GfdiId.DEVICE_INFORMATION }
        val info = DeviceInformation.parse(infoMsg)
        send(config.host.toResponse(info.protocolVersion))
        recorder.note("Hodinky: ${info.deviceModel} (${info.deviceName}), produkt ${info.productNumber}, FW ${info.softwareVersionLabel}")

        val watchConfig = expectOrNull(config.handshakeTimeoutMs) { it.id == GfdiId.CONFIGURATION }?.let {
            send(GfdiResponse.ack(GfdiId.CONFIGURATION).toMessage())
            Configuration.parse(it)
        }
        send(Configuration.host(config.hostCapabilities).toMessage())
        // Hodinky si po této události samy řeknou o čas (CURRENT_TIME_REQUEST); bez ní by ho nikdo nenastavil.
        send(SystemEvent.TIME_UPDATED.toMessage())
        if (config.firstPairing) {
            send(SystemEvent.PAIR_COMPLETE.toMessage())
            send(SystemEvent.SETUP_WIZARD_COMPLETE.toMessage())
        }
        send(SystemEvent.SYNC_READY.toMessage())
        send(SystemEvent.HOST_DID_ENTER_FOREGROUND.toMessage())
        return GfdiConnected(info, watchConfig, reg.handle, reliable, askSupportedFileTypes())
    }

    /** Zkusí jen získat kanál a hned ho pustí: je ten pár volný, nebo na něm mluví jiná aplikace? */
    suspend fun isFree(): Boolean {
        closeChannels()
        return try {
            registerGfdiChannel()
            closeChannels()
            true
        } catch (_: GarminChannelBusyException) {
            false
        }
    }

    /** Seznam typů je jen informace do záznamu a diagnostiky; hodinky, které neodpoví, synchronizaci neblokují. */
    private suspend fun askSupportedFileTypes(): List<SupportedFileType> {
        send(SupportedFileTypes.request())
        val answer = expectOrNull(RELAXED_MS) {
            it.id == GfdiId.RESPONSE && GfdiResponse.parse(it).requestId == GfdiId.SUPPORTED_FILE_TYPES_REQUEST
        }
        val types = answer?.let { SupportedFileTypes.parse(GfdiResponse.parse(it)) }.orEmpty()
        recorder.note(if (answer == null) "Typy souborů: bez odpovědi" else "Typy souborů: ${types.joinToString { "${it.dataType}/${it.subType} ${it.name}" }}")
        return types
    }

    /** Zavře v hodinkách všechny kanály tohoto klienta: zbytky z minula, nebo po práci vedle Garmin Connect. */
    suspend fun closeChannels() {
        withTimeoutOrNull(RELAXED_MS) {
            sendMgmt(MlMgmt.CloseAllRequest(config.clientId))
            // Starší firmware na CLOSE_ALL neodpovídá; po krátké pauze pokračujeme registrací.
            var closed = false
            while (!closed) closed = nextMgmt() is MlMgmt.CloseAllResponse
        } ?: recorder.note("CLOSE_ALL bez odpovědi, pokračuji")
    }

    /** Další zpráva správy kanálů; odpojení během čekání je chyba protokolu, ne výjimka zavřeného kanálu. */
    private suspend fun nextMgmt(): MlMgmt =
        mgmt.receiveCatching().getOrNull() ?: throw GarminProtocolException(tr(
            "Spojení s hodinkami bylo ukončeno během navazování relace",
            "The connection to the watch ended while the session was starting",
        ))

    private suspend fun registerGfdiChannel(): MlMgmt.RegisterResponse {
        sendMgmt(MlMgmt.RegisterRequest(config.clientId, MlService.GFDI.code, config.requestReliableTransport))
        // Vypršení musí skončit chybou protokolu: `withTimeout` by vyhodil zrušení korutiny a volající by mlčky skončil.
        val reg = withTimeoutOrNull(config.handshakeTimeoutMs) {
            var r: MlMgmt.RegisterResponse? = null
            while (r == null) {
                val m = nextMgmt()
                if (m is MlMgmt.RegisterResponse && m.service == MlService.GFDI.code) r = m
            }
            r
        } ?: throw GarminProtocolException(tr(
            "Hodinky neodpověděly na žádost o registraci GFDI (${config.handshakeTimeoutMs} ms)",
            "The watch did not answer the GFDI registration request (${config.handshakeTimeoutMs} ms)",
        ))
        rejectionOf(reg)?.let { throw it }
        if (reg.clientId != config.clientId) recorder.note("Odpověď na registraci pro jiné ID klienta (${reg.clientId})")
        return reg
    }

    /** Odmítnutá registrace → výjimka; stav 3 (kanál drží jiný klient, typicky Garmin Connect) má vlastní typ. */
    private fun rejectionOf(reg: MlMgmt.RegisterResponse): GarminProtocolException? = when {
        reg.status == MlRegisterStatus.ALREADY_IN_USE -> {
            recorder.note("Registrace GFDI: stav 3, kanál drží jiný klient (typicky Garmin Connect)")
            GarminChannelBusyException(MlService.GFDI.code, reg.tryOn)
        }
        !reg.ok || reg.handle == 0 ->
            GarminProtocolException(tr(
                "Hodinky odmítly registraci GFDI (stav ${reg.status}: ${MlRegisterStatus.describe(reg.status)})",
                "The watch refused the GFDI registration (status ${reg.status}: ${MlRegisterStatus.describe(reg.status)})",
            ))
        else -> null
    }

    suspend fun send(msg: GfdiMessage) {
        check(gfdiHandle > 0) { tr("GFDI kanál není otevřený", "The GFDI channel is not open") }
        messageMutex.withLock { sendWhole(msg) }
    }

    /** Text cizích upozornění do záznamu provozu nepatří, ani v telefonu: zapíše se jen, že odešel. */
    private fun recordTx(msg: GfdiMessage, packet: ByteArray) {
        if (msg.id != GfdiId.NOTIFICATION_DATA) recorder.tx(packet)
    }

    private suspend fun sendWhole(msg: GfdiMessage) {
        val wire = GfdiCodec.toWire(msg)
        if (msg.id == GfdiId.NOTIFICATION_DATA) recorder.note("NOTIFICATION_DATA ${msg.payload.size} B (obsah vynechán)")
        val ch = mlr
        if (ch == null) {
            writeMutex.withLock {
                for (p in MultiLink.split(gfdiHandle, wire, link.maxWriteSize)) {
                    recordTx(msg, p)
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
                    recordTx(msg, p)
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
        if (ok != true) throw GarminProtocolException(tr("Vypršel čas čekání na uvolnění MLR okna", "Timed out waiting for the MLR window to free up"))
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
                    dispatchJob?.cancel()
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
        expectOrNull(timeoutMs, predicate) ?: throw GarminProtocolException(tr(
            "Vypršel čas čekání na odpověď hodinek ($timeoutMs ms)",
            "Timed out waiting for the watch to answer ($timeoutMs ms)",
        ))

    suspend fun expectOrNull(timeoutMs: Long = config.responseTimeoutMs, predicate: (GfdiMessage) -> Boolean): GfdiMessage? {
        stash.firstOrNull(predicate)?.let {
            stash.remove(it)
            return it
        }
        return withTimeoutOrNull(timeoutMs) {
            var found: GfdiMessage? = null
            while (found == null) {
                val r = inbox.receiveCatching()
                val m = r.getOrNull() ?: throw (r.exceptionOrNull() as? GarminProtocolException ?: GarminProtocolException(tr("Spojení s hodinkami bylo ukončeno", "The connection to the watch ended")))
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

    /**
     * Zahodí už přijaté zprávy splňující [predicate], které patří k ukončené výměně (např. blok přerušeného přenosu
     * souboru, který dorazil po vypršení). Bez toho by je další [expect] vydal za odpověď na novou žádost.
     * Volá se ze stejné korutiny jako [expect].
     */
    fun discardReceived(predicate: (GfdiMessage) -> Boolean): Int {
        var dropped = 0
        while (true) {
            val m = inbox.tryReceive().getOrNull() ?: break
            if (predicate(m)) {
                dropped++
            } else {
                if (stash.size >= MAX_STASH) stash.removeFirst()
                stash.addLast(m)
            }
        }
        val before = stash.size
        stash.removeAll(predicate)
        return dropped + before - stash.size
    }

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
            mlr = if (m.isReliable) MlrChannel(m.channel) else null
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
            GfdiId.CURRENT_TIME_REQUEST -> reply(CurrentTimeRequest.parse(msg).response(clock(), config.watchZone()))
            GfdiId.AUTH_NEGOTIATION -> {
                recorder.note("AUTH_NEGOTIATION [${msg.payload.size} B] ${msg.payload.toHex()}")
                if (config.acceptAuthNegotiation) {
                    reply(AuthNegotiation.parse(msg).ackResponse())
                } else {
                    reply(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
                }
            }
            GfdiId.PROTOBUF_REQUEST, GfdiId.PROTOBUF_RESPONSE -> onProtobuf(msg)
            GfdiId.SYNCHRONIZATION -> onSynchronization(msg)
            GfdiId.NOTIFICATION_SUBSCRIPTION -> {
                reply(subscriptionAnswer(msg).toMessage())
                onService?.invoke(msg)
            }
            GfdiId.FIND_MY_PHONE_REQUEST, GfdiId.FIND_MY_PHONE_CANCEL, GfdiId.NOTIFICATION_CONTROL -> toService(msg)
            GfdiId.RESPONSE -> onAnswer(msg)
            // Nastavení a informační zprávy hodinek stačí potvrdit.
            GfdiId.DEVICE_SETTINGS, GfdiId.FIT_DEFINITION, GfdiId.FIT_DATA, GfdiId.SYSTEM_EVENT ->
                reply(GfdiResponse.ack(msg.id).toMessage())
            in INBOX_IDS -> toInbox(msg)
            // Počasí, hudbu ani nic neznámého pulse4 neposkytuje. Každá zpráva dostane odpověď; neznámou hodinky jinak mohou čekat do vypršení a synchronizaci zdržet.
            else -> unsupported(msg)
        }
    }

    private suspend fun onSynchronization(msg: GfdiMessage) {
        reply(GfdiResponse.ack(GfdiId.SYNCHRONIZATION).toMessage())
        val wants = SynchronizationRequest.parse(msg).wantsSync
        if (wants) syncRequested = true
        if (onService == null) toInbox(msg) else if (wants) onService(msg)
    }

    private fun onAnswer(msg: GfdiMessage) =
        if (onService != null && GfdiResponse.parse(msg).requestId in SERVICE_ANSWERS) onService(msg) else toInbox(msg)

    /**
     * Odpověď z příjmu paketů. Na spolehlivém kanálu nesmí čekat na okno ani na jinou zprávu, protože potvrzení, které
     * okno uvolní, přijde právě sem; odejde tedy z vlastní fronty.
     */
    private suspend fun reply(msg: GfdiMessage) {
        if (mlr == null) send(msg) else if (!replies.trySend(msg).isSuccess) recorder.note("Zahozena odpověď ${msg.name} (plná fronta)")
    }

    private suspend fun toService(msg: GfdiMessage) {
        if (onService == null) return unsupported(msg)
        // Dotaz na upozornění potvrzuje hned relace: `stav u8 | chyba u8`.
        reply(GfdiResponse.ack(msg.id, ByteArray(if (msg.id == GfdiId.NOTIFICATION_CONTROL) 2 else 0)).toMessage())
        onService(msg)
    }

    private suspend fun unsupported(msg: GfdiMessage) {
        recorder.note("Nepodporovaná zpráva ${msg.name} [${msg.payload.size} B]")
        reply(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
    }

    private suspend fun onProtobuf(msg: GfdiMessage) {
        val pb = ProtobufPacket.parseOrNull(msg)
        if (onService != null && pb != null && parts.takes(pb)) {
            val whole = parts.add(pb)
            reply(pb.accepted(msg.id).toMessage())
            if (whole != null) onService(whole.toMessage(msg.id))
            return
        }
        if (msg.id == GfdiId.PROTOBUF_RESPONSE) return unsupported(msg)
        // Novější přenos souborů pulse4 neumí a odmítne ho, ale ví z něj, že je co stáhnout.
        if (FileNews.announcedBy(msg)) onService?.invoke(msg)
        val summary = pb?.let { "reqId=${it.requestId} off=${it.dataOffset}/${it.totalLength} ${ProtobufWire.summarize(it.payload)}" }
            ?: msg.payload.toHex().take(48)
        recorder.note("PROTOBUF_REQUEST $summary")
        reply((pb?.refusal() ?: GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED)).toMessage())
    }

    private fun subscriptionAnswer(msg: GfdiMessage): GfdiResponse {
        if (HostCapabilities.GNCS !in config.hostCapabilities.bits) return GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED)
        notificationsWanted = msg.payload.firstOrNull()?.toInt() == 1
        return GfdiResponse.ack(msg.id, byteArrayOf(0) + msg.payload) // 0 = telefon upozornění posílá; za tím ozvěna žádosti
    }

    /** Přeplnění schránky = hodinky posílají víc, než protokol dovoluje (přenos souborů čeká na potvrzení). Relaci ukončit. */
    private fun toInbox(msg: GfdiMessage) {
        if (inbox.trySend(msg).isSuccess) return
        recorder.note("Schránka zpráv přeplněna (${MAX_INBOX}), relace se ukončuje")
        inbox.close(GarminProtocolException(tr("Hodinky poslaly příliš mnoho nevyžádaných zpráv ($MAX_INBOX)", "The watch sent too many unrequested messages ($MAX_INBOX)")))
        dispatchJob?.cancel()
    }

    companion object {
        /** Nejvýš tolik nezpracovaných zpráv GFDI smí čekat ve schránce. */
        const val MAX_INBOX = 512

        /** Zprávy, které si z [inbox] bere handshake nebo přenos souborů. */
        private val INBOX_IDS = setOf(
            GfdiId.DEVICE_INFORMATION, GfdiId.CONFIGURATION, GfdiId.FILE_TRANSFER_DATA,
        )

        /** Odpovědi hodinek, které patří trvalému spojení, ne přenosu souborů. */
        private val SERVICE_ANSWERS = setOf(GfdiId.NOTIFICATION_UPDATE, GfdiId.NOTIFICATION_DATA, GfdiId.PROTOBUF_REQUEST)
        private const val RELAXED_MS = 3_000L
        private const val MAX_STASH = 256
        private const val MAX_MGMT = 64
        private const val MLR_POLL_MS = 20L
        private const val MLR_RETRANSMIT_POLL_MS = 250L
    }
}
