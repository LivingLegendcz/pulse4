package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.SleepContent
import kotlinx.coroutines.coroutineScope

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
            val connected = session.connect()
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
                        if (parsed.health.info?.isActivity == true || file.entry.kind == FitFileTypes.Kind.ACTIVITY) {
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
            GarminDirectResult(
                connected.device, report, obsCount, activities, unparsed, session.badFrames,
                sleepFilesWithoutStages = sleepKinds.count { it == SleepContent.UNSTAGED },
                sleepFilesUnreadable = sleepKinds.count { it == SleepContent.NO_SLEEP_STAGES },
            )
        } finally {
            session.stop()
        }
    }
}
