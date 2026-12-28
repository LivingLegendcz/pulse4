package app.pulse4.garmin.ble.tools

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.garmin.ble.FitIntegrity
import app.pulse4.garmin.ble.GarminCrc
import app.pulse4.garmin.ble.LiveValueReader
import app.pulse4.garmin.ble.MlMgmt
import app.pulse4.garmin.ble.MlrHeader
import app.pulse4.garmin.ble.MultiLink
import app.pulse4.garmin.ble.hexToBytes
import app.pulse4.garmin.ble.toHex

/**
 * Co z telefonu v balíčku diagnostiky neodejde: poloha a sériové číslo hodinek. V telefonu zůstávají záznamy celé
 * (zapečetěné), upravuje se jen kopie do balíčku, takže to platí i pro záznamy pořízené starší verzí.
 */
internal object BundlePrivacy {
    private const val U32_MAX = 0xFFFF_FFFFL
    private const val BYTE_MASK = 0xFF

    /** Poznámky, které opisují obsah zprávy (protobuf nese i poslední polohu). */
    private val CONTENT_NOTES = listOf("PROTOBUF_REQUEST", "AUTH_NEGOTIATION")
    private const val SOURCE_NOTE = "zdroj "
    private const val HIDDEN = "(obsah vynechán)"

    /**
     * Záznam provozu bez obsahu zpráv. Zůstává čas, směr, velikost a pořadí, celá správa kanálů a živé hodnoty, které
     * pulse4 čte. Ostatní pakety se zkrátí na hlavičku: nesou údaje o hodinkách, polohu a soubory (i s trasou GPS).
     */
    fun traffic(log: String): String {
        val live = HashSet<Pair<String, Int>>()
        var source = ""
        return log.lineSequence().mapNotNull { line ->
            val time = line.substringBefore(' ')
            val kind = line.substringAfter(' ', "").substringBefore(' ')
            val body = line.substringAfter(' ', "").substringAfter(' ', "").trim()
            when {
                line.startsWith("#") -> line
                kind == "NOTE" -> {
                    if (body.startsWith(SOURCE_NOTE)) source = body
                    val hidden = CONTENT_NOTES.firstOrNull { body.startsWith(it) }
                    if (hidden == null) line else "$time NOTE $hidden $HIDDEN"
                }
                // Nečitelný řádek se do balíčku nedostane, nejde poznat, co nese.
                else -> runCatchingCancellable { body.hexToBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?.let { "$time $kind ${packet(source, it, live).toHex()}" }
            }
        }.joinToString("\n", postfix = "\n")
    }

    private fun packet(source: String, packet: ByteArray, live: MutableSet<Pair<String, Int>>): ByteArray {
        val handle = packet[0].toInt() and BYTE_MASK
        if (handle == MultiLink.MGMT_HANDLE) {
            val answer = runCatchingCancellable { MultiLink.decodeMgmt(packet) }.getOrNull()
            if (answer is MlMgmt.RegisterResponse && answer.ok) {
                val channel = source to answer.handle
                // Číslo kanálu mohlo dřív patřit živé službě.
                if (!answer.isReliable && LiveValueReader.SERVICES.any { it.code == answer.service }) live += channel else live -= channel
            }
            return packet
        }
        val header = if (MlrHeader.isReliable(packet)) MlrHeader.HEADER_SIZE else 1
        return if (source to handle in live) packet else packet.copyOf(minOf(header, packet.size))
    }

    /**
     * FIT soubor s vynulovaným sériovým číslem hodinek. Číslo je v `file_id`, `device_info` i ve zprávách bez veřejného
     * popisu, proto se nahradí všude, kde se jeho čtyři bajty objeví, a kontrolní součet se spočítá znovu.
     * FIT soubor, ze kterého číslo přečíst nejde, do balíčku nepatří (výjimka = položka se vynechá a uvede v README).
     */
    fun fit(bytes: ByteArray): ByteArray = if (FitIntegrity.headerSize(bytes, 0) == null) bytes else withoutSerial(bytes)

    private fun withoutSerial(bytes: ByteArray): ByteArray {
        val parsed = FitHealthImporter.parse(bytes)
        check(parsed is FitHealthResult.Ok && FitIntegrity.isWhole(bytes)) { "FIT soubor nejde přečíst" }
        val serial = parsed.health.info?.serialNumber?.and(U32_MAX)?.takeIf { it != 0L && it != U32_MAX } ?: return bytes
        val out = bytes.copyOf()
        val little = ByteArray(Int.SIZE_BYTES) { (serial ushr (it * Byte.SIZE_BITS)).toByte() }
        for (number in listOf(little, little.reversedArray())) {
            for (at in 0..out.size - number.size) if (number.indices.all { out[at + it] == number[it] }) out.fill(0, at, at + number.size)
        }
        return out.also(::sign)
    }

    private fun sign(file: ByteArray) {
        var start = 0
        while (start < file.size) {
            val crcAt = start + checkNotNull(FitIntegrity.headerSize(file, start)) + FitIntegrity.u32(file, start + FitIntegrity.DATA_SIZE_AT).toInt()
            val crc = GarminCrc.of(file, start, crcAt)
            file[crcAt] = crc.toByte()
            file[crcAt + 1] = (crc ushr Byte.SIZE_BITS).toByte()
            start = crcAt + FitIntegrity.CRC_BYTES
        }
    }
}
