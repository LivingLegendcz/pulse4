@file:Suppress("MagicNumber") // simulované hodnoty hodinek

package app.pulse4.garmin.ble.sim

import app.pulse4.garmin.ble.CobsFrameAssembler
import app.pulse4.garmin.ble.Configuration
import app.pulse4.garmin.ble.DeviceInformation
import app.pulse4.garmin.ble.DirectoryEntry
import app.pulse4.garmin.ble.DownloadRequest
import app.pulse4.garmin.ble.DownloadResponse
import app.pulse4.garmin.ble.FileTransferData
import app.pulse4.garmin.ble.GarminCrc
import app.pulse4.garmin.ble.GattLink
import app.pulse4.garmin.ble.GfdiCodec
import app.pulse4.garmin.ble.GfdiId
import app.pulse4.garmin.ble.GfdiMessage
import app.pulse4.garmin.ble.GfdiResponse
import app.pulse4.garmin.ble.GfdiStatus
import app.pulse4.garmin.ble.LeReader
import app.pulse4.garmin.ble.LeWriter
import app.pulse4.garmin.ble.MlMgmt
import app.pulse4.garmin.ble.MlService
import app.pulse4.garmin.ble.MlrChannel
import app.pulse4.garmin.ble.MlrHeader
import app.pulse4.garmin.ble.MultiLink
import app.pulse4.garmin.ble.SystemEvent
import app.pulse4.garmin.ble.MlRegisterStatus
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/**
 * Simulátor Garmin hodinek pro testy celé cesty (handshake, adresář, stažení s chybami přenosu).
 *
 * Je to přísný protějšek, ne zrcadlo klienta: zprávy telefonu čte vlastním kódem podle rozložení, která posílá
 * Gadgetbridge skutečným hodinkám (délky, pořadí polí, ozvěny), a kódovací funkce klienta k tomu nepoužívá. Každou
 * odchylku zapíše do [violations] a na vadnou zprávu správy kanálů neodpoví, jako firmware, který ji zahodí. Testy
 * tak neprojdou jen proto, že klient i simulátor sdílejí tutéž chybu.
 *
 * Simulátor neověřuje, že skutečné hodinky se chovají stejně: to ukáže až záznam provozu (viz docs/garmin-ble.md).
 */
@Suppress("TooManyFunctions") // jedna malá kontrola rozložení na druh zprávy telefonu
class FakeGarminWatch(
    private val files: List<SimFile>,
    override val maxWriteSize: Int = 20,
    private val chunkSize: Int = 375,
    val device: DeviceInformation = DeviceInformation(
        protocolVersion = 150, productNumber = 3990, unitId = 3_456_789_012L, softwareVersion = 1712,
        maxPacketSize = 375, bluetoothName = "Forerunner 265", deviceName = "Forerunner 265", deviceModel = "006-B3990-00",
    ),
    private val gfdiHandle: Int = 1,
    /** Index bloku (podle pořadí odeslání), který se jednou pošle s poškozeným CRC. */
    private val corruptChunkOnce: Int? = null,
    /** Hodinky po SYNC_READY samy ohlásí nová data a požádají o čas, jako skutečné hodinky po připojení. */
    private val announceSync: Boolean = true,
    /** Použít spolehlivý transport MLR (Fenix 7, Forerunner 955, Venu 2S). */
    private val reliableTransport: Boolean = false,
    /** Poslat po konfiguraci AUTH_NEGOTIATION (5101) a vyžadovat souhlas s ozvěnou žádosti. */
    private val requireAuthNegotiation: Boolean = false,
    /** Po SYNC_READY poslat zprávu s číslem, které telefon nezná; musí přijít odpověď „nepodporováno“. */
    private val sendUnknownMessage: Boolean = false,
    /** Jak hodinky odpoví na žádost o pokračování přerušeného stažení (`newTransfer` = false). */
    private val resumeBehavior: ResumeBehavior = ResumeBehavior.CONTINUE,
    /** Po tolika odeslaných blocích souborů (bez adresáře) hodinky spojení ukončí, jako při ztrátě signálu. */
    private val disconnectAfterFileChunks: Int? = null,
    /** GFDI drží jiný klient (připojený Garmin Connect): registrace skončí stavem 3, jako na fenixu 7. */
    private val gfdiHeldByOtherClient: Boolean = false,
    /** Živé hodnoty (obsah paketu služby), které hodinky dají i vedle klienta, který drží GFDI. */
    private val live: Map<MlService, ByteArray> = emptyMap(),
    /** Co si hodinky vyžádají po ohlášení upozornění (údaje za id); `null` = upozornění odmítnou. */
    private val notificationQuery: ByteArray? = null,
    /** Stav, kterým hodinky odpoví na založení souboru (0 = vezmou ho, 2 = nemají místo). */
    private val createStatus: Int = 0,
    /** Kolik žádostí o založení souboru nechají zaneprázdněné hodinky bez odpovědi. */
    private var ignoredCreates: Int = 0,
    /** Číslo přijaté části (od 0), kterou hodinky jednou odmítnou a chtějí znovu. */
    private var resendUploadChunk: Int? = null,
    /** Odpověď hodinek na dotaz telefonu (obsah protobufu); `null` = dotaz odmítnou. */
    private val protobuf: (ByteArray) -> ByteArray? = { null },
) : GattLink {
    /**
     * Chování skutečných hodinek při pokračování zatím nikdo neověřil (Gadgetbridge pokračování nepoužívá), proto
     * simulátor umí všechny varianty, se kterými si klient musí poradit.
     */
    enum class ResumeBehavior {
        /** Pokračuje od posunu, ověří semínko CRC a hlásí celkovou velikost. */
        CONTINUE,
        /** Jako [CONTINUE], ale v odpovědi hlásí jen zbývající velikost. */
        CONTINUE_REPORTING_REMAINING,
        /** Žádost o pokračování vezme jako nové stažení od nuly. */
        RESTART_FROM_ZERO,
        /** Pokračování odmítne chybovým stavem. */
        REFUSE,
        /** Pokračuje od posunu a průběžné CRC naváže na semínko telefonu, aniž ho ověří proti svému souboru. */
        CONTINUE_TRUSTING_SEED,
        /** Žádost o pokračování přijme, ale žádná data nepošle. */
        ACCEPT_THEN_SILENT,
        /** Na žádost o pokračování neodpoví vůbec. */
        NO_ANSWER,
    }

    data class SimFile(val dataType: Int, val subType: Int, val fileNumber: Int, val garminDate: Long, val bytes: ByteArray)

    private val notifications = Channel<ByteArray>(Channel.UNLIMITED)
    override val incoming: ReceiveChannel<ByteArray> get() = notifications

    private val assembler = CobsFrameAssembler()
    private var mlr: MlrChannel? = null
    private var transfer: Transfer? = null
    private var chunksSent = 0
    private var corrupted = false

    /** Co telefon poslal (pro aserce v testech). */
    val received = ArrayList<GfdiMessage>()
    var hostAckedDeviceInfo = false
        private set
    var hostAckedAuthNegotiation = false
        private set

    /** Odchylky telefonu od rozložení zpráv, která hodinky čekají. Prázdné = telefon mluví jako reference. */
    val violations = ArrayList<String>()

    /** Maska schopností, kterou telefon ohlásil v CONFIGURATION. */
    var hostCapabilities: ByteArray? = null
        private set
    var hostRejectedUnknownMessage = false
        private set
    var timeUpdatedAnnounced = false
        private set
    var supportedFileTypesAsked = false
        private set
    var reliableRequested = false
        private set
    var closedAll = false
        private set
    var downloadsStarted = 0
        private set

    /** Obsah upozornění složený z NOTIFICATION_DATA. */
    var notificationContent = ByteArray(0)
        private set

    /** Otevřené kanály živých hodnot (handle → služba). */
    val liveChannels = HashMap<Int, MlService>()

    /** Žádosti o stažení v pořadí, jak přišly (pro aserce pokračování). */
    val downloadRequests = ArrayList<DownloadRequest>()

    /** Bajty souborů (bez adresáře) odeslané v blocích dat, včetně opakování. */
    var fileBytesSent = 0L
        private set

    /** Přenosy, které telefon ukončil potvrzením „přerušit“. */
    var transfersAborted = 0
        private set
    private var fileChunksSent = 0

    /** Soubory, které telefon do hodinek celé zapsal: druh a obsah. */
    val uploaded = ArrayList<Pair<Int, ByteArray>>()

    /** Po kolika souborech přišel konec přenosu. */
    val uploadsClosed = ArrayList<Int>()
    private var upload: Upload? = null
    private var uploadChunks = 0

    private val answers = HashMap<Int, ByteArray>()

    private class Upload(val subType: Int, val size: Int) {
        var data = ByteArray(0)
    }

    val directory: List<DirectoryEntry> = files.mapIndexed { i, f ->
        DirectoryEntry(i + 1, f.dataType, f.subType, f.fileNumber, 0, 0, f.bytes.size.toLong(), f.garminDate)
    }

    /** @param crcFrom posun, od kterého hodinky počítají průběžné CRC, a [crcSeed] jeho výchozí hodnota. */
    private class Transfer(val fileIndex: Int, val data: ByteArray, var offset: Int = 0, val crcFrom: Int = 0, val crcSeed: Int = 0)

    fun disconnect() {
        notifications.close()
    }

    override suspend fun write(packet: ByteArray) {
        if (packet.isEmpty()) return
        val b0 = packet[0].toInt() and 0xFF
        val ch = mlr
        when {
            b0 == MultiLink.MGMT_HANDLE -> onMgmt(packet)
            ch != null && MlrHeader.isReliable(packet) -> {
                val res = ch.onIncoming(packet)
                if (res.needsAck) notifyRaw(ch.prepareAck())
                if (!res.outOfOrder && res.payload.isNotEmpty()) {
                    for (frame in assembler.push(res.payload)) onMessage(GfdiCodec.decode(frame))
                }
            }
            b0 == gfdiHandle -> for (frame in assembler.push(packet.copyOfRange(1, packet.size))) onMessage(GfdiCodec.decode(frame))
            liveChannels[b0] == MlService.REALTIME_HR && packet[1].toInt() == 1 -> repeat(LIVE_REPEATS) { pushLive(b0) }
        }
    }

    private fun pushLive(handle: Int) = notifyRaw(byteArrayOf(handle.toByte()) + live.getValue(liveChannels.getValue(handle)))

    private fun violation(text: String) {
        violations += text
    }

    /** Zkontroluje přesnou délku dat zprávy; odchylku zapíše. */
    private fun exactly(what: String, payload: ByteArray, size: Int): Boolean {
        if (payload.size != size) violation("$what: ${payload.size} B místo $size B")
        return payload.size == size
    }

    /**
     * Žádost správy kanálů má 13 bajtů: `00 | typ | ID klienta u64 | služba u16 | bajt`. Poslední bajt je
     * u registrace 0 nebo 2 (spolehlivý transport), u zavření všech kanálů 0 (i služba je 0).
     */
    private fun onMgmt(packet: ByteArray) {
        if (packet.size != MGMT_REQUEST_BYTES) {
            violation("správa kanálů: ${packet.size} B místo $MGMT_REQUEST_BYTES B")
            return
        }
        val r = LeReader(packet, 1)
        val type = r.u8()
        val clientId = r.u64()
        val service = r.u16()
        val last = r.u8()
        when (type) {
            MGMT_CLOSE_ALL -> {
                if (service != 0 || last != 0) violation("CLOSE_ALL: služba $service a poslední bajt $last mají být 0")
                closedAll = true
                mlr = null
                notifyRaw(MultiLink.encode(MlMgmt.CloseAllResponse(clientId, 0)))
            }
            MGMT_REGISTER -> MlService.of(service)?.takeIf { it in live }?.let { onRegisterLive(clientId, it) } ?: onRegister(clientId, service, last)
            MGMT_CLOSE_HANDLE -> {
                if (liveChannels.remove(last)?.code != service) violation("CLOSE_HANDLE: kanál $last nepatří službě $service")
                notifyRaw(MultiLink.encode(MlMgmt.CloseHandleResponse(clientId, service, last, 0)))
            }
            else -> violation("správa kanálů: nečekaný typ $type")
        }
    }

    private fun onRegisterLive(clientId: Long, service: MlService) {
        val handle = LIVE_HANDLE + service.code
        liveChannels[handle] = service
        notifyRaw(MultiLink.encode(MlMgmt.RegisterResponse(clientId, service.code, MlRegisterStatus.SUCCESS, handle, 0)))
        if (service != MlService.REALTIME_HR) pushLive(handle)
    }

    private fun onRegister(clientId: Long, service: Int, reliability: Int) {
        if (reliability != 0 && reliability != RELIABLE_REQUESTED) {
            violation("REGISTER: bajt spolehlivosti $reliability má být 0 nebo $RELIABLE_REQUESTED")
            return
        }
        reliableRequested = reliability == RELIABLE_REQUESTED
        val busy = MlMgmt.RegisterResponse(clientId, service, MlRegisterStatus.ALREADY_IN_USE, 0, 0)
        if (gfdiHeldByOtherClient && service == MlService.GFDI.code) return notifyRaw(MultiLink.encode(busy))
        val ok = service == MlService.GFDI.code
        val reliable = ok && reliableTransport
        if (reliable) mlr = MlrChannel(gfdiHandle)
        val handle = if (reliable) MlrHeader.RELIABLE_FLAG or gfdiHandle else gfdiHandle // 0x86 = spolehlivý kanál 6
        val answer = MlMgmt.RegisterResponse(clientId, service, if (ok) 0 else 1, if (ok) handle else 0, if (reliable) 1 else 0)
        notifyRaw(MultiLink.encode(answer))
        if (ok) {
            send(device.toMessage())
            send(Configuration(ByteArray(15) { 0x7F }).toMessage())
            if (requireAuthNegotiation) {
                send(GfdiMessage(GfdiId.AUTH_NEGOTIATION, LeWriter().u8(AUTH_UNKNOWN).u32(AUTH_FLAGS).toByteArray()))
            }
        }
    }

    @Suppress("CyclomaticComplexMethod") // jeden řádek na druh zprávy
    private fun onMessage(msg: GfdiMessage) {
        received += msg
        when (msg.id) {
            GfdiId.RESPONSE -> onResponse(msg.payload)
            GfdiId.CONFIGURATION -> onHostConfiguration(msg.payload)
            GfdiId.SYSTEM_EVENT -> onSystemEvent(msg.payload)
            GfdiId.SUPPORTED_FILE_TYPES_REQUEST -> {
                exactly("SUPPORTED_FILE_TYPES_REQUEST", msg.payload, 0)
                supportedFileTypesAsked = true
                send(GfdiResponse.ack(GfdiId.SUPPORTED_FILE_TYPES_REQUEST, supportedFileTypes()).toMessage())
            }
            GfdiId.DOWNLOAD_REQUEST -> if (exactly("DOWNLOAD_REQUEST", msg.payload, DOWNLOAD_REQUEST_BYTES)) onDownload(DownloadRequest.parse(msg))
            GfdiId.SET_FILE_FLAG -> {
                exactly("SET_FILE_FLAG", msg.payload, SET_FILE_FLAG_BYTES)
                send(GfdiResponse.ack(GfdiId.SET_FILE_FLAG).toMessage())
            }
            GfdiId.CREATE_FILE -> if (exactly("CREATE_FILE", msg.payload, CREATE_FILE_BYTES)) onCreateFile(LeReader(msg.payload))
            GfdiId.UPLOAD_REQUEST -> if (exactly("UPLOAD_REQUEST", msg.payload, UPLOAD_REQUEST_BYTES)) onUploadRequest(LeReader(msg.payload))
            GfdiId.FILE_TRANSFER_DATA -> onUploadData(LeReader(msg.payload), msg.payload.size)
            GfdiId.NOTIFICATION_UPDATE -> if (exactly("NOTIFICATION_UPDATE", msg.payload, NOTIFICATION_UPDATE_BYTES)) onNotification(msg.payload)
            GfdiId.NOTIFICATION_DATA -> onNotificationData(LeReader(msg.payload))
            GfdiId.PROTOBUF_REQUEST -> onProtobuf(LeReader(msg.payload))
            else -> send(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
        }
    }

    /** Založení: `velikost u32 | 128 | druh u8 | index u16 | 0 | 0 | 0xFFFF | délka cesty u16 | náhodné ID u64`. */
    private fun onCreateFile(r: LeReader) {
        if (ignoredCreates-- > 0) return
        val size = r.u32().toInt()
        val dataType = r.u8()
        val subType = r.u8()
        if (dataType != 128 || List(4) { r.u16() } != listOf(0, 0, 0xFFFF, 0)) violation("CREATE_FILE: nečekané hodnoty")
        if (upload?.let { it.data.size < it.size } == true) violation("CREATE_FILE: předchozí soubor není celý")
        upload = Upload(subType, size)
        send(GfdiResponse.ack(GfdiId.CREATE_FILE, LeWriter().u8(createStatus).u16(UPLOAD_INDEX).u8(dataType).u8(subType).u16(1).toByteArray()).toMessage())
    }

    /** Ohlášení přenosu: `index u16 | velikost u32 | posun u32 | CRC u16`. Hodinky vrátí vlastní semínko CRC. */
    private fun onUploadRequest(r: LeReader) {
        val asked = listOf(r.u16(), r.u32().toInt(), r.u32().toInt(), r.u16())
        if (asked != listOf(UPLOAD_INDEX, upload?.size, 0, 0)) violation("UPLOAD_REQUEST: nečekané hodnoty")
        send(GfdiResponse.ack(GfdiId.UPLOAD_REQUEST, LeWriter().u8(0).u32(0).u32(1L shl 20).u16(UPLOAD_SEED).toByteArray()).toMessage())
    }

    private fun onUploadData(r: LeReader, size: Int) {
        val u = upload ?: return violation("FILE_TRANSFER_DATA bez založeného souboru")
        if (size + GfdiCodec.HEADER + GfdiCodec.TRAILER > device.maxPacketSize) violation("FILE_TRANSFER_DATA: zpráva je delší než největší paket")
        if (r.u8() != 0) violation("FILE_TRANSFER_DATA: příznaky mají být 0")
        val crc = r.u16()
        val offset = r.u32().toInt()
        val whole = u.data + r.rest()
        if (offset != u.data.size || crc != GarminCrc.update(UPLOAD_SEED, whole)) violation("FILE_TRANSFER_DATA: posun nebo CRC nesouhlasí")
        val refuse = uploadChunks++ == resendUploadChunk
        if (!refuse) u.data = whole
        send(FileTransferData.ack(u.data.size.toLong(), if (refuse) FileTransferData.TRANSFER_RESEND else FileTransferData.TRANSFER_OK))
        if (u.data.size == u.size) uploaded += u.subType to u.data
    }

    /** Ohlášení: `druh u8 | příznaky u8 | kategorie u8 | počet u8 | id u32 | příznaky telefonu u8`; na id se hodinky zeptají. */
    private fun onNotification(payload: ByteArray) {
        val query = notificationQuery ?: return send(GfdiResponse.status(GfdiId.NOTIFICATION_UPDATE, GfdiStatus.UNSUPPORTED).toMessage())
        send(GfdiResponse.ack(GfdiId.NOTIFICATION_UPDATE, ByteArray(1)).toMessage())
        if (payload[0].toInt() != NOTIFICATION_REMOVE) send(GfdiMessage(GfdiId.NOTIFICATION_CONTROL, byteArrayOf(0) + payload.copyOfRange(4, 8) + query))
    }

    /** Část obsahu: `celkem u16 | průběžné CRC u16 | posun u16 | data`. */
    private fun onNotificationData(r: LeReader) {
        val total = r.u16()
        val crc = r.u16()
        val from = r.u16()
        if (from == 0) notificationContent = ByteArray(0)
        if (from != notificationContent.size) violation("NOTIFICATION_DATA: posun nenavazuje")
        notificationContent += r.rest()
        if (GarminCrc.of(notificationContent) != crc) violation("NOTIFICATION_DATA: CRC nesouhlasí")
        if (notificationContent.size > total) violation("NOTIFICATION_DATA: víc dat, než bylo ohlášeno")
        send(GfdiResponse.ack(GfdiId.NOTIFICATION_DATA, ByteArray(1)).toMessage())
    }

    /** Dotaz telefonu: `číslo u16 | posun u32 | celkem u32 | délka části u32 | data`. Odpověď jde po částech, další až po potvrzení. */
    private fun onProtobuf(r: LeReader) {
        val id = r.u16()
        val sizes = List(3) { r.u32() }
        val body = r.rest()
        if (sizes != listOf(0L, body.size.toLong(), body.size.toLong())) violation("PROTOBUF_REQUEST: posun a délky $sizes nesedí na ${body.size} B")
        val reply = protobuf(body)
        val status = LeWriter().u16(id).u32(0).u8(if (reply == null) 1 else 0).u8(if (reply == null) PROTOBUF_UNKNOWN else 0)
        send(GfdiResponse.ack(GfdiId.PROTOBUF_REQUEST, status.toByteArray()).toMessage())
        answers += id to (reply ?: return)
        sendProtobufPart(id, 0)
    }

    private fun sendProtobufPart(id: Int, from: Int) {
        val whole = answers[id] ?: return violation("potvrzená odpověď $id, kterou hodinky neposlaly")
        if (from >= whole.size) return
        val part = whole.copyOfRange(from, minOf(whole.size, from + PROTOBUF_PART))
        send(GfdiMessage(GfdiId.PROTOBUF_RESPONSE, LeWriter().u16(id).u32(from.toLong()).u32(whole.size.toLong()).u32(part.size.toLong()).bytes(part).toByteArray()))
    }

    /** CONFIGURATION telefonu: `délka u8 | maska` a nic dalšího. */
    private fun onHostConfiguration(payload: ByteArray) {
        if (payload.isEmpty() || (payload[0].toInt() and 0xFF) != payload.size - 1) {
            violation("CONFIGURATION: délka masky nesouhlasí s daty (${payload.size} B)")
        } else {
            hostCapabilities = payload.copyOfRange(1, payload.size)
        }
        send(GfdiResponse.ack(GfdiId.CONFIGURATION).toMessage())
        if (notificationQuery != null) send(GfdiMessage(GfdiId.NOTIFICATION_SUBSCRIPTION, byteArrayOf(0, 0)))
    }

    /** SYSTEM_EVENT: `kód u8 | hodnota u8`. */
    private fun onSystemEvent(payload: ByteArray) {
        send(GfdiResponse.ack(GfdiId.SYSTEM_EVENT).toMessage())
        if (!exactly("SYSTEM_EVENT", payload, SYSTEM_EVENT_BYTES)) return
        val event = payload[0].toInt() and 0xFF
        if (event == SystemEvent.TIME_UPDATED.code) timeUpdatedAnnounced = true
        if (event == SystemEvent.SYNC_COMPLETE.code && upload != null) uploadsClosed += uploaded.size
        if (event != SystemEvent.SYNC_READY.code) return
        if (announceSync) {
            send(GfdiMessage(GfdiId.CURRENT_TIME_REQUEST, LeWriter().u32(TIME_REFERENCE).toByteArray()))
            send(GfdiMessage(GfdiId.SYNCHRONIZATION, LeWriter().u8(0).u8(8).u64(0x2L).toByteArray()))
        }
        if (sendUnknownMessage) send(GfdiMessage(UNKNOWN_MESSAGE_ID, byteArrayOf(1, 2, 3)))
    }

    private fun supportedFileTypes(): ByteArray {
        val w = LeWriter().u8(2)
        w.u8(128).u8(4).lpString("ACTIVITY")
        w.u8(128).u8(32).lpString("MONITOR")
        return w.toByteArray()
    }

    private fun onDownload(req: DownloadRequest) {
        downloadsStarted++
        downloadRequests += req
        val data = if (req.fileIndex == 0) {
            DirectoryEntry.encodeAll(directory)
        } else {
            files.getOrNull(req.fileIndex - 1)?.bytes
        }
        if (data == null) {
            refuseDownload(DOWNLOAD_INDEX_UNKNOWN)
            return
        }
        if (req.newTransfer && (req.dataOffset != 0L || req.crcSeed != 0)) {
            violation("DOWNLOAD_REQUEST: nové stažení s posunem ${req.dataOffset} nebo semínkem CRC ${req.crcSeed}")
        }
        if (!req.newTransfer && req.fileIndex != 0) {
            continueDownload(req, data)
            return
        }
        send(DownloadResponse.ok(data.size.toLong()).toMessage())
        transfer = Transfer(req.fileIndex, data, 0)
        sendNextChunk()
    }

    /** Žádost o pokračování rozpracovaného souboru: hodinky se zachovají podle [resumeBehavior]. */
    private fun continueDownload(req: DownloadRequest, data: ByteArray) {
        val offset = resumeOffset(req, data) ?: return
        val reported = if (resumeBehavior == ResumeBehavior.CONTINUE_REPORTING_REMAINING) data.size - offset else data.size
        send(DownloadResponse.ok(reported.toLong()).toMessage())
        transfer = if (resumeBehavior == ResumeBehavior.CONTINUE_TRUSTING_SEED) {
            Transfer(req.fileIndex, data, offset, crcFrom = offset, crcSeed = req.crcSeed)
        } else {
            Transfer(req.fileIndex, data, offset)
        }
        if (resumeBehavior != ResumeBehavior.ACCEPT_THEN_SILENT) sendNextChunk()
    }

    /** Posun, od kterého hodinky pokračují; `null` = žádost odmítnuta (odpověď už odešla) nebo ponechána bez odpovědi. */
    private fun resumeOffset(req: DownloadRequest, data: ByteArray): Int? = when (resumeBehavior) {
        ResumeBehavior.REFUSE -> null.also { refuseDownload(DOWNLOAD_INVALID) }
        ResumeBehavior.NO_ANSWER -> null
        ResumeBehavior.RESTART_FROM_ZERO -> 0
        ResumeBehavior.CONTINUE_TRUSTING_SEED, ResumeBehavior.ACCEPT_THEN_SILENT ->
            req.dataOffset.takeIf { it in 1 until data.size }?.toInt() ?: null.also { refuseDownload(DOWNLOAD_INVALID) }
        ResumeBehavior.CONTINUE, ResumeBehavior.CONTINUE_REPORTING_REMAINING -> {
            val o = req.dataOffset
            val valid = o in 1 until data.size && req.crcSeed == GarminCrc.of(data, 0, o.toInt())
            if (valid) o.toInt() else null.also { refuseDownload(DOWNLOAD_CRC_INCORRECT) }
        }
    }

    private fun refuseDownload(downloadStatus: Int) {
        send(GfdiResponse(GfdiId.DOWNLOAD_REQUEST, GfdiStatus.ACK.code, LeWriter().u8(downloadStatus).u32(0).toByteArray()).toMessage())
    }

    /** Odpověď telefonu: `číslo původní zprávy u16 | stav u8 | data podle zprávy`. */
    @Suppress("CyclomaticComplexMethod") // jedna větev na druh potvrzené zprávy
    private fun onResponse(payload: ByteArray) {
        if (payload.size < RESPONSE_HEADER_BYTES) {
            violation("RESPONSE: ${payload.size} B je méně než hlavička")
            return
        }
        val r = LeReader(payload)
        val requestId = r.u16()
        val ack = r.u8() == 0
        val extra = r.rest()
        when (requestId) {
            GfdiId.DEVICE_INFORMATION -> hostAckedDeviceInfo = ack && hostInformationValid(extra)
            GfdiId.AUTH_NEGOTIATION -> hostAckedAuthNegotiation = ack && authAnswerValid(extra)
            GfdiId.CURRENT_TIME_REQUEST -> timeAnswerValid(extra)
            // Fenix 7 odběr nejdřív ohlásí vypnutý a zapne ho hned po první odpovědi telefonu.
            GfdiId.NOTIFICATION_SUBSCRIPTION -> if (extra.getOrNull(1)?.toInt() == 0) send(GfdiMessage(GfdiId.NOTIFICATION_SUBSCRIPTION, byteArrayOf(1, 0)))
            GfdiId.PROTOBUF_RESPONSE -> LeReader(extra).let { a ->
                val id = a.u16()
                val from = a.u32().toInt()
                if (a.u16() == 0) sendProtobufPart(id, from + PROTOBUF_PART) else violation("telefon odmítl odpověď $id")
            }
            GfdiId.FILE_TRANSFER_DATA -> if (exactly("odpověď na FILE_TRANSFER_DATA", extra, TRANSFER_ACK_BYTES)) onTransferAck(extra)
            UNKNOWN_MESSAGE_ID -> hostRejectedUnknownMessage = payload[2].toInt() == GfdiStatus.UNSUPPORTED.code && extra.isEmpty()
            else -> Unit
        }
    }

    /**
     * Údaje telefonu: `protokol u16 | produkt u16 | jednotka u32 | software u16 | max. paket u16 | 3 řetězce s délkou |
     * příznaky u8`. Příznaky jsou 1 pro hodinky s protokolem 1xx, jinak 0.
     */
    private fun hostInformationValid(extra: ByteArray): Boolean {
        val before = violations.size
        if (extra.size < HOST_INFO_FIXED_BYTES) {
            violation("odpověď na DEVICE_INFORMATION: ${extra.size} B je méně než pevná část")
            return false
        }
        val r = LeReader(extra, HOST_INFO_FIXED_BYTES)
        repeat(HOST_INFO_STRINGS) {
            val len = if (r.remaining > 0) r.u8() else Int.MAX_VALUE
            if (len > r.remaining) violation("odpověď na DEVICE_INFORMATION: řetězec přesahuje zprávu") else r.bytes(len)
        }
        if (violations.size == before) {
            val expected = if (device.protocolVersion / 100 == 1) 1 else 0
            if (r.remaining != 1) {
                violation("odpověď na DEVICE_INFORMATION: za řetězci ${r.remaining} B místo 1 B příznaků")
            } else if (r.u8() != expected) {
                violation("odpověď na DEVICE_INFORMATION: příznaky protokolu mají být $expected")
            }
        }
        return violations.size == before
    }

    /** Souhlas s ověřením: `výsledek 0 | ozvěna neznámého bajtu | ozvěna příznaků u32`. */
    private fun authAnswerValid(extra: ByteArray): Boolean {
        val expected = LeWriter().u8(0).u8(AUTH_UNKNOWN).u32(AUTH_FLAGS).toByteArray()
        if (!extra.contentEquals(expected)) violation("odpověď na AUTH_NEGOTIATION: nečekaná data ${extra.joinToString("") { "%02x".format(it) }}")
        return extra.contentEquals(expected)
    }

    /** Čas: `ozvěna ID u32 | čas u32 | posun s32 | přechod u32 | přechod u32`. */
    private fun timeAnswerValid(extra: ByteArray) {
        if (!exactly("odpověď na CURRENT_TIME_REQUEST", extra, TIME_ANSWER_BYTES)) return
        if (LeReader(extra).u32() != TIME_REFERENCE) violation("odpověď na CURRENT_TIME_REQUEST: jiné referenční ID")
    }

    private fun onTransferAck(extra: ByteArray) {
        val t = transfer ?: return
        val rd = LeReader(extra)
        val status = rd.u8()
        val next = rd.u32().toInt()
        if (status == FileTransferData.TRANSFER_ABORT) {
            transfer = null
            transfersAborted++
        } else {
            t.offset = next
            if (t.offset >= t.data.size) transfer = null else sendNextChunk()
        }
    }

    private fun sendNextChunk() {
        val t = transfer ?: return
        val end = minOf(t.data.size, t.offset + chunkSize)
        val chunk = t.data.copyOfRange(t.offset, end)
        var crc = GarminCrc.update(GarminCrc.update(t.crcSeed, t.data, t.crcFrom, t.offset), chunk)
        if (corruptChunkOnce != null && chunksSent == corruptChunkOnce && !corrupted) {
            corrupted = true
            crc = crc xor 0x5A5A
        }
        chunksSent++
        send(FileTransferData(0, crc, t.offset.toLong(), chunk).toMessage())
        if (t.fileIndex != 0) {
            fileBytesSent += chunk.size
            if (++fileChunksSent == disconnectAfterFileChunks) disconnect()
        }
    }

    /** Test odolnosti: hodinky posílají nevyžádané zprávy (např. zaplavení schránky). */
    fun pushUnsolicited(msg: GfdiMessage, times: Int = 1) = repeat(times) { send(msg) }

    private fun send(msg: GfdiMessage) {
        val wire = GfdiCodec.toWire(msg)
        val ch = mlr
        val packets = if (ch != null) {
            ch.prepareData(wire, maxWriteSize, 0L)
        } else {
            MultiLink.split(gfdiHandle, wire, maxWriteSize)
        }
        for (p in packets) notifications.trySend(p)
    }

    internal fun notifyRaw(p: ByteArray) {
        notifications.trySend(p)
    }

    companion object {

        /** Číslo zprávy, které žádná strana nezná. */
        const val UNKNOWN_MESSAGE_ID = 5999
        const val TIME_REFERENCE = 42L
        private const val PROTOBUF_PART = 120
        private const val PROTOBUF_UNKNOWN = 100
        private const val MGMT_REQUEST_BYTES = 13
        private const val MGMT_REGISTER = 0
        private const val MGMT_CLOSE_HANDLE = 2
        private const val MGMT_CLOSE_ALL = 5
        private const val LIVE_HANDLE = 32
        private const val LIVE_REPEATS = 5
        private const val RELIABLE_REQUESTED = 2
        private const val AUTH_UNKNOWN = 3
        private const val AUTH_FLAGS = 0x11L
        private const val RESPONSE_HEADER_BYTES = 3
        private const val HOST_INFO_FIXED_BYTES = 12
        private const val HOST_INFO_STRINGS = 3
        private const val TIME_ANSWER_BYTES = 20
        private const val TRANSFER_ACK_BYTES = 5
        private const val SYSTEM_EVENT_BYTES = 2
        private const val NOTIFICATION_UPDATE_BYTES = 9
        private const val NOTIFICATION_REMOVE = 2
        private const val DOWNLOAD_REQUEST_BYTES = 13
        private const val SET_FILE_FLAG_BYTES = 3
        private const val CREATE_FILE_BYTES = 22
        private const val UPLOAD_REQUEST_BYTES = 12
        private const val UPLOAD_INDEX = 77
        private const val UPLOAD_SEED = 0x1234
        private const val DOWNLOAD_INDEX_UNKNOWN = 1
        private const val DOWNLOAD_INVALID = 4
        private const val DOWNLOAD_CRC_INCORRECT = 6
    }
}
