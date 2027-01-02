@file:Suppress("MagicNumber") // rozložení zpráv je dané protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import java.time.Instant
import java.time.ZoneId

/** Čas Garmin/FIT: sekundy od 1989-12-31T00:00:00Z (veřejně popsané v FIT SDK jako `date_time`). */
object GarminTime {
    const val EPOCH_OFFSET_S = 631_065_600L

    fun toEpochMs(garminSeconds: Long): Long = (garminSeconds + EPOCH_OFFSET_S) * 1000L

    fun fromEpochMs(epochMs: Long): Long = epochMs / 1000L - EPOCH_OFFSET_S
}

/** Informace o hodinkách, které hodinky posílají hned po otevření GFDI kanálu. */
data class DeviceInformation(
    val protocolVersion: Int,
    val productNumber: Int,
    val unitId: Long,
    val softwareVersion: Int,
    val maxPacketSize: Int,
    val bluetoothName: String,
    val deviceName: String,
    val deviceModel: String,
) {
    /** Verze firmwaru tak, jak ji ukazují hodinky (např. 1234 → „12.34“). */
    val softwareVersionLabel: String get() = "%d.%02d".format(softwareVersion / 100, softwareVersion % 100)

    fun toMessage() = GfdiMessage(
        GfdiId.DEVICE_INFORMATION,
        LeWriter().u16(protocolVersion).u16(productNumber).u32(unitId).u16(softwareVersion).u16(maxPacketSize)
            .lpString(bluetoothName).lpString(deviceName).lpString(deviceModel).toByteArray(),
    )

    companion object {
        fun parse(msg: GfdiMessage): DeviceInformation {
            val r = msg.reader()
            return DeviceInformation(
                protocolVersion = r.u16(),
                productNumber = r.u16(),
                unitId = r.u32(),
                softwareVersion = r.u16(),
                maxPacketSize = r.u16(),
                bluetoothName = if (r.remaining > 0) r.lpString() else "",
                deviceName = if (r.remaining > 0) r.lpString() else "",
                deviceModel = if (r.remaining > 0) r.lpString() else "",
            )
        }
    }
}

/**
 * Odpověď telefonu na [DeviceInformation]: ACK a údaje o „hostiteli“. Telefon se představí jako obecný Android
 * hostitel; žádné identifikátory Garmin Connect se nepředstírají.
 */
data class HostInformation(
    val protocolVersion: Int = 150,
    val productNumber: Int = 0xFFFF,
    val unitId: Long = 0xFFFF_FFFFL,
    val softwareVersion: Int = 7791,
    val maxPacketSize: Int = 0xFFFF,
    val bluetoothName: String = "pulse4",
    val manufacturer: String = "pulse4",
    val model: String = "Android",
    /** Pevná hodnota příznaků protokolu; `null` = odvodit z verze protokolu hodinek (viz [toResponse]). */
    val protocolFlags: Int? = null,
) {
    /**
     * @param watchProtocolVersion verze protokolu z DEVICE_INFORMATION hodinek. Hodinky s protokolem 1xx dostanou
     *   příznak 1, ostatní 0 (stejné pravidlo jako referenční implementace).
     */
    fun toResponse(watchProtocolVersion: Int = 0): GfdiMessage {
        val flags = protocolFlags ?: if (watchProtocolVersion / 100 == 1) 1 else 0
        return GfdiResponse.ack(
            GfdiId.DEVICE_INFORMATION,
            LeWriter().u16(protocolVersion).u16(productNumber).u32(unitId).u16(softwareVersion).u16(maxPacketSize)
                .lpString(bluetoothName).lpString(manufacturer).lpString(model).u8(flags).toByteArray(),
        ).toMessage()
    }
}

/** Bitová maska schopností (CONFIGURATION). Hodinky pošlou svoji, telefon odpoví vlastní. */
data class Configuration(val capabilities: ByteArray) {
    fun has(bit: Int): Boolean = bit / 8 < capabilities.size && (capabilities[bit / 8].toInt() ushr (bit % 8)) and 1 == 1

    fun toMessage() = GfdiMessage(GfdiId.CONFIGURATION, LeWriter().u8(capabilities.size).bytes(capabilities).toByteArray())

    override fun equals(other: Any?) = other is Configuration && other.capabilities.contentEquals(capabilities)
    override fun hashCode() = capabilities.contentHashCode()

    companion object {
        fun parse(msg: GfdiMessage): Configuration {
            val r = msg.reader()
            val n = r.u8()
            return Configuration(r.bytes(minOf(n, r.remaining)))
        }

        /** Maska schopností telefonu podle zvolené sady. */
        fun host(capabilities: HostCapabilities = HostCapabilities.SYNC_AND_TIME): Configuration {
            val bits = ByteArray(HOST_MASK_BYTES)
            for (bit in capabilities.bits) bits[bit / 8] = (bits[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
            return Configuration(bits)
        }

        /** Délka masky, kterou posílá referenční implementace (104 schopností). */
        const val HOST_MASK_BYTES = 13
    }
}

/**
 * Sada schopností, kterou telefon hlásí v CONFIGURATION. Bit n odpovídá n-té schopnosti ve výčtu, který používá
 * Gadgetbridge (`GarminCapability`): 0 CONNECT_MOBILE_FIT_LINK, 3 SYNC, 4 DEVICE_INITIATES_SYNC,
 * 5 HOST_INITIATED_SYNC_REQUESTS, 6 GNCS (notifikace), 14 CONNECTIQ_WATCH_FACE_DOWNLOAD, 22 LIVETRACK,
 * 71 CURRENT_TIME_REQUEST_SUPPORT, 92 REALTIME_SETTINGS.
 */
enum class HostCapabilities(val bits: List<Int>) {
    /**
     * Jen to, co pulse4 umí: synchronizace souborů a čas. Neslibuje notifikace, stahování ciferníků ani LiveTrack.
     * Zmenšenou sadu zatím nikdo na skutečných hodinkách neověřil (viz docs/garmin-ble.md).
     */
    SYNC_AND_TIME(listOf(0, 3, 4, 5, 71)),

    /** Krátké spojení kvůli ovládání ([WatchControl]): navíc hledání hodinek (9) a jejich nastavení (92). */
    CONTROL(SYNC_AND_TIME.bits + listOf(9, 92)),

    /** Zástup za Garmin Connect ([PhoneStandIn]): navíc jen hledání telefonu (8). */
    STAND_IN(SYNC_AND_TIME.bits + listOf(8)),

    /** Trvalé spojení ([WatchCompanion]): navíc upozornění (6, GNCS) a hledání telefonu (8). */
    COMPANION(CONTROL.bits + listOf(6, 8)),
    ;

    companion object {
        /** Schopnost „telefon posílá upozornění“. */
        const val GNCS = 6

        /** Schopnost „nastavení hodinek jde měnit z telefonu“. */
        const val REALTIME_SETTINGS = 92
    }
}

/** Systémové události posílané telefonem (např. „synchronizace připravena“, „synchronizace hotová“). */
enum class SystemEvent(val code: Int) {
    SYNC_COMPLETE(0),
    SYNC_FAIL(1),
    FACTORY_RESET(2),
    PAIR_START(3),
    PAIR_COMPLETE(4),
    PAIR_FAIL(5),
    HOST_DID_ENTER_FOREGROUND(6),
    HOST_DID_ENTER_BACKGROUND(7),
    SYNC_READY(8),
    NEW_DOWNLOAD_AVAILABLE(9),
    DEVICE_SOFTWARE_UPDATE(10),
    DEVICE_DISCONNECT(11),
    TUTORIAL_COMPLETE(12),
    SETUP_WIZARD_START(13),
    SETUP_WIZARD_COMPLETE(14),
    SETUP_WIZARD_SKIPPED(15),
    TIME_UPDATED(16),
    ;

    fun toMessage(value: Int = 0) = GfdiMessage(GfdiId.SYSTEM_EVENT, LeWriter().u8(code).u8(value).toByteArray())

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** Hodinky oznamují, že mají nová data k synchronizaci; maska říká, jaké druhy souborů. */
data class SynchronizationRequest(val type: Int, val bitmask: Long) {
    /** Bit „jsou nová data“ – pro jistotu bereme jakýkoli nenulový požadavek jako podnět ke stažení adresáře. */
    val wantsSync: Boolean get() = bitmask != 0L || type != 0

    companion object {
        fun parse(msg: GfdiMessage): SynchronizationRequest {
            val r = msg.reader()
            val type = r.u8()
            val size = if (r.remaining > 0) r.u8() else 0
            var mask = 0L
            for (i in 0 until minOf(size, 8, r.remaining)) mask = mask or (r.u8().toLong() shl (8 * i))
            return SynchronizationRequest(type, mask)
        }
    }
}

/** Žádost hodinek o aktuální čas a pásmo; odpověď nastaví hodinky podle telefonu. */
data class CurrentTimeRequest(val referenceId: Long) {
    fun response(nowMs: Long, zone: ZoneId): GfdiMessage {
        val instant = Instant.ofEpochMilli(nowMs)
        val rules = zone.rules
        val offsetS = rules.getOffset(instant).totalSeconds
        val next = rules.nextTransition(instant)
        val afterNext = next?.let { rules.nextTransition(it.instant) }
        // Pořadí jako v referenční implementaci: nejdřív přechod, kterým aktuální období skončí až po příštím
        // („konec“), potom nejbližší přechod („začátek“). Pásmo bez změn času posílá nuly.
        val nextTransition = next?.let { GarminTime.fromEpochMs(it.instant.toEpochMilli()) } ?: 0L
        val transitionAfterNext = afterNext?.let { GarminTime.fromEpochMs(it.instant.toEpochMilli()) } ?: 0L
        val payload = LeWriter().u32(referenceId).u32(GarminTime.fromEpochMs(nowMs)).s32(offsetS)
            .u32(transitionAfterNext).u32(nextTransition).toByteArray()
        return GfdiResponse.ack(GfdiId.CURRENT_TIME_REQUEST, payload).toMessage()
    }

    companion object {
        fun parse(msg: GfdiMessage) = CurrentTimeRequest(if (msg.payload.size >= 4) msg.reader().u32() else 0L)
    }
}

/** Žádost o stažení souboru: index 0 je adresář souborů. */
data class DownloadRequest(
    val fileIndex: Int,
    val dataOffset: Long = 0,
    val newTransfer: Boolean = true,
    val crcSeed: Int = 0,
    val dataSize: Long = 0,
) {
    fun toMessage() = GfdiMessage(
        GfdiId.DOWNLOAD_REQUEST,
        LeWriter().u16(fileIndex).u32(dataOffset).u8(if (newTransfer) 1 else 0).u16(crcSeed).u32(dataSize).toByteArray(),
    )

    companion object {
        fun parse(msg: GfdiMessage): DownloadRequest {
            val r = msg.reader()
            return DownloadRequest(r.u16(), r.u32(), r.u8() == 1, r.u16(), r.u32())
        }
    }
}

/** Odpověď hodinek na [DownloadRequest]: celková velikost souboru (0 nebo chybový stav = soubor nelze stáhnout). */
data class DownloadResponse(val status: Int, val downloadStatus: Int, val fileSize: Long) {
    val ok: Boolean get() = status == GfdiStatus.ACK.code && downloadStatus == 0

    companion object {
        fun parse(resp: GfdiResponse): DownloadResponse {
            val r = LeReader(resp.extra)
            val dl = if (r.remaining > 0) r.u8() else -1
            val size = if (r.remaining >= 4) r.u32() else 0L
            return DownloadResponse(resp.status, dl, size)
        }

        fun ok(fileSize: Long) = GfdiResponse.ack(GfdiId.DOWNLOAD_REQUEST, LeWriter().u8(0).u32(fileSize).toByteArray())
    }
}

/**
 * Část přenášeného souboru: `příznaky u8 | CRC u16 | posun u32 | data`. CRC je průběžné CRC souboru včetně
 * této části (semínko = CRC předchozích částí), takže každý blok ověřujeme a chyba přenosu se pozná hned.
 */
data class FileTransferData(val flags: Int, val crc: Int, val offset: Long, val data: ByteArray) {
    fun toMessage() = GfdiMessage(GfdiId.FILE_TRANSFER_DATA, LeWriter().u8(flags).u16(crc).u32(offset).bytes(data).toByteArray())

    override fun equals(other: Any?) =
        other is FileTransferData && other.flags == flags && other.crc == crc && other.offset == offset && other.data.contentEquals(data)
    override fun hashCode() = (offset.hashCode() * 31 + crc) * 31 + data.contentHashCode()

    companion object {
        fun parse(msg: GfdiMessage): FileTransferData {
            val r = msg.reader()
            return FileTransferData(r.u8(), r.u16(), r.u32(), r.rest())
        }

        /** Potvrzení části: ACK + stav přenosu (0 = pokračuj, 1 = znovu, 2 = přerušit) + další očekávaný posun. */
        fun ack(nextOffset: Long, transferStatus: Int = TRANSFER_OK) =
            GfdiResponse.ack(GfdiId.FILE_TRANSFER_DATA, LeWriter().u8(transferStatus).u32(nextOffset).toByteArray()).toMessage()

        const val TRANSFER_OK = 0
        const val TRANSFER_RESEND = 1
        const val TRANSFER_ABORT = 2
    }
}

/** Nastavení příznaků souboru (např. archivace po stažení, aby ho hodinky znovu nenabízely). */
data class SetFileFlags(val fileIndex: Int, val flags: Int) {
    fun toMessage() = GfdiMessage(GfdiId.SET_FILE_FLAG, LeWriter().u16(fileIndex).u8(flags).toByteArray())

    companion object {
        /** Bit „archivováno“. Hypotéza, výchozí synchronizace ho nepoužívá (viz [FileSyncOptions.archiveAfterDownload]). */
        const val ARCHIVE = 0x10
    }
}

/**
 * Vyjednání ověření (`AUTH_NEGOTIATION`, 5101) na moderních hodinkách (Fenix 7, Forerunner 955, Venu 2S…).
 * Žádost: `neznámý bajt u8 | příznaky u32`. Odpověď po dokončeném BLE párování (bondu):
 * `ACK | výsledek 0 (souhlas) | tentýž bajt | tytéž příznaky`.
 */
data class AuthNegotiation(val unknown: Int, val flags: Long) {
    fun ackResponse(): GfdiMessage =
        GfdiResponse.ack(GfdiId.AUTH_NEGOTIATION, LeWriter().u8(RESULT_OK).u8(unknown).u32(flags).toByteArray()).toMessage()

    companion object {
        private const val RESULT_OK = 0

        /** Kratší žádost, než popisuje rozložení, se doplní nulami (odpověď má vždy plnou délku). */
        fun parse(msg: GfdiMessage): AuthNegotiation {
            val r = msg.reader()
            val unknown = if (r.remaining > 0) r.u8() else 0
            return AuthNegotiation(unknown, if (r.remaining >= FLAGS_BYTES) r.u32() else 0L)
        }

        private const val FLAGS_BYTES = 4
    }
}

/** Typ souboru, který hodinky umějí poslat (odpověď na SUPPORTED_FILE_TYPES_REQUEST). */
data class SupportedFileType(val dataType: Int, val subType: Int, val name: String)

/** Dotaz na typy souborů hodinek (bez dat) a čtení odpovědi `počet u8 | (datový typ u8, podtyp u8, název)…`. */
object SupportedFileTypes {
    fun request() = GfdiMessage(GfdiId.SUPPORTED_FILE_TYPES_REQUEST, ByteArray(0))

    fun parse(resp: GfdiResponse): List<SupportedFileType> {
        val r = LeReader(resp.extra)
        if (!resp.ack || r.remaining == 0) return emptyList()
        val count = r.u8()
        val out = ArrayList<SupportedFileType>(count)
        while (out.size < count && r.remaining >= ENTRY_MIN_BYTES) out += SupportedFileType(r.u8(), r.u8(), r.lpString())
        return out
    }

    private const val ENTRY_MIN_BYTES = 3
}

/**
 * Rámec `PROTOBUF_REQUEST (5043)` / `PROTOBUF_RESPONSE (5044)`:
 * `requestId u16 | dataOffset u32 | totalLength u32 | partLength u32 | protobufBytes`. Délku části potvrzují všechny
 * zprávy zachycené z fenixu 7 (2026-12-26).
 */
data class ProtobufPacket(val requestId: Int, val dataOffset: Long, val totalLength: Long, val payload: ByteArray) {
    fun toMessage(messageId: Int = GfdiId.PROTOBUF_REQUEST): GfdiMessage = GfdiMessage(
        messageId,
        LeWriter().u16(requestId).u32(dataOffset).u32(totalLength).u32(payload.size.toLong()).bytes(payload).toByteArray(),
    )

    /**
     * Přijato, ale pulse4 takovou žádost nezná: `requestId u16 | dataOffset u32 | zahozeno u8 | důvod u8`. Na odpověď
     * bez čísla žádosti fenix 7 nedá a po 5 s žádost opakuje (záznam 2026-12-27).
     */
    fun refusal() = GfdiResponse.ack(GfdiId.PROTOBUF_REQUEST, LeWriter().u16(requestId).u32(dataOffset).u8(1).u8(UNKNOWN_REQUEST).toByteArray())

    /** Přijato a zpracováno; stejný tvar jako [refusal], oba poslední bajty 0. */
    fun accepted(messageId: Int) = GfdiResponse.ack(messageId, LeWriter().u16(requestId).u32(dataOffset).u16(0).toByteArray())

    override fun equals(other: Any?): Boolean =
        other is ProtobufPacket && other.requestId == requestId && other.dataOffset == dataOffset &&
            other.totalLength == totalLength && other.payload.contentEquals(payload)

    override fun hashCode(): Int = (requestId * 31 + dataOffset.hashCode()) * 31 + payload.contentHashCode()

    companion object {
        const val HEADER_BYTES = 14
        private const val UNKNOWN_REQUEST = 100

        fun parseOrNull(msg: GfdiMessage): ProtobufPacket? {
            if (msg.payload.size < HEADER_BYTES) return null
            val r = msg.reader()
            val head = ProtobufPacket(r.u16(), r.u32(), r.u32(), ByteArray(0))
            val size = r.u32()
            return head.copy(payload = r.rest()).takeIf { it.payload.size.toLong() == size }
        }
    }
}
