@file:Suppress("MagicNumber") // bitové pole 2bajtové hlavičky MLR (1HHH RRRR | RRSS SSSS)

package app.pulse4.garmin.ble

import app.pulse4.domain.tr

/**
 * Hlavička spolehlivé multiplexní vrstvy MLR (Multi-Link Reliable): 2 bajty `1HHH RRRR | RRSS SSSS`:
 * - bit 7 prvního bajtu = `1` (odlišuje MLR od nespolehlivého ML s 1bajtovým handlem 0..127),
 * - `HHH` (3 bity) = handle kanálu (1..7),
 * - `RRRRRR` (6 bitů, 0..63) = `reqNum`, kumulativní potvrzení všech příchozích paketů do `reqNum - 1` (mod 64),
 * - `SSSSSS` (6 bitů, 0..63) = `seqNum`, pořadové číslo tohoto datového paketu (u prázdného ACK = 0).
 */
data class MlrHeader(val handle: Int, val reqNum: Int, val seqNum: Int) {
    init {
        require(handle in 0..MAX_HANDLE) { "MLR handle mimo rozsah: $handle" }
        require(reqNum in 0 until SEQ_MOD) { "MLR reqNum mimo rozsah: $reqNum" }
        require(seqNum in 0 until SEQ_MOD) { "MLR seqNum mimo rozsah: $seqNum" }
    }

    fun encode(payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = (RELIABLE_FLAG or ((handle and MAX_HANDLE) shl 4) or ((reqNum ushr 2) and 0x0F)).toByte()
        out[1] = (((reqNum and 0x03) shl 6) or (seqNum and SEQ_MASK)).toByte()
        if (payload.isNotEmpty()) payload.copyInto(out, HEADER_SIZE)
        return out
    }

    companion object {
        const val HEADER_SIZE = 2
        const val RELIABLE_FLAG = 0x80
        const val MAX_HANDLE = 0x07
        const val SEQ_MOD = 64
        const val SEQ_MASK = 0x3F
        const val HALF_WINDOW = SEQ_MOD / 2

        fun isReliable(packet: ByteArray): Boolean =
            packet.size >= HEADER_SIZE && (packet[0].toInt() and RELIABLE_FLAG) != 0

        fun decode(packet: ByteArray): Pair<MlrHeader, ByteArray> {
            if (packet.size < HEADER_SIZE) throw GarminProtocolException(tr("MLR paket kratší než 2 B", "MLR packet shorter than 2 B"))
            val b0 = packet[0].toInt() and 0xFF
            val b1 = packet[1].toInt() and 0xFF
            if (b0 and RELIABLE_FLAG == 0) throw GarminProtocolException(tr("Paket nemá příznak MLR", "The packet has no MLR flag"))
            val handle = (b0 ushr 4) and MAX_HANDLE
            val reqNum = ((b0 and 0x0F) shl 2) or ((b1 ushr 6) and 0x03)
            val seqNum = b1 and SEQ_MASK
            return MlrHeader(handle, reqNum, seqNum) to packet.copyOfRange(HEADER_SIZE, packet.size)
        }

        /** Je `candidate` potvrzený hodnotou `ack` (tj. `candidate` je před `ack` v modulo-64 okně)? */
        fun isAcked(seq: Int, ack: Int): Boolean {
            val delta = (ack - seq) and SEQ_MASK
            return delta in 1..HALF_WINDOW
        }
    }
}

/** Výsledek zpracování jednoho příchozího MLR paketu. */
data class MlrIncoming(
    val header: MlrHeader,
    /** Data k předání do COBS (prázdné u čistého ACK nebo mimo pořadí / duplikátu). */
    val payload: ByteArray,
    /** Zda máme protistraně poslat potvrzení aktuálního [MlrChannel.nextRcvSeq]. */
    val needsAck: Boolean,
    val outOfOrder: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is MlrIncoming && other.header == header && other.payload.contentEquals(payload) &&
            other.needsAck == needsAck && other.outOfOrder == outOfOrder

    override fun hashCode(): Int = (header.hashCode() * 31 + payload.contentHashCode()) * 31 + needsAck.hashCode()
}

/**
 * Stavový automat jednoho spolehlivého kanálu MLR: číslování `seqNum`/`reqNum` (mod 64), posuvné okno
 * nepotvrzených paketů a opakování při vypršení času. Čistá třída bez korutin a I/O (snadno testovatelná).
 */
class MlrChannel(
    val handle: Int,
    val maxWindow: Int = DEFAULT_WINDOW,
) {
    private data class InFlight(val seq: Int, val payload: ByteArray, var sentAtMs: Long, var retries: Int = 0)

    private val unacked = ArrayDeque<InFlight>()

    var nextSendSeq: Int = 0
        private set

    var nextRcvSeq: Int = 0
        private set

    val unackedCount: Int
        @Synchronized get() = unacked.size
    val hasUnacked: Boolean
        @Synchronized get() = unacked.isNotEmpty()
    val windowFull: Boolean
        @Synchronized get() = unacked.size >= maxWindow

    /** Rozdělí proud bajtů do MLR paketů podle `maxWrite` (ATT MTU − 3) a uloží je k případnému opakování. */
    @Synchronized
    fun prepareData(data: ByteArray, maxWrite: Int, nowMs: Long): List<ByteArray> {
        require(maxWrite >= MlrHeader.HEADER_SIZE + 1) { tr("Příliš malé MTU pro MLR: $maxWrite", "The MTU is too small for MLR: $maxWrite") }
        val chunkSize = maxWrite - MlrHeader.HEADER_SIZE
        val out = ArrayList<ByteArray>((data.size + chunkSize - 1) / chunkSize)
        var i = 0
        while (i < data.size) {
            val end = minOf(data.size, i + chunkSize)
            val chunk = data.copyOfRange(i, end)
            val seq = nextSendSeq
            nextSendSeq = (nextSendSeq + 1) and MlrHeader.SEQ_MASK
            val frame = MlrHeader(handle, nextRcvSeq, seq).encode(chunk)
            unacked.addLast(InFlight(seq, chunk, nowMs))
            out += frame
            i = end
        }
        return out
    }

    /** Samostatný potvrzovací paket bez dat (`seqNum = 0`, neposouvá `nextSendSeq`). */
    @Synchronized
    fun prepareAck(): ByteArray = MlrHeader(handle, nextRcvSeq, 0).encode()

    /** Zpracuje příchozí MLR paket: potvrdí naše nepotvrzené pakety a ověří pořadí příchozích dat. */
    @Synchronized
    fun onIncoming(packet: ByteArray): MlrIncoming {
        val (hdr, payload) = MlrHeader.decode(packet)
        if (hdr.handle != handle) {
            throw GarminProtocolException(tr("MLR paket pro jiný handle ${hdr.handle} ≠ $handle", "MLR packet for another handle ${hdr.handle} ≠ $handle"))
        }
        while (unacked.isNotEmpty() && MlrHeader.isAcked(unacked.first().seq, hdr.reqNum)) {
            unacked.removeFirst()
        }
        return when {
            payload.isEmpty() -> MlrIncoming(hdr, ByteArray(0), needsAck = false, outOfOrder = false)
            hdr.seqNum == nextRcvSeq -> {
                nextRcvSeq = (nextRcvSeq + 1) and MlrHeader.SEQ_MASK
                MlrIncoming(hdr, payload, needsAck = true, outOfOrder = false)
            }
            else -> MlrIncoming(hdr, ByteArray(0), needsAck = true, outOfOrder = true)
        }
    }

    /**
     * Vrátí pakety, jejichž čas čekání na potvrzení vypršel (s čerstvým `reqNum`), a zvýší jejich čítač pokusů.
     * Při překročení [maxRetries] vyhodí [GarminProtocolException].
     */
    @Synchronized
    fun dueRetransmits(nowMs: Long, rtoMs: Long = DEFAULT_RTO_MS, maxRetries: Int = DEFAULT_MAX_RETRIES): List<ByteArray> {
        if (unacked.isEmpty() || nowMs - unacked.first().sentAtMs < rtoMs) return emptyList()
        val out = ArrayList<ByteArray>(unacked.size)
        for (pkt in unacked) {
            if (nowMs - pkt.sentAtMs >= rtoMs) {
                if (++pkt.retries > maxRetries) {
                    throw GarminProtocolException(tr(
                        "MLR přenos selhal: paket seq=${pkt.seq} nebyl potvrzen ani po $maxRetries opakováních",
                        "MLR transfer failed: packet seq=${pkt.seq} was not confirmed even after $maxRetries retries",
                    ))
                }
                pkt.sentAtMs = nowMs
                out += MlrHeader(handle, nextRcvSeq, pkt.seq).encode(pkt.payload)
            }
        }
        return out
    }

    companion object {
        const val DEFAULT_WINDOW = 16
        const val DEFAULT_RTO_MS = 1_500L
        const val DEFAULT_MAX_RETRIES = 5
    }
}
