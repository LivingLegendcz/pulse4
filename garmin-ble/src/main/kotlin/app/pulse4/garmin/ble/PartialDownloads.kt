package app.pulse4.garmin.ble

import java.security.MessageDigest

/** Ověřený začátek přerušeného stažení: [bytes] od posunu 0 a průběžné CRC těchto bajtů. */
class PartialDownload(val fileSize: Long, val crc: Int, val bytes: ByteArray)

/**
 * Rozpracovaná stažení z hodinek, podle klíče souboru ([DirectoryEntry.ledgerKey]). Přerušené stažení (konec okna
 * workeru, ztráta spojení) pak další synchronizace dokončí od posledního potvrzeného místa, místo aby velký soubor
 * pokaždé začínal od nuly a nikdy nedoběhl.
 *
 * Implementace nesmí vyhazovat výjimky: nečitelný záznam je „žádný záznam“ a nepovedený zápis jen znamená stažení
 * od začátku. V aplikaci jsou to zapečetěné soubory, protože obsah je zdravotní záznam.
 */
interface PartialDownloadStore {
    fun keys(): Set<String>
    fun load(key: String): PartialDownload?
    fun save(key: String, partial: PartialDownload)
    fun clear(key: String)

    companion object {
        /** Bez úložiště: každé stažení začíná od začátku (adresář, testy, nástroje). */
        val NONE: PartialDownloadStore = object : PartialDownloadStore {
            override fun keys(): Set<String> = emptySet()
            override fun load(key: String): PartialDownload? = null
            override fun save(key: String, partial: PartialDownload) = Unit
            override fun clear(key: String) = Unit
        }
    }
}

class InMemoryPartialDownloadStore : PartialDownloadStore {
    private val items = HashMap<String, PartialDownload>()
    override fun keys(): Set<String> = items.keys.toSet()
    override fun load(key: String): PartialDownload? = items[key]
    override fun save(key: String, partial: PartialDownload) {
        items[key] = partial
    }
    override fun clear(key: String) {
        items.remove(key)
    }
}

/**
 * Klíč obsahu souboru, stejný pro BLE i USB-C: velikost + SHA-256 prvních [PREFIX_BYTES] bajtů. Začátek FIT souboru
 * nese hlavičku a záznam `file_id` (typ, sériové číslo hodinek, čas vytvoření), takže stejný začátek při stejné
 * velikosti je tentýž soubor, ať přišel kabelem, nebo vzduchem. Klíče cest se liší (BLE: údaje z adresáře, USB:
 * složka a jméno), proto se soubor stažený jednou cestou dřív stahoval i druhou.
 */
object FitContentKey {
    const val PREFIX_BYTES = 512
    private const val PREFIX = "fitc/"
    private const val HASH_HEX_CHARS = 32

    /** Kolik bajtů ze začátku souboru o velikosti [fileSize] klíč potřebuje. */
    fun prefixLength(fileSize: Long): Int = fileSize.coerceIn(0L, PREFIX_BYTES.toLong()).toInt()

    /** @param head začátek souboru, aspoň [prefixLength] bajtů (může to být celý soubor). */
    fun of(fileSize: Long, head: ByteArray): String {
        val n = prefixLength(fileSize)
        require(head.size >= n) { "Klíč obsahu potřebuje $n B začátku souboru, je jen ${head.size} B" }
        val digest = MessageDigest.getInstance("SHA-256").apply { update(head, 0, n) }.digest()
        return PREFIX + fileSize + "/" + digest.joinToString("") { "%02x".format(it) }.take(HASH_HEX_CHARS)
    }
}
