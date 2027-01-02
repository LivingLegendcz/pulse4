@file:Suppress("MagicNumber") // rozložení hlavičky a prvního záznamu FIT souboru podle specifikace FIT

package app.pulse4.garmin.ble

import java.security.MessageDigest

private fun sha256Hex(bytes: ByteArray, length: Int): String =
    MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest().joinToString("") { "%02x".format(it) }

/**
 * Klíč obsahu souboru, stejný pro BLE i USB-C: velikost + SHA-256 celého souboru. Klíče cest se liší (BLE: údaje
 * z adresáře, USB: složka a jméno), proto se soubor stažený jednou cestou dřív zpracovával i druhou.
 *
 * O tom, jestli se soubor zpracuje, rozhoduje jen tento klíč. První verze brala velikost a prvních 512 bajtů: dva
 * různé soubory stejné velikosti se stejným začátkem pak měly stejný klíč a druhý se potichu a natrvalo přeskočil.
 */
object FitContentKey {
    private const val PREFIX = "fitc2/"

    fun of(bytes: ByteArray): String = PREFIX + bytes.size + "/" + sha256Hex(bytes, bytes.size)
}

/** Čím Garmin soubor hodinek pozná: druh (`file_id.type`), sériové číslo a čas vytvoření v sekundách času Garminu. */
data class WatchFileId(val type: Int, val serial: Long, val createdS: Long) {
    val createdMs: Long get() = GarminTime.toEpochMs(createdS)
    override fun toString() = "$type/$serial/$createdS"
}

/**
 * Klíč začátku souboru: jen nápověda, podle které BLE přestane stahovat soubor, který už přišel kabelem (stažení
 * vzduchem trvá minuty). Protože na něm závisí „tento soubor už nestahovat“, vzniká jen tam, kde začátek soubor
 * sám jednoznačně určuje:
 *
 * - soubor je jeden FIT soubor a jeho hlavička udává právě tuto velikost,
 * - první záznam je `file_id` typu aktivita se sériovým číslem hodinek a skutečným časem vytvoření.
 *
 * Aktivita se zapíše jednou a pak se nemění, takže stejné hodinky, stejná vteřina vytvoření, stejná velikost a stejných
 * prvních [PREFIX_BYTES] bajtů je tentýž soubor. Ostatní druhy (monitoring, spánek, metriky, nastavení) se mohou
 * doplňovat nebo přepisovat na místě, proto se vždy stáhnou celé a rozhodne až [FitContentKey].
 */
object FitHeadKey {
    const val PREFIX_BYTES = 512
    private const val PREFIX = "fith/"
    private const val FILE_ID_MESSAGE = 0
    private const val FIELD_TYPE = 0
    private const val FIELD_SERIAL = 3
    private const val FIELD_TIME_CREATED = 4
    private const val TYPE_ACTIVITY = 4L

    /** Menší hodnoty času jsou ve FIT „vteřiny od zapnutí“, ne datum. */
    private const val MIN_REAL_TIME = 0x1000_0000L
    private const val INVALID_U32 = 0xFFFF_FFFFL

    /** Kolik bajtů ze začátku souboru o velikosti [fileSize] klíč potřebuje. */
    fun prefixLength(fileSize: Long): Int = fileSize.coerceIn(0L, PREFIX_BYTES.toLong()).toInt()

    /**
     * @param head začátek souboru, aspoň [prefixLength] bajtů (může to být celý soubor).
     * @return klíč, nebo `null`, když začátek soubor jednoznačně neurčuje (pak rozhodne celý obsah).
     */
    fun of(fileSize: Long, head: ByteArray): String? {
        val n = prefixLength(fileSize)
        val identified = fileSize > PREFIX_BYTES && head.size >= n && isOneFitFile(fileSize, head) && isActivityOfKnownWatch(head, n)
        return if (identified) PREFIX + fileSize + "/" + sha256Hex(head, n) else null
    }

    private fun isOneFitFile(fileSize: Long, head: ByteArray): Boolean {
        val headerSize = FitIntegrity.headerSize(head, 0) ?: return false
        return headerSize + FitIntegrity.u32(head, FitIntegrity.DATA_SIZE_AT) + FitIntegrity.CRC_BYTES == fileSize
    }

    /** První dva záznamy: definice `file_id` a hned její data s typem aktivita, sériovým číslem a časem vytvoření. */
    private fun isActivityOfKnownWatch(head: ByteArray, limit: Int): Boolean = fileId(head, limit)?.type?.toLong() == TYPE_ACTIVITY

    /** Totožnost souboru, nebo `null`, když na jeho začátku úplná není (chybí sériové číslo nebo skutečný čas). */
    fun fileId(file: ByteArray, limit: Int = prefixLength(file.size.toLong())): WatchFileId? {
        if (FitIntegrity.headerSize(file, 0) == null) return null
        val fields = try {
            readFileId(LeReader(file, file[0].toInt() and 0xFF, limit))
        } catch (@Suppress("SwallowedException") truncated: GarminProtocolException) {
            null // záznam `file_id` se do začátku souboru nevešel: začátek soubor neurčuje
        }
        val serial = fields?.get(FIELD_SERIAL) ?: 0L
        val created = fields?.get(FIELD_TIME_CREATED) ?: INVALID_U32
        val type = fields?.get(FIELD_TYPE) ?: return null
        return WatchFileId(type.toInt(), serial, created).takeIf { serial != 0L && serial != INVALID_U32 && created in MIN_REAL_TIME until INVALID_U32 }
    }

    /** Pole `file_id` (číslo pole → hodnota) z prvních dvou záznamů, nebo `null`, když to `file_id` není. */
    private fun readFileId(r: LeReader): Map<Int, Long>? {
        val definition = r.u8()
        r.u8() // rezervováno
        val bigEndian = r.u8() == 1
        val message = r.bytes(2).let { unsigned(it, bigEndian) }.toInt()
        val fields = List(r.u8()) { Triple(r.u8(), r.u8(), r.u8()) }
        if ((definition and DEVELOPER_FIELDS) != 0) r.bytes(r.u8() * FIELD_DEFINITION_BYTES)
        val data = r.u8()
        val isFileId = (definition and HEADER_KIND_MASK) == DEFINITION && message == FILE_ID_MESSAGE &&
            (data and HEADER_KIND_MASK) == 0 && (data and LOCAL_TYPE_MASK) == (definition and LOCAL_TYPE_MASK)
        if (!isFileId) return null
        return fields.associate { (number, size, _) -> number to r.bytes(size).let { if (size <= Long.SIZE_BYTES / 2) unsigned(it, bigEndian) else -1L } }
    }

    private fun unsigned(bytes: ByteArray, bigEndian: Boolean): Long =
        (if (bigEndian) bytes.asList() else bytes.asList().asReversed()).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }

    private const val HEADER_KIND_MASK = 0xC0
    private const val DEFINITION = 0x40
    private const val DEVELOPER_FIELDS = 0x20
    private const val LOCAL_TYPE_MASK = 0x0F
    private const val FIELD_DEFINITION_BYTES = 3
}

/**
 * Kontrola, že bajty jsou celý FIT soubor (nebo řetěz několika za sebou): hlavička, délka a kontrolní součet na konci
 * každého. Jediná kontrola celého souboru, kterou stažení z hodinek má: bloky přenosu nesou jen průběžné CRC, které
 * při pokračování navazuje na semínko poslané telefonem, takže soubor složený ze začátku staré a zbytku nové verze
 * by jím prošel.
 */
object FitIntegrity {
    internal const val DATA_SIZE_AT = 4
    internal const val CRC_BYTES = 2
    private const val SIGNATURE_AT = 8
    private const val MIN_HEADER_BYTES = 12
    private const val FULL_HEADER_BYTES = 14
    private val SIGNATURE = ".FIT".toByteArray(Charsets.US_ASCII)

    fun isWhole(bytes: ByteArray): Boolean {
        var at = 0L
        while (at in 0 until bytes.size) at = segmentEnd(bytes, at.toInt()) ?: -1L
        return at == bytes.size.toLong() && bytes.isNotEmpty()
    }

    /** Velikost hlavičky FIT souboru, který začíná na [at], nebo `null`, když tam FIT soubor nezačíná. */
    internal fun headerSize(bytes: ByteArray, at: Int): Int? {
        if (bytes.size - at < MIN_HEADER_BYTES) return null
        val size = bytes[at].toInt() and 0xFF
        val signed = SIGNATURE.indices.all { bytes[at + SIGNATURE_AT + it] == SIGNATURE[it] }
        return size.takeIf { signed && (it == MIN_HEADER_BYTES || it == FULL_HEADER_BYTES) }
    }

    internal fun u32(bytes: ByteArray, at: Int): Long =
        (0 until Int.SIZE_BYTES).fold(0L) { acc, i -> acc or ((bytes[at + i].toLong() and 0xFF) shl (8 * i)) }

    /** Konec (první bajt za kontrolním součtem) jednoho FIT souboru začínajícího na [at]; `null` = není celý. */
    private fun segmentEnd(bytes: ByteArray, at: Int): Long? {
        val headerSize = headerSize(bytes, at) ?: return null
        val crcAt = at + headerSize + u32(bytes, at + DATA_SIZE_AT)
        return (crcAt + CRC_BYTES).takeIf { it <= bytes.size && GarminCrc.of(bytes, at, crcAt.toInt()) == storedCrc(bytes, crcAt.toInt()) }
    }

    private fun storedCrc(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
}

/** Zapíše do evidence obsah zpracovaného souboru: klíč celého obsahu a, když ho začátek určuje, i klíč začátku. */
fun SyncLedger.markContent(bytes: ByteArray, syncedAtMs: Long) {
    markSynced(FitContentKey.of(bytes), syncedAtMs)
    FitHeadKey.of(bytes.size.toLong(), bytes)?.let { markSynced(it, syncedAtMs) }
}
