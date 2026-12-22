package app.pulse4.android.di

import app.pulse4.domain.PLog
import app.pulse4.domain.Sport
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.fit.FitSessionIndex
import app.pulse4.sync.Wire
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.Serializable

/**
 * Index začátků FIT souborů pro jednorázový úklid vymyšlených hodnot aktivit (G-07). Úklid páruje aktivity
 * z Garmin Connect (`garmin-…`) se zapečetěnými FIT soubory podle času začátku a sportu, a k tomu potřebuje znát
 * začátek každého souboru, na který se žádná aktivita neodkazuje.
 *
 * Dřív se index stavěl při každém běhu znovu a bez ohledu na zastavení úlohy: každý soubor se dešifroval (starší
 * soubory přes Keystore, se StrongBoxem až sekundy na soubor) a prošel. Na velké historii tak indexace snědla celé
 * okno úlohy, úklid nezpracoval ani jednu dávku a další běh začal indexovat znovu od prvního souboru, takže úklid
 * nikdy neskončil. Teď se index průběžně ukládá, zastavená úloha skončí mezi dvěma soubory a další běh čte jen
 * soubory, které ještě nezná.
 *
 * Index leží zapečetěný ve složce FIT souborů ([FILE_NAME] nekončí na `.fit.enc`, takže ho hledání souborů aktivit
 * nevidí): smazání zdravotních dat ho odstraní spolu se soubory, které popisuje. Název FIT souboru je hash jeho
 * obsahu, uložený záznam proto nemůže zastarat. Po dokončení úklidu se index smaže ([clear]).
 */
internal class FabricatedCleanupFitIndex private constructor(
    private val read: () -> ByteArray?,
    private val write: (ByteArray) -> Unit,
    private val delete: () -> Unit,
    private val saveEvery: Int,
) {
    @Serializable
    private data class Stored(val v: Int = FORMAT_VERSION, val files: Map<String, List<Session>> = emptyMap())

    @Serializable
    private data class Session(val startMs: Long, val sport: Sport)

    /**
     * Vrátí index souborů [files] (soubory, které nejde přečíst, v něm chybí). Soubory, které uložený index už zná,
     * se nečtou; nové přečte [readSessions] (`null` = čtení selhalo, zkusí se v dalším běhu znovu, prázdný seznam =
     * soubor bez relací, ten se už nečte). Před každým čtením se ptá [isActive]; zastavení ukončí indexaci výjimkou
     * [CancellationException] a co se stihlo, zůstane uložené.
     */
    fun build(
        files: List<File>,
        isActive: () -> Boolean,
        readSessions: (File) -> List<FitSessionIndex>?,
    ): Map<File, List<FitSessionIndex>> {
        val wanted = files.mapTo(HashSet()) { it.name }
        val known = load().filterKeys { it in wanted }.toMutableMap()
        var unsaved = 0
        try {
            for (f in files.filter { it.name !in known }) {
                if (!isActive()) throw CancellationException("Fabricated activity cleanup stopped while indexing FIT files")
                val sessions = readSessions(f) ?: continue
                known[f.name] = sessions
                unsaved++
                if (unsaved >= saveEvery) {
                    save(known)
                    unsaved = 0
                }
            }
        } finally {
            if (unsaved > 0) save(known)
        }
        return files.mapNotNull { f -> known[f.name]?.let { f to it } }.toMap()
    }

    /** Úklid skončil: index už není potřeba. */
    fun clear() {
        runCatchingCancellable { delete() }.onFailure { e -> PLog.w(TAG, e) { "Could not delete the FIT index" } }
    }

    private fun load(): Map<String, List<FitSessionIndex>> {
        val bytes = runCatchingCancellable { read() }.getOrElse { e ->
            // Nečitelný index (poškozený soubor, jiný klíč) se jen postaví znovu.
            PLog.w(TAG, e) { "Unreadable FIT index; rebuilding it" }
            null
        }
        val stored = bytes?.let { raw ->
            runCatchingCancellable { Wire.json.decodeFromString(Stored.serializer(), raw.decodeToString()) }.getOrNull()
        }
        return stored?.takeIf { it.v == FORMAT_VERSION }?.files
            ?.mapValues { (_, sessions) -> sessions.map { FitSessionIndex(sport = it.sport, startMs = it.startMs) } }
            .orEmpty()
    }

    /** Uložení je jen zkratka pro příští běh: když selže, úklid pokračuje a příští běh soubory přečte znovu. */
    private fun save(known: Map<String, List<FitSessionIndex>>) {
        val stored = Stored(files = known.mapValues { (_, sessions) -> sessions.map { Session(it.startMs, it.sport) } })
        runCatchingCancellable { write(Wire.json.encodeToString(Stored.serializer(), stored).encodeToByteArray()) }
            .onFailure { e -> PLog.w(TAG, e) { "Could not save the FIT index" } }
    }

    companion object {
        /** Název souboru indexu ve složce FIT souborů. */
        const val FILE_NAME = "fabricated-cleanup-index.enc"
        private const val TMP_SUFFIX = ".tmp"
        private const val FORMAT_VERSION = 1
        private const val SAVE_EVERY = 20
        private const val TAG = "ServiceMigrations"

        /** Index zapečetěný v [fitDir] funkcemi [seal] a [open] (v aplikaci `sl.sealedFiles`). */
        fun sealedIn(
            fitDir: File,
            seal: (ByteArray) -> ByteArray,
            open: (ByteArray) -> ByteArray,
            saveEvery: Int = SAVE_EVERY,
        ): FabricatedCleanupFitIndex {
            val file = File(fitDir, FILE_NAME)
            return FabricatedCleanupFitIndex(
                read = { if (file.isFile) open(file.readBytes()) else null },
                write = { bytes ->
                    val tmp = File(fitDir, FILE_NAME + TMP_SUFFIX)
                    tmp.writeBytes(seal(bytes))
                    check(tmp.renameTo(file)) { "Could not replace $FILE_NAME" }
                },
                delete = {
                    File(fitDir, FILE_NAME + TMP_SUFFIX).delete()
                    file.delete()
                },
                saveEvery = saveEvery.coerceAtLeast(1),
            )
        }

        /** Index jen v paměti: přerušený běh začne indexovat znovu (testy, které perzistenci nepotřebují). */
        fun inMemory(): FabricatedCleanupFitIndex {
            var bytes: ByteArray? = null
            return FabricatedCleanupFitIndex(read = { bytes }, write = { bytes = it }, delete = { bytes = null }, saveEvery = SAVE_EVERY)
        }
    }
}
