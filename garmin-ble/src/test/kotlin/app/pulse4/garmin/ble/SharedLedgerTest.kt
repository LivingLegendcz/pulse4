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
 * USB-C a BLE sdílejí evidenci přes klíč obsahu: soubor stažený jednou cestou se druhou znovu nezpracuje a velká
 * aktivita se vzduchem ani nestahuje. Dřív měla každá cesta vlastní evidenci s jinými klíči. Soubor, který se známému
 * jen podobá (stejná velikost a začátek), je jiný soubor.
 */
class SharedLedgerTest {
    private val activity = FitFixtures.activity()
    private val ref = GarminWatchFiles.WatchFileRef("Activity", "2026-12-10-07-00-00.fit", activity.size.toLong(), 1_000L, FitFileTypes.Kind.ACTIVITY)

    private class MemoryReader(private val content: Map<String, ByteArray>) : GarminWatchFiles.FileReader {
        val fullReads = ArrayList<String>()
        override fun read(ref: GarminWatchFiles.WatchFileRef): ByteArray? = content[ref.fileName]?.also { fullReads += ref.fileName }
    }

    private object NoSink : GarminDataSink {
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun observations(items: List<MetricObservation>) = Unit
    }

    private val ok = GarminWatchFiles.IngestOutcome(observations = 3, activity = true)

    @Test
    fun fileDownloadedOverTheAirIsNotProcessedAgainByTheCable() = runTest {
        // What the BLE path writes after a download: the content of the whole file.
        val ledger = InMemorySyncLedger()
        ledger.markContent(activity, 1L)
        val reader = MemoryReader(mapOf(ref.fileName to activity))

        val report = GarminWatchFiles.importSelected(listOf(ref), reader, ledger, nowMs = 5L) { _, _ -> error("must not be processed again") }
        assertEquals(1, report.sameContent)
        assertEquals(0, report.imported)
        assertEquals(listOf(ref.fileName), reader.fullReads, "the whole content decides; reading by cable is fast")
        assertTrue(ledger.isSynced(ref.ledgerKey), "next cable sync skips it by its own key")
    }

    @Test
    fun differentFileOfTheSameSizeAndTheSameStartIsImportedToo() = runTest {
        // Same size and the same first kilobyte (header, file_id, device info), different measurements further on.
        val first = FitFixtures.envelope(ByteArray(4_000) { (it % 251).toByte() })
        val second = FitFixtures.envelope(ByteArray(4_000) { if (it == 3_000) 1 else (it % 251).toByte() })
        assertEquals(first.size, second.size)
        assertEquals(first.copyOf(1_024).toList(), second.copyOf(1_024).toList())
        val refs = listOf("a.fit" to first, "b.fit" to second).map { (name, bytes) ->
            GarminWatchFiles.WatchFileRef("Monitor", name, bytes.size.toLong(), 1_000L, FitFileTypes.Kind.MONITORING)
        }
        val ledger = InMemorySyncLedger()
        val processed = ArrayList<String>()

        val report = GarminWatchFiles.importSelected(refs, MemoryReader(mapOf("a.fit" to first, "b.fit" to second)), ledger, nowMs = 5L) { r, _ ->
            processed += r.fileName
            ok
        }
        assertEquals(listOf("a.fit", "b.fit"), processed, "the second file is not the first one")
        assertEquals(2, report.imported)
        assertEquals(0, report.sameContent)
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
    fun largeActivityImportedByCableStopsAfterItsStartOverTheAir() = runTest {
        val large = FitFixtures.activity(records = 1_000)
        val largeRef = ref.copy(sizeBytes = large.size.toLong())
        val ledger = InMemorySyncLedger()
        GarminWatchFiles.importSelected(listOf(largeRef), MemoryReader(mapOf(largeRef.fileName to large)), ledger, nowMs = 5L) { _, _ -> ok }

        val watch = FakeGarminWatch(listOf(FakeGarminWatch.SimFile(128, 4, 7, FitFixtures.night + 36_000, large)), chunkSize = 200)
        val r = GarminDirectSync(watch, GfdiSessionConfig(clientId = 1, zone = ZoneId.of("Europe/Prague")), ledger, NoSink, "acc").run()
        assertEquals(1, r.files.skippedSameContent)
        assertEquals(1, watch.transfersAborted)
        assertTrue(watch.fileBytesSent < large.size / 4, "only the start travelled: ${watch.fileBytesSent} of ${large.size} B")
    }

    @Test
    fun failedProcessingLeavesTheFileForTheNextSync() = runTest {
        val ledger = InMemorySyncLedger()
        val report = GarminWatchFiles.importSelected(listOf(ref), MemoryReader(mapOf(ref.fileName to activity)), ledger, nowMs = 5L) { _, _ ->
            GarminWatchFiles.IngestOutcome(0, activity = false, error = "vadný soubor")
        }
        assertEquals(1, report.failed)
        assertFalse(ledger.isSynced(ref.ledgerKey))
        assertFalse(ledger.isSynced(FitContentKey.of(activity)))
    }

    @Test
    fun unreadableFileCountsAsFailed() = runTest {
        val report = GarminWatchFiles.importSelected(listOf(ref), MemoryReader(emptyMap()), InMemorySyncLedger(), nowMs = 5L) { _, _ -> ok }
        assertEquals(1, report.failed)
        assertEquals(0, report.imported)
    }
}
