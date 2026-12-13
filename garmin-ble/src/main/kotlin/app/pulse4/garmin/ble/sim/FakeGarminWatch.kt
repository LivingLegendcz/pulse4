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
import app.pulse4.garmin.ble.GarminTime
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/**
 * Simulátor Garmin hodinek podle téže specifikace protokolu, jakou implementuje klient. Slouží k testům celé cesty
 * (handshake, adresář, stažení s chybami přenosu) a k ladění UI bez hodinek („ukázkové hodinky“ v debug buildu).
 *
 * Simulátor neověřuje, že skutečné hodinky se chovají stejně: to ukáže až záznam provozu (viz docs/garmin-ble.md).
 */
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
    /** Poslat po konfiguraci AUTH_NEGOTIATION (5101) a vyžadovat ACK (0, 0). */
    private val requireAuthNegotiation: Boolean = false,
) : GattLink {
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
    var closedAll = false
        private set
    var downloadsStarted = 0
        private set

    val directory: List<DirectoryEntry> = files.mapIndexed { i, f ->
        DirectoryEntry(i + 1, f.dataType, f.subType, f.fileNumber, 0, 0, f.bytes.size.toLong(), f.garminDate)
    }

    private class Transfer(val data: ByteArray, var offset: Int = 0)

    fun disconnect() {
        notifications.close()
    }

    override suspend fun write(packet: ByteArray) {
        if (packet.isEmpty()) return
        val b0 = packet[0].toInt() and 0xFF
        val ch = mlr
        when {
            b0 == MultiLink.MGMT_HANDLE -> onMgmt(MultiLink.decodeMgmt(packet))
            ch != null && MlrHeader.isReliable(packet) -> {
                val res = ch.onIncoming(packet)
                if (res.needsAck) notifyRaw(ch.prepareAck())
                if (!res.outOfOrder && res.payload.isNotEmpty()) {
                    for (frame in assembler.push(res.payload)) onMessage(GfdiCodec.decode(frame))
                }
            }
            b0 == gfdiHandle -> for (frame in assembler.push(packet.copyOfRange(1, packet.size))) onMessage(GfdiCodec.decode(frame))
        }
    }

    private fun onMgmt(m: MlMgmt) {
        when (m) {
            is MlMgmt.CloseAllRequest -> {
                closedAll = true
                mlr = null
                notifyRaw(MultiLink.encode(MlMgmt.CloseAllResponse(m.clientId, 0)))
            }
            is MlMgmt.RegisterRequest -> {
                val ok = m.service == MlService.GFDI.code
                val reliableFlag = if (ok && reliableTransport) 1 else 0
                if (ok && reliableTransport) mlr = MlrChannel(gfdiHandle)
                notifyRaw(MultiLink.encode(MlMgmt.RegisterResponse(m.clientId, m.service, if (ok) 0 else 1, if (ok) gfdiHandle else 0, reliableFlag)))
                if (ok) {
                    send(device.toMessage())
                    send(Configuration(ByteArray(15) { 0x7F }).toMessage())
                    if (requireAuthNegotiation) {
                        send(GfdiMessage(GfdiId.AUTH_NEGOTIATION, byteArrayOf(0, 1)))
                    }
                }
            }
            else -> Unit
        }
    }

    private fun onMessage(msg: GfdiMessage) {
        received += msg
        when (msg.id) {
            GfdiId.RESPONSE -> onResponse(GfdiResponse.parse(msg))
            GfdiId.CONFIGURATION -> send(GfdiResponse.ack(GfdiId.CONFIGURATION).toMessage())
            GfdiId.SYSTEM_EVENT -> {
                send(GfdiResponse.ack(GfdiId.SYSTEM_EVENT).toMessage())
                val event = LeReader(msg.payload).u8()
                if (event == SystemEvent.SYNC_READY.code && announceSync) {
                    send(GfdiMessage(GfdiId.CURRENT_TIME_REQUEST, LeWriter().u32(42).toByteArray()))
                    send(GfdiMessage(GfdiId.SYNCHRONIZATION, LeWriter().u8(0).u8(8).u64(0x2L).toByteArray()))
                }
            }
            GfdiId.DOWNLOAD_REQUEST -> onDownload(DownloadRequest.parse(msg))
            GfdiId.SET_FILE_FLAG -> send(GfdiResponse.ack(GfdiId.SET_FILE_FLAG).toMessage())
            else -> send(GfdiResponse.status(msg.id, GfdiStatus.UNSUPPORTED).toMessage())
        }
    }

    private fun onDownload(req: DownloadRequest) {
        downloadsStarted++
        val data = if (req.fileIndex == 0) {
            DirectoryEntry.encodeAll(directory)
        } else {
            files.getOrNull(req.fileIndex - 1)?.bytes
        }
        if (data == null) {
            send(GfdiResponse(GfdiId.DOWNLOAD_REQUEST, GfdiStatus.ACK.code, LeWriter().u8(1).u32(0).toByteArray()).toMessage())
            return
        }
        send(DownloadResponse.ok(data.size.toLong()).toMessage())
        transfer = Transfer(data)
        sendNextChunk()
    }

    private fun onResponse(r: GfdiResponse) {
        when (r.requestId) {
            GfdiId.DEVICE_INFORMATION -> hostAckedDeviceInfo = r.ack
            GfdiId.AUTH_NEGOTIATION -> hostAckedAuthNegotiation = r.ack && r.extra.contentEquals(byteArrayOf(0, 0))
            GfdiId.FILE_TRANSFER_DATA -> {
                val t = transfer ?: return
                val rd = LeReader(r.extra)
                val status = rd.u8()
                val next = rd.u32().toInt()
                when (status) {
                    FileTransferData.TRANSFER_ABORT -> transfer = null
                    else -> {
                        t.offset = next
                        if (t.offset >= t.data.size) transfer = null else sendNextChunk()
                    }
                }
            }
            else -> Unit
        }
    }

    private fun sendNextChunk() {
        val t = transfer ?: return
        val end = minOf(t.data.size, t.offset + chunkSize)
        val chunk = t.data.copyOfRange(t.offset, end)
        var crc = GarminCrc.update(GarminCrc.of(t.data, 0, t.offset), chunk)
        if (corruptChunkOnce != null && chunksSent == corruptChunkOnce && !corrupted) {
            corrupted = true
            crc = crc xor 0x5A5A
        }
        chunksSent++
        send(FileTransferData(0, crc, t.offset.toLong(), chunk).toMessage())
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

    private fun notifyRaw(p: ByteArray) {
        notifications.trySend(p)
    }

    companion object {
        fun nowGarmin(epochMs: Long) = GarminTime.fromEpochMs(epochMs)
    }
}
