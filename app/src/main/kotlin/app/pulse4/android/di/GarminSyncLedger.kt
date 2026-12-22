package app.pulse4.android.di

import app.pulse4.domain.runCatchingLogged
import app.pulse4.garmin.ble.SyncLedger
import java.io.File

/**
 * Jedna evidence souborů stažených z Garmin hodinek pro BLE i USB-C (jeden klíč na řádek, bez migrace databáze).
 *
 * Dřív měla každá cesta vlastní soubor (`synced.txt`, `usb-synced.txt`) s jinými klíči, takže soubor stažený
 * kabelem se znovu stahoval vzduchem a naopak. Teď obě cesty zapisují do jednoho souboru i klíč obsahu
 * ([app.pulse4.garmin.ble.FitContentKey]) a jedna instance na složku a proces zajistí, že souběžná BLE a USB
 * synchronizace vidí zápisy té druhé hned. Starý soubor USB evidence se při prvním použití přidá do společného.
 *
 * Soubor změněný zvenku (smazaný při obnově) se pozná podle délky a načte znovu.
 *
 * Evidence je jen úspora práce, nikdy důvod, aby synchronizace spadla: nepovedené čtení znamená „nic stažené není“
 * (soubory se stáhnou a zpracují znovu, zpracování je opakovatelné) a nepovedený zápis jen to, že se soubor příště
 * stáhne ještě jednou.
 */
internal class GarminSyncLedger private constructor(private val file: File, private val legacy: File) : SyncLedger {
    private val keys = HashSet<String>()
    private var loadedLength = -1L
    private var legacyMerged = false

    @Synchronized
    override fun isSynced(key: String): Boolean {
        refresh()
        return key in keys
    }

    @Synchronized
    override fun markSynced(key: String, syncedAtMs: Long) {
        refresh()
        if (keys.add(key)) {
            runCatchingLogged(TAG, "write ledger") {
                file.parentFile?.mkdirs()
                file.appendText("$key $syncedAtMs\n")
            }
            loadedLength = if (file.exists()) file.length() else 0L
        }
    }

    private fun refresh() {
        if (!legacyMerged && legacy.exists()) mergeLegacy()
        val length = if (file.exists()) file.length() else 0L
        if (length == loadedLength) return
        keys.clear()
        runCatchingLogged(TAG, "read ledger") {
            if (file.exists()) file.forEachLine { line -> line.substringBefore(' ').takeIf { it.isNotBlank() }?.let(keys::add) }
        }
        loadedLength = length
    }

    /**
     * Nejvýš jednou za proces: kdyby se starý soubor nepodařilo smazat, přidával by se jinak do společného znovu při
     * každém dotazu a společný soubor by rostl bez konce.
     */
    private fun mergeLegacy() {
        legacyMerged = true
        runCatchingLogged(TAG, "merge old cable ledger") {
            val lines = legacy.readLines().filter { it.isNotBlank() }
            if (lines.isNotEmpty()) {
                file.parentFile?.mkdirs()
                file.appendText(lines.joinToString(separator = "\n", postfix = "\n"))
            }
            if (!legacy.delete()) legacy.writeText("")
        }
    }

    companion object {
        const val FILE_NAME = "synced.txt"
        private const val LEGACY_USB_FILE_NAME = "usb-synced.txt"
        private const val TAG = "GarminLedger"
        private val instances = HashMap<String, GarminSyncLedger>()

        /** Společná evidence ve složce [dir] (`noBackupFilesDir/garmin-ble`); pro jednu složku vždy tatáž instance. */
        @Synchronized
        fun forDir(dir: File): GarminSyncLedger = instances.getOrPut(dir.absolutePath) {
            GarminSyncLedger(File(dir, FILE_NAME), File(dir, LEGACY_USB_FILE_NAME))
        }
    }
}
