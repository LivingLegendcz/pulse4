package app.pulse4.garmin.ble

/**
 * Ověřený začátek přerušeného stažení: [bytes] od posunu 0 a průběžné CRC těchto bajtů.
 *
 * @param stalledResumes kolik pokusů o pokračování od tohoto místa skončilo bez jediného nového bloku.
 */
class PartialDownload(val fileSize: Long, val crc: Int, val bytes: ByteArray, val stalledResumes: Int = 0) {
    /**
     * Záznam bez dat: u tohoto souboru se už nepokračuje a nic se neukládá, stahuje se vždy celý. Vzniká, když
     * pokračování dalo soubor, který není celý FIT soubor (hodinky navázaly jinak, než čekáme, nebo se soubor změnil).
     */
    val resumeDisabled: Boolean get() = bytes.isEmpty()

    /** Stejný začátek po dalším pokusu o pokračování, který nepřinesl nic nového. */
    fun stalledAgain() = PartialDownload(fileSize, crc, bytes, stalledResumes + 1)

    companion object {
        fun noResume(fileSize: Long) = PartialDownload(fileSize, 0, ByteArray(0))
    }
}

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
