package app.pulse4.garmin.ble

import java.io.ByteArrayOutputStream

/** Evidence už stažených souborů (v aplikaci v DB, v testech v paměti). */
interface SyncLedger {
    fun isSynced(key: String): Boolean
    fun markSynced(key: String, syncedAtMs: Long)
}

class InMemorySyncLedger : SyncLedger {
    private val keys = HashMap<String, Long>()
    override fun isSynced(key: String) = key in keys
    override fun markSynced(key: String, syncedAtMs: Long) {
        keys[key] = syncedAtMs
    }
    val size: Int get() = keys.size
}

data class FileSyncOptions(
    /** Druhy souborů ke stažení. Výchozí: vše kromě konfigurace (obsah se pozná až při parsování). */
    val kinds: Set<FitFileTypes.Kind> = setOf(
        FitFileTypes.Kind.ACTIVITY,
        FitFileTypes.Kind.MONITORING,
        FitFileTypes.Kind.SLEEP,
        FitFileTypes.Kind.HRV_STATUS,
        FitFileTypes.Kind.METRICS,
        FitFileTypes.Kind.OTHER,
    ),
    /** Starší soubory se přeskočí (první synchronizace nemusí tahat celou paměť hodinek). */
    val notBeforeMs: Long? = null,
    val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    val maxFiles: Int = 500,
    /**
     * Po stažení označit soubor v hodinkách jako archivovaný. Vypnuto: pulse4 hodinky nemění a stažené soubory
     * eviduje sám. Zapnout až po ověření příznaku záznamem z hodinek.
     */
    val archiveAfterDownload: Boolean = false,
    val chunkTimeoutMs: Long = 20_000,
    val maxResends: Int = 3,
)

private const val DEFAULT_MAX_FILE_BYTES = 16L shl 20

data class DownloadedFile(val entry: DirectoryEntry, val bytes: ByteArray)

data class FileSyncReport(
    val directorySize: Int,
    val downloaded: Int,
    val skippedAlreadySynced: Int,
    val skippedFiltered: Int,
    val failed: List<Pair<DirectoryEntry, String>>,
)

/**
 * Přenos souborů přes GFDI: adresář (index 0), stažení po částech s průběžnou kontrolou CRC a potvrzováním,
 * evidence stažených souborů. Každá část se potvrdí s dalším očekávaným posunem; při nesouhlasu CRC nebo posunu
 * se požádá o opakování od posledního dobrého místa.
 */
class FileSync(private val session: GfdiSession, private val clock: () -> Long = System::currentTimeMillis) {

    suspend fun directory(): List<DirectoryEntry> = DirectoryEntry.parseAll(download(DIRECTORY_INDEX, MAX_DIRECTORY_BYTES))

    @Suppress("ThrowsCount") // každá chyba přenosu má vlastní srozumitelnou zprávu do diagnostiky
    suspend fun download(fileIndex: Int, maxBytes: Long, options: FileSyncOptions = FileSyncOptions()): ByteArray {
        session.send(DownloadRequest(fileIndex).toMessage())
        val resp = DownloadResponse.parse(session.expectResponse(GfdiId.DOWNLOAD_REQUEST))
        if (!resp.ok) throw GarminProtocolException("Hodinky odmítly stažení souboru $fileIndex (stav ${resp.status}/${resp.downloadStatus})")
        if (resp.fileSize > maxBytes) throw GarminProtocolException("Soubor $fileIndex je větší než limit (${resp.fileSize} B)")
        val out = ByteArrayOutputStream(resp.fileSize.toInt().coerceAtLeast(0))
        var crc = 0
        var resends = 0
        while (out.size() < resp.fileSize) {
            val msg = session.expect(options.chunkTimeoutMs) { it.id == GfdiId.FILE_TRANSFER_DATA }
            val part = FileTransferData.parse(msg)
            val expectedOffset = out.size().toLong()
            val newCrc = GarminCrc.update(crc, part.data)
            val fits = expectedOffset + part.data.size <= resp.fileSize
            if (part.offset != expectedOffset || newCrc != part.crc || !fits) {
                if (++resends > options.maxResends) {
                    session.send(FileTransferData.ack(expectedOffset, FileTransferData.TRANSFER_ABORT))
                    throw GarminProtocolException("Přenos souboru $fileIndex selhal na posunu $expectedOffset")
                }
                session.send(FileTransferData.ack(expectedOffset, FileTransferData.TRANSFER_RESEND))
                continue
            }
            out.write(part.data)
            crc = newCrc
            resends = 0
            session.send(FileTransferData.ack(out.size().toLong()))
        }
        return out.toByteArray()
    }

    /**
     * Stáhne nové soubory a každý předá [onFile]. Soubor se zapíše do evidence až po úspěšném zpracování, takže
     * pád aplikace uprostřed znamená jen opakované stažení, ne ztrátu dat.
     */
    suspend fun syncNewFiles(
        ledger: SyncLedger,
        options: FileSyncOptions = FileSyncOptions(),
        onFile: suspend (DownloadedFile) -> Unit,
    ): FileSyncReport {
        val dir = directory()
        var already = 0
        var filtered = 0
        val failed = ArrayList<Pair<DirectoryEntry, String>>()
        val todo = dir.filter { e ->
            val ok = e.isFit && e.kind in options.kinds && e.fileSize in 1..options.maxFileBytes &&
                (options.notBeforeMs == null || (e.dateEpochMs ?: Long.MAX_VALUE) >= options.notBeforeMs)
            when {
                !ok -> { filtered++; false }
                ledger.isSynced(e.ledgerKey) -> { already++; false }
                else -> true
            }
        }.sortedBy { it.garminDate }.take(options.maxFiles)
        var downloaded = 0
        for (e in todo) {
            try {
                val bytes = download(e.fileIndex, options.maxFileBytes, options)
                onFile(DownloadedFile(e, bytes))
                ledger.markSynced(e.ledgerKey, clock())
                downloaded++
                if (options.archiveAfterDownload) {
                    session.send(SetFileFlags(e.fileIndex, SetFileFlags.ARCHIVE).toMessage())
                    session.expectResponse(GfdiId.SET_FILE_FLAG)
                }
            } catch (ex: GarminProtocolException) {
                failed += e to (ex.message ?: "chyba protokolu")
            }
        }
        session.send(if (failed.isEmpty()) SystemEvent.SYNC_COMPLETE.toMessage() else SystemEvent.SYNC_FAIL.toMessage())
        return FileSyncReport(dir.size, downloaded, already, filtered, failed)
    }

    companion object {
        const val DIRECTORY_INDEX = 0
        const val MAX_DIRECTORY_BYTES = 1L * 1024 * 1024
    }
}
