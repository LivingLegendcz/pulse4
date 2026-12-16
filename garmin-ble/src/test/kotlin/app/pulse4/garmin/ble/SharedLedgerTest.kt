package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * USB-C a BLE sdílejí evidenci přes klíč obsahu: soubor stažený jednou cestou se druhou znovu nestahuje ani
 * nezpracovává. Dřív měla každá cesta vlastní evidenci s jinými klíči.
 */
class SharedLedgerTest {
    private val activity = FitFixtures.activity()
    private val ref = GarminWatchFiles.WatchFileRef("Activity", "2026-12-10-07-00-00.fit", activity.size.toLong(), 1_000L, FitFileTypes.Kind.ACTIVITY)

    private class MemoryReader(private val content: Map<String, ByteArray>, private val partialReads: Boolean = true) : GarminWatchFiles.FileReader {
        val fullReads = ArrayList<String>()
        override fun head(ref: GarminWatchFiles.WatchFileRef, length: Int): ByteArray? =
            if (partialReads) content[ref.fileName]?.copyOf(length) else null
        override fun read(ref: GarminWatchFiles.WatchFileRef): ByteArray? = content[ref.fileName]?.also { fullReads += ref.fileName }
    }

    private object NoSink : GarminDataSink {
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun observations(items: List<MetricObservation>) = Unit
    }

    private val ok = GarminWatchFiles.IngestOutcome(observations = 3, activity = true)

    @Test
    fun fileDownloadedOverTheAirIsSkippedByTheCableAfterReadingOnlyItsStart() = runTest {
        val ledger = InMemorySyncLedger()
        ledger.markSynced(FitContentKey.of(activity.size.toLong(), activity), 1L)
        val reader = MemoryReader(mapOf(ref.fileName to activity))

        val report = GarminWatchFiles.importSelected(listOf(ref), reader, ledger, nowMs = 5L) { _, _ -> error("must not be processed again") }
        assertEquals(1, report.sameContent)
        assertEquals(0, report.imported)
        assertTrue(reader.fullReads.isEmpty())
        assertTrue(ledger.isSynced(ref.ledgerKey), "next cable sync skips it by its own key")
    }

    @Test
    fun withoutPartialReadsTheWholeFileDecidesAndItIsNotProcessedTwice() = runTest {
        val ledger = InMemorySyncLedger()
        ledger.markSynced(FitContentKey.of(activity.size.toLong(), activity), 1L)
        val reader = MemoryReader(mapOf(ref.fileName to activity), partialReads = false)

        val report = GarminWatchFiles.importSelected(listOf(ref), reader, ledger, nowMs = 5L) { _, _ -> error("must not be processed again") }
        assertEquals(1, report.sameContent)
        assertEquals(listOf(ref.fileName), reader.fullReads)
    }

    @Test
    fun fileImportedByCableIsNotDownloadedAgainOverTheAir() = runTest {
        val ledger = InMemorySyncLedger()
        val report = GarminWatchFiles.importSelected(listOf(ref), MemoryReader(mapOf(ref.fileName to activity)), ledger, nowMs = 5L) { _, _ -> ok }
        assertEquals(1, report.imported)
        assertEquals(1, report.activities)

        val watch = FakeGarminWatch(listOf(FakeGarminWatch.SimFile(128, 4, 7, FitFixtures.night + 36_000, activity)), chunkSize = 200)
        val r = GarminDirectSync(watch, GfdiSessionConfig(clientId = 1, zone = ZoneId.of("Europe/Prague")), ledger, NoSink, "acc").run()
        assertEquals(0, r.files.downloaded)
        assertEquals(1, r.files.skippedSameContent)
        assertEquals(0, r.activities)
    }

    @Test
    fun failedProcessingLeavesTheFileForTheNextSync() = runTest {
        val ledger = InMemorySyncLedger()
        val report = GarminWatchFiles.importSelected(listOf(ref), MemoryReader(mapOf(ref.fileName to activity)), ledger, nowMs = 5L) { _, _ ->
            GarminWatchFiles.IngestOutcome(0, activity = false, error = "vadný soubor")
        }
        assertEquals(1, report.failed)
        assertFalse(ledger.isSynced(ref.ledgerKey))
        assertFalse(ledger.isSynced(FitContentKey.of(activity.size.toLong(), activity)))
    }

    @Test
    fun unreadableFileCountsAsFailed() = runTest {
        val report = GarminWatchFiles.importSelected(listOf(ref), MemoryReader(emptyMap()), InMemorySyncLedger(), nowMs = 5L) { _, _ -> ok }
        assertEquals(1, report.failed)
        assertEquals(0, report.imported)
    }
}
