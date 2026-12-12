package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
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
) {
    suspend fun run(options: FileSyncOptions = FileSyncOptions()): GarminDirectResult = coroutineScope {
        val session = GfdiSession(link, config, recorder, clock)
        session.start(this)
        try {
            val connected = session.connect()
            val origin = "${connected.device.deviceName.ifBlank { connected.device.deviceModel }} #${connected.device.unitId}"
            var obsCount = 0
            var activities = 0
            val unparsed = ArrayList<Pair<DirectoryEntry, String>>()
            val report = FileSync(session, clock).syncNewFiles(ledger, options) { file ->
                sink.rawFile(file.entry, file.bytes)
                when (val parsed = FitHealthImporter.parse(file.bytes)) {
                    is FitHealthResult.Invalid -> unparsed += file.entry to parsed.reason
                    is FitHealthResult.Ok -> {
                        if (parsed.health.info?.isActivity == true || file.entry.kind == FitFileTypes.Kind.ACTIVITY) {
                            sink.activityFit(file.entry, file.bytes)
                            activities++
                        }
                        val items = GarminDirectMapper.map(parsed.health, accountId, config.zone.id, origin)
                        if (items.isNotEmpty()) sink.observations(items)
                        obsCount += items.size
                        recorder.note("Soubor ${file.entry.fileIndex} (${file.entry.kind}, ${file.bytes.size} B): ${items.size} měření")
                    }
                }
            }
            GarminDirectResult(connected.device, report, obsCount, activities, unparsed, session.badFrames)
        } finally {
            session.stop()
        }
    }
}
