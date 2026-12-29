@file:Suppress("MagicNumber") // kódy správy kanálů jsou dané protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import java.util.UUID

/**
 * GATT rozhraní Garmin hodinek. Novější modely (zhruba od roku 2018) mají jednu službu s páry charakteristik
 * „zápis/notifikace“, přes které běží multiplexní vrstva ML (multi-link). Starší varianty jsou vedené jen pro
 * rozpoznání v diagnostice, implementace je zatím nepodporuje.
 *
 * Stav: UUID jsou převzatá z veřejně dostupných popisů a ověřitelná prostým GATT průzkumem (nRF Connect), v kódu
 * vedená jako hypotéza, dokud je nepotvrdí záznam z hodinek uživatele.
 */
object GarminGatt {
    val SERVICE_V2: UUID = UUID.fromString("6a4e2800-667b-11e3-949a-0800200c9a66")

    /** Notifikace hodinky → telefon. Garmin nabízí víc párů (2810/2820 až 2814/2824; zápis = notifikace + 0x10). */
    val RX_NOTIFY_V2: UUID = UUID.fromString("6a4e2810-667b-11e3-949a-0800200c9a66")

    /** Zápis telefon → hodinky (write without response). */
    val TX_WRITE_V2: UUID = UUID.fromString("6a4e2820-667b-11e3-949a-0800200c9a66")

    val RX_NOTIFY_V2_ALT1: UUID = UUID.fromString("6a4e2811-667b-11e3-949a-0800200c9a66")
    val TX_WRITE_V2_ALT1: UUID = UUID.fromString("6a4e2821-667b-11e3-949a-0800200c9a66")

    val RX_NOTIFY_V2_ALT2: UUID = UUID.fromString("6a4e2812-667b-11e3-949a-0800200c9a66")
    val TX_WRITE_V2_ALT2: UUID = UUID.fromString("6a4e2822-667b-11e3-949a-0800200c9a66")

    /**
     * Páry (RX notifikace, TX zápis) ve službě V2 v pořadí přednosti. Modely se liší tím, který pár nabízejí,
     * proto se zkouší všech pět (2810 až 2814).
     */
    val V2_PAIRS: List<Pair<UUID, UUID>> = (0 until V2_PAIR_COUNT).map { i ->
        UUID.fromString("6a4e281$i-667b-11e3-949a-0800200c9a66") to UUID.fromString("6a4e282$i-667b-11e3-949a-0800200c9a66")
    }
    private const val V2_PAIR_COUNT = 5

    /** Starší transport (bez ML). Jen pro rozpoznání v průzkumu GATT. */
    val SERVICE_V1: UUID = UUID.fromString("6a4e2401-667b-11e3-949a-0800200c9a66")

    /** Nejstarší transport (Vivo/Forerunner ~2014). Jen pro rozpoznání. */
    val SERVICE_V0: UUID = UUID.fromString("9b012401-bc30-ce9a-e111-0f67e491abde")

    /** Client Characteristic Configuration Descriptor pro zapnutí notifikací (standard Bluetooth SIG). */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun transportOf(serviceUuids: Collection<UUID>): Transport = when {
        SERVICE_V2 in serviceUuids -> Transport.V2_MULTILINK
        SERVICE_V1 in serviceUuids -> Transport.V1_UNSUPPORTED
        SERVICE_V0 in serviceUuids -> Transport.V0_UNSUPPORTED
        else -> Transport.NOT_GARMIN
    }

    enum class Transport { V2_MULTILINK, V1_UNSUPPORTED, V0_UNSUPPORTED, NOT_GARMIN }
}

/** Služby, které lze přes ML zaregistrovat. Soubory dává jen GFDI, živé hodnoty mají vlastní služby. */
enum class MlService(val code: Int) {
    GFDI(1),
    REGISTRATION(4),
    REALTIME_HR(6),
    REALTIME_STEPS(7),
    REALTIME_CALORIES(8),
    REALTIME_FLOORS(9),
    REALTIME_INTENSITY(10),
    REALTIME_HRV(12),
    REALTIME_BODY_BATTERY(20),
    REALTIME_RESPIRATION(21),
    ;

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** Typy zpráv správy kanálů (handle 0). */
enum class MlMgmtType(val code: Int) {
    REGISTER_REQUEST(0),
    REGISTER_RESPONSE(1),
    CLOSE_HANDLE_REQUEST(2),
    CLOSE_HANDLE_RESPONSE(3),
    UNKNOWN_HANDLE(4),
    CLOSE_ALL_REQUEST(5),
    CLOSE_ALL_RESPONSE(6),
    UNKNOWN_REQUEST(7),
    UNKNOWN_RESPONSE(8),
    ;

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/**
 * Vrstva ML: každý BLE paket začíná bajtem „handle“. Handle 0 je správa kanálů, ostatní nesou data zaregistrované
 * služby (u GFDI proud COBS rámců). Zpráva správy: `0x00 | typ u8 | id klienta u64 | služba u16 | [stav u8 | handle u8 | spolehlivý u8]`.
 *
 * Žádosti telefonu mají vždy 13 bajtů: za službou následuje jeden bajt (u registrace požadavek na spolehlivý
 * transport: 2 = ano, 0 = ne; u zavření všech kanálů 0; u zavření jednoho kanálu jeho handle).
 */
sealed interface MlMgmt {
    val clientId: Long

    data class RegisterRequest(override val clientId: Long, val service: Int, val reliable: Boolean = false) : MlMgmt
    data class RegisterResponse(override val clientId: Long, val service: Int, val status: Int, val handle: Int, val reliable: Int) : MlMgmt {
        val ok: Boolean get() = status == 0

        /** Spolehlivý kanál (MLR): hodinky ho hlásí příznakem i nejvyšším bitem handlu (např. 0x86 = kanál 6). */
        val isReliable: Boolean get() = reliable != 0 || handle and MlrHeader.RELIABLE_FLAG != 0

        /** Číslo kanálu, jak ho nesou pakety: u MLR 3 bity, jinak celý handle. */
        val channel: Int get() = if (isReliable) handle and MlrHeader.MAX_HANDLE else handle

        /** Odmítnutí stavem 3 nese místo kanálu číslo notifikační charakteristiky, na které to má telefon zkusit znovu (0x2810). */
        val tryOn: UUID?
            get() = GarminGatt.V2_PAIRS.map { it.first }.takeIf { status == MlRegisterStatus.ALREADY_IN_USE }
                ?.firstOrNull { it.toString().substring(SHORT_ID) == "%04x".format((reliable shl Byte.SIZE_BITS) or handle) }

        private companion object {
            /** Kde je v UUID Garminu krátké číslo charakteristiky. */
            val SHORT_ID = 4..7
        }
    }
    data class CloseAllRequest(override val clientId: Long) : MlMgmt
    data class CloseAllResponse(override val clientId: Long, val status: Int) : MlMgmt
    data class CloseHandleRequest(override val clientId: Long, val service: Int, val handle: Int) : MlMgmt
    data class CloseHandleResponse(override val clientId: Long, val service: Int, val handle: Int, val status: Int) : MlMgmt
    data class Other(override val clientId: Long, val type: Int, val raw: ByteArray) : MlMgmt {
        override fun equals(other: Any?) = other is Other && other.clientId == clientId && other.type == type && other.raw.contentEquals(raw)
        override fun hashCode() = raw.contentHashCode()
    }
}

object MultiLink {
    const val MGMT_HANDLE = 0

    /** Hodnota posledního bajtu žádosti o registraci, která žádá spolehlivý transport (MLR). */
    const val RELIABLE_REQUESTED = 2

    fun encode(m: MlMgmt): ByteArray {
        val w = LeWriter().u8(MGMT_HANDLE)
        when (m) {
            is MlMgmt.RegisterRequest ->
                w.u8(MlMgmtType.REGISTER_REQUEST.code).u64(m.clientId).u16(m.service).u8(if (m.reliable) RELIABLE_REQUESTED else 0)
            is MlMgmt.RegisterResponse -> w.u8(MlMgmtType.REGISTER_RESPONSE.code).u64(m.clientId).u16(m.service).u8(m.status).u8(m.handle).u8(m.reliable)
            is MlMgmt.CloseAllRequest -> w.u8(MlMgmtType.CLOSE_ALL_REQUEST.code).u64(m.clientId).u16(0).u8(0)
            is MlMgmt.CloseAllResponse -> w.u8(MlMgmtType.CLOSE_ALL_RESPONSE.code).u64(m.clientId).u16(0).u8(m.status)
            is MlMgmt.CloseHandleRequest -> w.u8(MlMgmtType.CLOSE_HANDLE_REQUEST.code).u64(m.clientId).u16(m.service).u8(m.handle)
            is MlMgmt.CloseHandleResponse -> w.u8(MlMgmtType.CLOSE_HANDLE_RESPONSE.code).u64(m.clientId).u16(m.service).u8(m.handle).u8(m.status)
            is MlMgmt.Other -> w.u8(m.type).u64(m.clientId).bytes(m.raw)
        }
        return w.toByteArray()
    }

    /** Dekóduje paket na handle 0 (včetně úvodního bajtu handle). */
    fun decodeMgmt(packet: ByteArray): MlMgmt {
        val r = LeReader(packet)
        if (r.u8() != MGMT_HANDLE) throw GarminProtocolException(tr("Nejde o paket správy kanálů", "Not a channel management packet"))
        val type = r.u8()
        val client = r.u64()
        return when (MlMgmtType.of(type)) {
            MlMgmtType.REGISTER_REQUEST -> MlMgmt.RegisterRequest(client, r.u16(), reliable = optionalByte(r) == RELIABLE_REQUESTED)
            MlMgmtType.REGISTER_RESPONSE -> MlMgmt.RegisterResponse(client, r.u16(), r.u8(), optionalByte(r), optionalByte(r))
            MlMgmtType.CLOSE_ALL_REQUEST -> MlMgmt.CloseAllRequest(client)
            MlMgmtType.CLOSE_ALL_RESPONSE -> {
                if (r.remaining >= 2) r.u16()
                MlMgmt.CloseAllResponse(client, optionalByte(r))
            }
            MlMgmtType.CLOSE_HANDLE_REQUEST -> MlMgmt.CloseHandleRequest(client, r.u16(), r.u8())
            MlMgmtType.CLOSE_HANDLE_RESPONSE -> MlMgmt.CloseHandleResponse(client, r.u16(), r.u8(), optionalByte(r))
            else -> MlMgmt.Other(client, type, r.rest())
        }
    }

    /** Bajt, který starší firmware nemusí poslat; chybějící se čte jako 0. */
    private fun optionalByte(r: LeReader): Int = if (r.remaining > 0) r.u8() else 0

    /** Rozdělí data služby do BLE paketů `handle | část dat` podle maximální délky zápisu (ATT MTU − 3). */
    fun split(handle: Int, data: ByteArray, maxWrite: Int): List<ByteArray> {
        require(maxWrite >= 2) { tr("Příliš malé MTU", "The MTU is too small") }
        val chunk = maxWrite - 1
        val out = ArrayList<ByteArray>((data.size + chunk - 1) / chunk)
        var i = 0
        while (i < data.size) {
            val end = minOf(data.size, i + chunk)
            out += byteArrayOf(handle.toByte()) + data.copyOfRange(i, end)
            i = end
        }
        return out
    }
}

/** Stavy registrace služby ML podle veřejného popisu protokolu (Gadgetbridge „Garmin Protocol“, kód nepřebírá); stav 3 viděn na fenixu 7. */
object MlRegisterStatus {
    const val SUCCESS = 0
    const val INVALID_SERVICE = 1
    const val PENDING_AUTH = 2
    const val ALREADY_IN_USE = 3
    const val REJECTED = 4

    fun describe(status: Int): String = when (status) {
        SUCCESS -> tr("v pořádku", "fine")
        INVALID_SERVICE -> tr("neznámá služba", "unknown service")
        PENDING_AUTH -> tr("čeká na ověření", "waiting for verification")
        ALREADY_IN_USE -> tr("drží ji jiná aplikace", "held by another app")
        REJECTED -> tr("odmítnuto", "refused")
        else -> tr("neznámý stav", "unknown status")
    }
}
