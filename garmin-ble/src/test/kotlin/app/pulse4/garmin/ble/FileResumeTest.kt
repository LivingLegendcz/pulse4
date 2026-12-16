package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import app.pulse4.garmin.ble.sim.FakeGarminWatch.ResumeBehavior
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Přerušené stažení pokračuje od posledního ověřeného místa (dřív každý pokus začínal od nuly, takže soubor, který se
 * nestihl za jedno okno workeru, se nestáhl nikdy) a soubor, který už přišel kabelem, se vzduchem znovu nestahuje.
 */
class FileResumeTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val config = GfdiSessionConfig(clientId = 1, zone = zone)
    private val big = ByteArray(BIG_BYTES) { (it * 31 + 7).toByte() }
    private val bigFile = FakeGarminWatch.SimFile(128, 4, 1, FitFixtures.night, big)
    private val bigKey = DirectoryEntry(1, 128, 4, 1, 0, 0, BIG_BYTES.toLong(), FitFixtures.night).ledgerKey

    private class RawSink : GarminDataSink {
        val raw = ArrayList<ByteArray>()
        override suspend fun rawFile(entry: DirectoryEntry, bytes: ByteArray) { raw += bytes }
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun observations(items: List<MetricObservation>) = Unit
    }

    private fun watch(
        files: List<FakeGarminWatch.SimFile> = listOf(bigFile),
        resume: ResumeBehavior = ResumeBehavior.CONTINUE,
        disconnectAfter: Int? = null,
    ) = FakeGarminWatch(files, chunkSize = CHUNK, resumeBehavior = resume, disconnectAfterFileChunks = disconnectAfter)

    private suspend fun sync(w: FakeGarminWatch, ledger: SyncLedger, partials: PartialDownloadStore, sink: RawSink = RawSink()) =
        GarminDirectSync(w, config, ledger, sink, "acc", partials = partials).run()

    /** Synchronizace, kterou přeruší ztráta spojení po [CUT_AFTER] blocích velkého souboru. */
    private suspend fun interruptedSync(ledger: SyncLedger, partials: PartialDownloadStore) {
        val r = sync(watch(disconnectAfter = CUT_AFTER), ledger, partials)
        assertEquals(0, r.files.downloaded)
        assertEquals(1, r.files.failed.size)
        val saved = assertNotNull(partials.load(bigKey), "interrupted download is kept")
        assertEquals(CUT_AFTER * CHUNK, saved.bytes.size)
        assertEquals(BIG_BYTES.toLong(), saved.fileSize)
    }

    @Test
    fun interruptedDownloadContinuesFromTheLastVerifiedOffset() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        val w = watch()
        val sink = RawSink()
        val r = sync(w, ledger, partials, sink)
        assertEquals(1, r.files.downloaded)
        assertEquals(1, r.files.resumed)
        val request = w.downloadRequests.single { it.fileIndex == 1 }
        assertFalse(request.newTransfer)
        assertEquals((CUT_AFTER * CHUNK).toLong(), request.dataOffset)
        assertEquals(GarminCrc.of(big, 0, CUT_AFTER * CHUNK), request.crcSeed)
        assertEquals(BIG_BYTES - CUT_AFTER * CHUNK.toLong(), w.fileBytesSent, "only the rest travels again")
        assertContentEquals(big, sink.raw.single())
        assertTrue(partials.keys().isEmpty())
        assertTrue(ledger.isSynced(bigKey))
        assertEquals(emptyList(), w.violations)
    }

    @Test
    fun watchReportingOnlyTheRemainingSizeIsUnderstood() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        val sink = RawSink()
        val r = sync(watch(resume = ResumeBehavior.CONTINUE_REPORTING_REMAINING), ledger, partials, sink)
        assertEquals(1, r.files.downloaded)
        assertEquals(1, r.files.resumed)
        assertContentEquals(big, sink.raw.single())
    }

    @Test
    fun watchThatStartsAgainFromZeroStillDeliversTheWholeFile() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        val w = watch(resume = ResumeBehavior.RESTART_FROM_ZERO)
        val sink = RawSink()
        val r = sync(w, ledger, partials, sink)
        assertEquals(1, r.files.downloaded)
        assertEquals(0, r.files.resumed)
        assertEquals(BIG_BYTES.toLong(), w.fileBytesSent)
        assertContentEquals(big, sink.raw.single())
        assertTrue(partials.keys().isEmpty())
    }

    @Test
    fun refusedContinuationFallsBackToAFullDownloadInTheSameSync() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        val w = watch(resume = ResumeBehavior.REFUSE)
        val sink = RawSink()
        val r = sync(w, ledger, partials, sink)
        assertEquals(1, r.files.downloaded)
        assertTrue(r.files.failed.isEmpty())
        assertEquals(listOf(false, true), w.downloadRequests.filter { it.fileIndex == 1 }.map { it.newTransfer })
        assertContentEquals(big, sink.raw.single())
        assertTrue(partials.keys().isEmpty())
    }

    @Test
    fun storedStartWithAWrongChecksumIsDroppedAndTheFileDownloadedWhole() = runTest {
        val partials = InMemoryPartialDownloadStore()
        val start = big.copyOf(CUT_AFTER * CHUNK)
        partials.save(bigKey, PartialDownload(BIG_BYTES.toLong(), GarminCrc.of(start) xor 0x1234, start))

        val w = watch()
        val sink = RawSink()
        val r = sync(w, InMemorySyncLedger(), partials, sink)
        assertEquals(1, r.files.downloaded)
        assertEquals(listOf(false, true), w.downloadRequests.filter { it.fileIndex == 1 }.map { it.newTransfer })
        assertContentEquals(big, sink.raw.single())
    }

    @Test
    fun interruptedFileWaitsBehindNewFiles() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        val newer = FakeGarminWatch.SimFile(128, 32, 2, FitFixtures.night + 3600, FitFixtures.monitoring())
        val w = watch(files = listOf(bigFile, newer))
        val r = sync(w, ledger, partials)
        assertEquals(2, r.files.downloaded)
        assertEquals(listOf(2, 1), w.downloadRequests.map { it.fileIndex }.filter { it != 0 })
    }

    @Test
    fun keptStartOfAFileTheWatchNoLongerOffersIsDropped() = runTest {
        val partials = InMemoryPartialDownloadStore()
        partials.save("128/4/9/1/99999", PartialDownload(99_999, 0, ByteArray(FileSync.MIN_RESUME_BYTES)))
        sync(watch(), InMemorySyncLedger(), partials)
        assertTrue(partials.keys().isEmpty())
    }

    @Test
    fun fileAlreadyImportedByCableIsNotDownloadedAgainOverTheAir() = runTest {
        val ledger = InMemorySyncLedger()
        ledger.markSynced(FitContentKey.of(big.size.toLong(), big), 1L)

        val w = watch()
        val sink = RawSink()
        val r = sync(w, ledger, InMemoryPartialDownloadStore(), sink)
        assertEquals(0, r.files.downloaded)
        assertEquals(1, r.files.skippedSameContent)
        assertTrue(sink.raw.isEmpty())
        assertEquals(1, w.transfersAborted)
        assertTrue(w.fileBytesSent <= 2L * CHUNK, "stopped after the start of the file, sent ${w.fileBytesSent} B")
        assertTrue(ledger.isSynced(bigKey))

        val again = watch()
        sync(again, ledger, InMemoryPartialDownloadStore())
        assertEquals(listOf(0), again.downloadRequests.map { it.fileIndex }, "only the directory")
    }

    @Test
    fun smallFileWithKnownContentIsNotProcessedTwice() = runTest {
        val small = FitFixtures.hrv()
        val ledger = InMemorySyncLedger()
        ledger.markSynced(FitContentKey.of(small.size.toLong(), small), 1L)

        val sink = RawSink()
        val r = sync(watch(files = listOf(FakeGarminWatch.SimFile(128, 68, 2, FitFixtures.night, small))), ledger, InMemoryPartialDownloadStore(), sink)
        assertEquals(0, r.files.downloaded)
        assertEquals(1, r.files.skippedSameContent)
        assertTrue(sink.raw.isEmpty())
    }

    @Test
    fun downloadedFileRecordsItsContentKeyForTheCablePath() = runTest {
        val ledger = InMemorySyncLedger()
        sync(watch(), ledger, InMemoryPartialDownloadStore())
        assertTrue(ledger.isSynced(FitContentKey.of(big.size.toLong(), big)))
    }

    @Test
    fun contentKeyDependsOnSizeAndTheStartOfTheFileOnly() {
        val a = ByteArray(2_000) { it.toByte() }
        val sameStart = a.copyOf().also { it[1_999] = 99 }
        assertEquals(FitContentKey.of(2_000, a), FitContentKey.of(2_000, sameStart))
        assertEquals(FitContentKey.of(2_000, a), FitContentKey.of(2_000, a.copyOf(FitContentKey.PREFIX_BYTES)))
        assertFalse(FitContentKey.of(2_000, a) == FitContentKey.of(2_001, a))
        val otherStart = a.copyOf().also { it[10] = 99 }
        assertFalse(FitContentKey.of(2_000, a) == FitContentKey.of(2_000, otherStart))
    }

    private companion object {
        const val CHUNK = 500
        const val BIG_BYTES = 20_000
        const val CUT_AFTER = 12
    }
}
