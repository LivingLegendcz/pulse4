package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.SleepContent
import java.util.Locale

/**
 * Čistá logika pro přímé čtení FIT souborů ze složek Garmin hodinek (USB-C MTP: `GARMIN/Activity`, `Monitor`,
 * `Sleep`, `HRVStatus`, `Metrics`, `Weight`). Sdílený parser i mapper s BLE cestou (`FitHealthImporter` + `GarminDirectMapper`).
 */
object GarminWatchFiles {
    /** Oficiální USB Vendor ID společnosti Garmin International, Inc. */
    const val GARMIN_USB_VENDOR_ID = 0x091E
    const val DEFAULT_MAX_FILE_BYTES = 16L shl 20
    const val DEFAULT_MAX_FILES = 500

    private val folderKinds: Map<String, FitFileTypes.Kind> = mapOf(
        "activity" to FitFileTypes.Kind.ACTIVITY,
        "monitor" to FitFileTypes.Kind.MONITORING,
        "sleep" to FitFileTypes.Kind.SLEEP,
        "hrvstatus" to FitFileTypes.Kind.HRV_STATUS,
        "metrics" to FitFileTypes.Kind.METRICS,
        "weight" to FitFileTypes.Kind.METRICS,
    )

    fun kindForFolder(folderName: String): FitFileTypes.Kind? = folderKinds[folderName.lowercase(Locale.ROOT)]

    fun isFitFileName(name: String): Boolean = name.lowercase(Locale.ROOT).endsWith(".fit")

    data class WatchFileRef(
        val folder: String,
        val fileName: String,
        val sizeBytes: Long,
        val modifiedMs: Long?,
        val kind: FitFileTypes.Kind,
    ) {
        val ledgerKey: String
            get() = "usb/${folder.lowercase(Locale.ROOT)}/${fileName.lowercase(Locale.ROOT)}/$sizeBytes/${modifiedMs ?: 0L}"
    }

    data class Selection(
        val toImport: List<WatchFileRef>,
        val skippedAlreadySynced: Int,
        val skippedFiltered: Int,
    )

    fun selectToSync(
        files: List<WatchFileRef>,
        ledger: SyncLedger,
        notBeforeMs: Long? = null,
        maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
        maxFiles: Int = DEFAULT_MAX_FILES,
    ): Selection {
        var already = 0
        var filtered = 0
        val todo = files.filter { f ->
            val ok = isFitFileName(f.fileName) &&
                f.sizeBytes in 1..maxFileBytes &&
                (notBeforeMs == null || (f.modifiedMs ?: Long.MAX_VALUE) >= notBeforeMs)
            when {
                !ok -> { filtered++; false }
                ledger.isSynced(f.ledgerKey) -> { already++; false }
                else -> true
            }
        }.sortedBy { it.modifiedMs ?: 0L }.take(maxFiles)
        return Selection(todo, already, filtered)
    }

    /** Obsah souborů vybraných k importu (v aplikaci MTP, v testech paměť). Volá se mimo hlavní vlákno. */
    fun interface FileReader {
        /** Celý soubor, nebo `null`, když se ho přečíst nepodařilo. */
        fun read(ref: WatchFileRef): ByteArray?
    }

    data class ImportReport(
        val imported: Int,
        val failed: Int,
        /** Soubory, jejichž obsah už přišel jinou cestou (BLE); znovu se nezpracovaly. */
        val sameContent: Int,
        val observations: Int,
        val activities: Int,
        val sleep: List<SleepContent>,
    )

    /**
     * Načte vybrané soubory a každý zpracuje [ingest]. Soubor, jehož obsah už přišel jinou cestou (BLE), se pozná podle
     * celého obsahu ([FitContentKey]; čtení kabelem je rychlé) a znovu se nezpracuje. Do evidence jde klíč cesty
     * i obsahu ([markContent]), takže ani BLE pak tentýž soubor znovu nezpracuje a aktivitu ani nestahuje.
     */
    suspend fun importSelected(
        files: List<WatchFileRef>,
        reader: FileReader,
        ledger: SyncLedger,
        nowMs: Long,
        ingest: suspend (WatchFileRef, ByteArray) -> IngestOutcome,
    ): ImportReport {
        var imported = 0
        var failed = 0
        var sameContent = 0
        var observations = 0
        var activities = 0
        val sleep = ArrayList<SleepContent>()
        for (ref in files) {
            val outcome = importOne(ref, reader, ledger, nowMs, ingest)
            when {
                outcome == null -> sameContent++
                outcome.error != null -> failed++
                else -> {
                    imported++
                    observations += outcome.observations
                    if (outcome.activity) activities++
                    sleep += outcome.sleep
                }
            }
        }
        return ImportReport(imported, failed, sameContent, observations, activities, sleep)
    }

    /** @return výsledek zpracování, nebo `null`, když tento obsah už je stažený. */
    private suspend fun importOne(
        ref: WatchFileRef,
        reader: FileReader,
        ledger: SyncLedger,
        nowMs: Long,
        ingest: suspend (WatchFileRef, ByteArray) -> IngestOutcome,
    ): IngestOutcome? {
        val bytes = reader.read(ref)?.takeIf { it.isNotEmpty() }
        return when {
            bytes == null -> IngestOutcome(0, activity = false, error = UNREADABLE)
            ledger.isSynced(FitContentKey.of(bytes)) -> {
                ledger.markSynced(ref.ledgerKey, nowMs)
                null
            }
            else -> ingest(ref, bytes).also { outcome ->
                if (outcome.error == null) {
                    ledger.markSynced(ref.ledgerKey, nowMs)
                    ledger.markContent(bytes, nowMs)
                }
            }
        }
    }

    private val UNREADABLE get() = tr("soubor se nepodařilo přečíst", "the file could not be read")

    data class IngestOutcome(
        val observations: Int,
        val activity: Boolean,
        val error: String? = null,
        /** Co soubor nesl o spánku; podle toho aplikace řekne, že hodinky fáze spánku neposílají. */
        val sleep: SleepContent = SleepContent.NONE,
    )

    /**
     * Zpracuje jeden FIT soubor ze složky hodinek stejným postupem jako BLE synchronizace.
     *
     * @param zoneId pásmo, ve kterém pulse4 dělí měření do dní.
     * @param watchZoneId pásmo, podle kterého běží hodinky (telefon); rozhoduje o dni kroků.
     */
    @Suppress("LongParameterList") // popis jednoho souboru a kam ho uložit
    suspend fun ingestFit(
        ref: WatchFileRef,
        bytes: ByteArray,
        accountId: String,
        zoneId: String,
        origin: String,
        sink: GarminDataSink,
        watchZoneId: String = zoneId,
    ): IngestOutcome {
        val syntheticEntry = DirectoryEntry(
            fileIndex = 0,
            dataType = FitFileTypes.FIT_DATA_TYPE,
            subType = 0,
            fileNumber = 0,
            specificFlags = 0,
            fileFlags = 0,
            fileSize = bytes.size.toLong(),
            garminDate = ref.modifiedMs?.let(GarminTime::fromEpochMs) ?: 0L,
        )
        sink.rawFile(syntheticEntry, bytes)
        return when (val parsed = FitHealthImporter.parse(bytes)) {
            is FitHealthResult.Invalid -> IngestOutcome(0, activity = false, error = parsed.reason)
            is FitHealthResult.Ok -> {
                val isAct = parsed.health.isWorkout || (ref.kind == FitFileTypes.Kind.ACTIVITY && parsed.health.snapshots.isEmpty())
                if (isAct) sink.activityFit(syntheticEntry, bytes)
                val items = GarminDirectMapper.map(parsed.health, accountId, zoneId, origin, watchZoneId)
                if (items.isNotEmpty()) sink.observations(items)
                IngestOutcome(items.size, activity = isAct, sleep = parsed.health.sleepContent)
            }
        }
    }
}
