@file:Suppress("MagicNumber") // čísla zpráv a stavových kódů jsou daná protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import app.pulse4.domain.tr

/**
 * Čísla zpráv GFDI (Garmin Flexible Device Interface). Stav ověření každé hodnoty vede
 * `docs/garmin-ble-provenance.md`; do ověření na skutečných hodinkách jsou všechny vedené jako hypotéza.
 */
object GfdiId {
    const val RESPONSE = 5000
    const val DOWNLOAD_REQUEST = 5002
    const val UPLOAD_REQUEST = 5003
    const val FILE_TRANSFER_DATA = 5004
    const val CREATE_FILE = 5005
    const val DIRECTORY_FILE_FILTER = 5007
    const val SET_FILE_FLAG = 5008
    const val FIT_DEFINITION = 5011
    const val FIT_DATA = 5012
    const val WEATHER_REQUEST = 5014
    const val DEVICE_INFORMATION = 5024
    const val DEVICE_SETTINGS = 5026
    const val SYSTEM_EVENT = 5030
    const val SUPPORTED_FILE_TYPES_REQUEST = 5031
    const val NOTIFICATION_UPDATE = 5033
    const val NOTIFICATION_CONTROL = 5034
    const val NOTIFICATION_DATA = 5035
    const val NOTIFICATION_SUBSCRIPTION = 5036
    const val SYNCHRONIZATION = 5037
    const val FIND_MY_PHONE_REQUEST = 5039
    const val FIND_MY_PHONE_CANCEL = 5040
    const val MUSIC_CONTROL = 5041
    const val MUSIC_CONTROL_CAPABILITIES = 5042
    const val PROTOBUF_REQUEST = 5043
    const val PROTOBUF_RESPONSE = 5044
    const val MUSIC_CONTROL_ENTITY_UPDATE = 5049
    const val CONFIGURATION = 5050
    const val CURRENT_TIME_REQUEST = 5052
    const val AUTH_NEGOTIATION = 5101

    private val names: Map<Int, String> by lazy {
        GfdiId::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
            .associate { it.getInt(null) to it.name }
    }

    fun name(id: Int): String = names[id] ?: "UNKNOWN_$id"
}

/** Stav v odpovědi [GfdiId.RESPONSE]. */
enum class GfdiStatus(val code: Int) {
    ACK(0), NAK(1), UNSUPPORTED(2), DECODE_ERROR(3), CRC_ERROR(4), LENGTH_ERROR(5);

    companion object {
        fun of(code: Int): GfdiStatus? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Jedna zpráva GFDI. [sequence] je vyplněné jen u „komprimovaného“ čísla zprávy (nejvyšší bit nastavený):
 * pak spodní bajt + 5000 dává číslo zprávy a bity 8–14 pořadové číslo.
 */
class GfdiMessage(val id: Int, val payload: ByteArray, val sequence: Int? = null) {
    val name: String get() = GfdiId.name(id)

    fun reader() = LeReader(payload)

    override fun toString(): String = "$name(${payload.size} B${sequence?.let { ", seq=$it" } ?: ""})"
}

/**
 * Rámec zprávy uvnitř COBS: `délka u16 | číslo zprávy u16 | data | CRC-16 u16`, vše little-endian.
 * Délka zahrnuje celý rámec včetně sebe a CRC. CRC (viz [GarminCrc]) se počítá ze všeho před ním.
 */
object GfdiCodec {
    const val HEADER = 4
    const val TRAILER = 2
    private const val COMPRESSED_FLAG = 0x8000
    private const val COMPRESSED_BASE = 5000

    fun encode(msg: GfdiMessage): ByteArray {
        val len = HEADER + msg.payload.size + TRAILER
        if (len > 0xFFFF) throw GarminProtocolException(tr("Zpráva je příliš dlouhá: $len B", "The message is too long: $len B"))
        val body = LeWriter().u16(len).u16(msg.id).bytes(msg.payload).toByteArray()
        return LeWriter().bytes(body).u16(GarminCrc.of(body)).toByteArray()
    }

    @Suppress("ThrowsCount") // délka, CRC a hlavička se hlásí zvlášť kvůli diagnostice záznamu provozu
    fun decode(frame: ByteArray): GfdiMessage {
        if (frame.size < HEADER + TRAILER) throw GarminProtocolException(tr(
            "Rámec GFDI je kratší než hlavička (${frame.size} B)",
            "The GFDI frame is shorter than its header (${frame.size} B)",
        ))
        val r = LeReader(frame)
        val len = r.u16()
        if (len != frame.size) throw GarminProtocolException(tr("Délka v hlavičce $len ≠ skutečná ${frame.size}", "Length in the header $len ≠ actual ${frame.size}"))
        val rawId = r.u16()
        val crcActual = GarminCrc.of(frame, 0, frame.size - TRAILER)
        val crcStored = LeReader(frame, frame.size - TRAILER).u16()
        if (crcActual != crcStored) throw GarminProtocolException(tr("CRC nesouhlasí: %04x ≠ %04x", "CRC does not match: %04x ≠ %04x").format(crcStored, crcActual))
        val payload = frame.copyOfRange(HEADER, frame.size - TRAILER)
        return if (rawId and COMPRESSED_FLAG != 0) {
            GfdiMessage(id = (rawId and 0xFF) + COMPRESSED_BASE, payload = payload, sequence = (rawId ushr 8) and 0x7F)
        } else {
            GfdiMessage(rawId, payload)
        }
    }

    /** Zpráva připravená k odeslání po BLE (COBS + oddělovače). */
    fun toWire(msg: GfdiMessage): ByteArray = Cobs.frame(encode(msg))
}

/** Odpověď na zprávu (hodinky i telefon odpovídají [GfdiId.RESPONSE] s číslem původní zprávy a stavem). */
data class GfdiResponse(val requestId: Int, val status: Int, val extra: ByteArray) {
    val ack: Boolean get() = status == GfdiStatus.ACK.code

    fun toMessage() = GfdiMessage(GfdiId.RESPONSE, LeWriter().u16(requestId).u8(status).bytes(extra).toByteArray())

    companion object {
        fun parse(msg: GfdiMessage): GfdiResponse {
            val r = msg.reader()
            return GfdiResponse(r.u16(), r.u8(), r.rest())
        }

        fun ack(requestId: Int, extra: ByteArray = ByteArray(0)) = GfdiResponse(requestId, GfdiStatus.ACK.code, extra)

        fun status(requestId: Int, status: GfdiStatus) = GfdiResponse(requestId, status.code, ByteArray(0))
    }

    override fun equals(other: Any?): Boolean =
        other is GfdiResponse && other.requestId == requestId && other.status == status && other.extra.contentEquals(extra)

    override fun hashCode(): Int = (requestId * 31 + status) * 31 + extra.contentHashCode()
}
