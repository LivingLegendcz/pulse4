package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.SleepContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/** Kam synchronizace ukládá výsledky. V aplikaci Room + šifrované FIT přílohy, v testech paměť. */
interface GarminDataSink {
    /** Surový soubor z hodinek (uložit šifrovaně kvůli opakovanému zpracování po opravě parseru). */
    suspend fun rawFile(entry: DirectoryEntry, bytes: ByteArray) {}

    /** FIT soubor s aktivitou: předá se stávajícímu importu aktivit. */
    suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray)

    suspend fun observations(items: List<MetricObservation>)
}

data class GarminDirectResult(
    val device: DeviceInformation,
    val files: FileSyncReport,
    val observations: Int,
    val activities: Int,
    val unparsedFiles: List<Pair<DirectoryEntry, String>>,
    val badFrames: Int,
    /** Soubory spánku bez fází, ze kterých se uložila jen odhadnutá délka spánku (hodinky fáze nepočítají). */
    val sleepFilesWithoutStages: Int = 0,
    /** Soubory spánku, ze kterých spánek určit nešel vůbec (žádná fáze spánku ani surové vzorky). */
    val sleepFilesUnreadable: Int = 0,
)

/** Přání zapsat [files] přes otevřené trvalé spojení; [done] řekne, jak to dopadlo. */
class UploadJob(private val files: List<WatchUpload>) {
    val done = CompletableDeferred<Unit>()

    internal suspend fun run(upload: FileUpload) {
        if (!done.isActive) return
        try {
            runCatchingCancellable { upload.send(files) }.onSuccess(done::complete).onFailure(done::completeExceptionally)
        } finally {
            // Jen když spojení skončilo uprostřed: na výsledek pořád někdo čeká.
            done.completeExceptionally(GarminProtocolException(tr("Spojení s hodinkami bylo ukončeno", "The connection to the watch ended")))
        }
    }
}

/**
 * Celá synchronizace jedním voláním: navázání relace, stažení nových souborů, rozpoznání obsahu a uložení.
 * Aktivity jdou do stávajícího importu FIT (stejné zpracování jako ruční import), zdravotní data přes
 * [GarminDirectMapper] na [MetricObservation].
 */
class GarminDirectSync(
    private val link: GattLink,
    private val config: GfdiSessionConfig,
    private val ledger: SyncLedger,
    private val sink: GarminDataSink,
    private val accountId: String,
    private val recorder: TrafficRecorder = TrafficRecorder.None,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Pásmo, ve kterém pulse4 dělí měření do dní (pásmo analýzy z nastavení). Hodinkám se neposílá: jejich čas se
     * řídí telefonem ([GfdiSessionConfig.watchZone]), a podle něj se také počítá den kroků.
     */
    private val dataZoneId: String = config.watchZone().id,
    /** Rozpracovaná stažení: přerušený soubor příště pokračuje od posledního ověřeného místa. */
    private val partials: PartialDownloadStore = PartialDownloadStore.NONE,
) {
    suspend fun run(options: FileSyncOptions = FileSyncOptions()): GarminDirectResult = coroutineScope {
        val session = GfdiSession(link, config, recorder, clock)
        session.start(this)
        try {
            download(session, session.connect(), options)
        } finally {
            session.stop()
        }
    }

    /**
     * Jednorázové spojení jen kvůli zápisu [files]; kanály se hned zavřou, aby nepřekážely Garmin Connect.
     * Soubory se připraví, až když hodinky odpoví: bez spojení se nic nikam nezapíše.
     */
    suspend fun upload(files: suspend () -> List<WatchUpload>): Unit = briefly(null) { session, connected ->
        FileUpload(session, connected.device.maxPacketSize).send(files())
    }

    /** Jednorázové spojení kvůli ovládání hodinek; trvá, dokud [work] běží a hodinky jsou v dosahu. */
    suspend fun <T> control(work: suspend (WatchControl) -> T): T = WatchControl(recorder).let { control ->
        briefly(control::onMessage) { session, connected -> control.serve(session, connected) { work(control) } }
    }

    /** Nemá na tomto páru relaci jiná aplikace? */
    suspend fun isFree(): Boolean = coroutineScope {
        val session = GfdiSession(link, config, recorder, clock)
        session.start(this)
        try {
            session.isFree()
        } finally {
            session.stop()
        }
    }

    /** Drží relaci jen kvůli hledání telefonu a ohlášení nových dat, soubory nechává být. Viz [PhoneStandIn]. */
    suspend fun standIn(onLinked: () -> Unit, onFindPhone: (Int?) -> Unit, onNews: () -> Unit): Unit = briefly({
        when {
            it.id == GfdiId.FIND_MY_PHONE_REQUEST -> onFindPhone(WatchServices.findSeconds(it))
            it.id == GfdiId.FIND_MY_PHONE_CANCEL -> onFindPhone(null)
            FileNews.announcedBy(it) -> onNews()
        }
    }) { session, _ ->
        onLinked()
        session.awaitEnd()
    }

    private suspend fun <T> briefly(onService: ((GfdiMessage) -> Unit)?, work: suspend (GfdiSession, GfdiConnected) -> T): T = coroutineScope {
        val session = GfdiSession(link, config, recorder, clock, onService)
        session.start(this)
        try {
            val connected = session.connect()
            try {
                work(session, connected)
            } finally {
                withContext(NonCancellable) { runCatchingCancellable { session.closeChannels() } }
            }
        } finally {
            session.stop()
        }
    }

    /**
     * Trvalé spojení: upozornění a hledání obstarává [services], soubory se stahují hned po spojení, na [syncNow]
     * a když hodinky ohlásí nová data. Nepovedené stažení spojení neukončí. Vrací se, až když spojení skončí.
     *
     * @param syncNow přání uživatele stáhnout data hned
     * @param uploads soubory k zápisu do hodinek; dostanou se na řadu mezi dvěma staženími
     * @param onLinked relace je navázaná
     * @param onSync výsledek každého stažení
     */
    suspend fun stay(
        services: WatchServices,
        options: suspend () -> FileSyncOptions,
        syncNow: ReceiveChannel<Unit>,
        uploads: ReceiveChannel<UploadJob>,
        onLinked: suspend (GfdiConnected) -> Unit,
        onSync: suspend (Result<GarminDirectResult>) -> Unit,
    ): Unit = coroutineScope {
        val announced = Channel<Unit>(Channel.CONFLATED)
        val session = GfdiSession(link, config, recorder, clock) { if (FileNews.announcedBy(it)) announced.trySend(Unit) else services.onMessage(it) }
        session.start(this)
        try {
            val connected = session.connect()
            onLinked(connected)
            val serving = launch { services.control.serve(session, connected) { services.run(session) } }
            val syncing = launch {
                val upload = FileUpload(session, connected.device.maxPacketSize)
                while (true) {
                    session.discardReceived { true }
                    announced.tryReceive() // ohlášená data stáhne právě tohle kolo
                    onSync(runCatchingCancellable { download(session, connected, options()) })
                    val gap = launch { delay(MIN_GAP_MS) }
                    var again = false
                    while (!again) {
                        // Hodinky hlásí data i po každém drobném zápisu; přání uživatele ale na odstup nečeká.
                        select<UploadJob?> {
                            syncNow.onReceive { again = true; null }
                            uploads.onReceive { it }
                            if (gap.isCompleted) announced.onReceive { again = true; null } else gap.onJoin { null }
                        }?.run(upload)
                    }
                    gap.cancel()
                }
            }
            session.awaitEnd()
            syncing.cancel()
            serving.cancel()
        } finally {
            session.stop()
        }
    }

    private suspend fun download(session: GfdiSession, connected: GfdiConnected, options: FileSyncOptions): GarminDirectResult {
        val origin = "${connected.device.deviceName.ifBlank { connected.device.deviceModel }} #${connected.device.unitId}"
        var obsCount = 0
        var activities = 0
        val sleepKinds = ArrayList<SleepContent>()
        val unparsed = ArrayList<Pair<DirectoryEntry, String>>()
        val report = FileSync(session, clock, partials).syncNewFiles(ledger, options) { file ->
            sink.rawFile(file.entry, file.bytes)
            when (val parsed = FitHealthImporter.parse(file.bytes)) {
                is FitHealthResult.Invalid -> unparsed += file.entry to parsed.reason
                is FitHealthResult.Ok -> {
                    if (parsed.health.isWorkout || (file.entry.kind == FitFileTypes.Kind.ACTIVITY && parsed.health.snapshots.isEmpty())) {
                        sink.activityFit(file.entry, file.bytes)
                        activities++
                    }
                    val items = GarminDirectMapper.map(parsed.health, accountId, dataZoneId, origin, watchZoneId = config.watchZone().id)
                    if (items.isNotEmpty()) sink.observations(items)
                    obsCount += items.size
                    sleepKinds += parsed.health.sleepContent
                    recorder.note("Soubor ${file.entry.fileIndex} (${file.entry.kind}, ${file.bytes.size} B): ${items.size} měření")
                }
            }
        }
        return GarminDirectResult(
            connected.device, report, obsCount, activities, unparsed, session.badFrames,
            sleepFilesWithoutStages = sleepKinds.count { it == SleepContent.UNSTAGED },
            sleepFilesUnreadable = sleepKinds.count { it == SleepContent.NO_SLEEP_STAGES },
        )
    }

    private companion object {
        const val MIN_GAP_MS = 5 * 60_000L
    }
}
