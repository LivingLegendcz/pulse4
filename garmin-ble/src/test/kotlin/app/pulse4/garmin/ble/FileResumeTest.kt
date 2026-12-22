package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import app.pulse4.garmin.ble.sim.FakeGarminWatch.ResumeBehavior
import com.garmin.fit.DateTime
import com.garmin.fit.File
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Manufacturer
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Přerušené stažení pokračuje od posledního ověřeného místa (dřív každý pokus začínal od nuly, takže soubor, který se
 * nestihl za jedno okno workeru, se nestáhl nikdy) a soubor, který už přišel kabelem, se vzduchem znovu nezpracuje.
 * Pokračování nesmí uškodit: vadný výsledek se zahodí, pokus bez dat se nezkouší donekonečna a o zpracování souboru
 * rozhoduje jen celý jeho obsah.
 */
class FileResumeTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val config = GfdiSessionConfig(clientId = 1, zone = zone)
    private val big = FitFixtures.envelope(ByteArray(BIG_BYTES - FitFixtures.ENVELOPE_BYTES) { (it * 31 + 7).toByte() })
    private val bigFile = FakeGarminWatch.SimFile(128, 4, 1, FitFixtures.night, big)

    /** Soubor, který hodinky mezitím přepsaly na místě: stejná velikost i záznam v adresáři, jiný obsah. */
    private val rewritten = FitFixtures.envelope(ByteArray(BIG_BYTES - FitFixtures.ENVELOPE_BYTES) { (it * 17 + 3).toByte() })
    private val rewrittenFile = bigFile.copy(bytes = rewritten)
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
    fun continuationThatDoesNotGiveAWholeFitFileIsThrownAwayAndTheFileDownloadedWhole() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        // The watch rewrote the file in place and continues from the offset on the phone's CRC seed without checking
        // it: every block passes the running CRC, yet the result is the start of the old file and the rest of the new.
        val w = watch(files = listOf(rewrittenFile), resume = ResumeBehavior.CONTINUE_TRUSTING_SEED)
        val sink = RawSink()
        val r = sync(w, ledger, partials, sink)
        assertEquals(listOf(false, true), w.downloadRequests.filter { it.fileIndex == 1 }.map { it.newTransfer })
        assertEquals(1, r.files.downloaded)
        assertEquals(0, r.files.resumed)
        assertContentEquals(rewritten, sink.raw.single(), "the file as the watch has it now, not a mix of two versions")
        assertTrue(partials.keys().isEmpty())
        assertEquals(emptyList(), w.violations)
    }

    @Test
    fun fileWhoseContinuationWentWrongIsNeverContinuedAgain() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)

        // The continuation gives a broken file; the download from the start that follows is cut as well.
        val continuedBlocks = (BIG_BYTES - CUT_AFTER * CHUNK) / CHUNK
        val cut = watch(files = listOf(rewrittenFile), resume = ResumeBehavior.CONTINUE_TRUSTING_SEED, disconnectAfter = continuedBlocks + CUT_AFTER)
        val first = sync(cut, ledger, partials)
        assertEquals(0, first.files.downloaded)
        assertTrue(assertNotNull(partials.load(bigKey)).resumeDisabled, "no start is kept for this file any more")

        val w = watch(files = listOf(rewrittenFile), resume = ResumeBehavior.CONTINUE_TRUSTING_SEED)
        val sink = RawSink()
        val r = sync(w, ledger, partials, sink)
        assertEquals(listOf(true), w.downloadRequests.filter { it.fileIndex == 1 }.map { it.newTransfer })
        assertEquals(1, r.files.downloaded)
        assertContentEquals(rewritten, sink.raw.single())
        assertTrue(partials.keys().isEmpty())
    }

    @Test
    fun continuationThatBringsNoDataIsGivenUpAfterTwoAttempts() = runTest {
        for (behavior in listOf(ResumeBehavior.ACCEPT_THEN_SILENT, ResumeBehavior.NO_ANSWER)) {
            val ledger = InMemorySyncLedger()
            val partials = InMemoryPartialDownloadStore()
            interruptedSync(ledger, partials)

            val first = sync(watch(resume = behavior), ledger, partials)
            assertEquals(1, first.files.failed.size, "$behavior")
            val kept = assertNotNull(partials.load(bigKey), "one silent attempt may be bad luck ($behavior)")
            assertEquals(1, kept.stalledResumes)
            assertEquals(CUT_AFTER * CHUNK, kept.bytes.size)

            sync(watch(resume = behavior), ledger, partials)
            assertTrue(partials.keys().isEmpty(), "after the second one the kept start is dropped ($behavior)")

            // Without the kept start the file is asked for from the beginning, which this watch serves.
            val w = watch(resume = behavior)
            val sink = RawSink()
            val r = sync(w, ledger, partials, sink)
            assertEquals(listOf(true), w.downloadRequests.filter { it.fileIndex == 1 }.map { it.newTransfer }, "$behavior")
            assertEquals(1, r.files.downloaded)
            assertContentEquals(big, sink.raw.single())
        }
    }

    @Test
    fun continuationThatMovedForwardStartsCountingAgain() = runTest {
        val ledger = InMemorySyncLedger()
        val partials = InMemoryPartialDownloadStore()
        interruptedSync(ledger, partials)
        sync(watch(resume = ResumeBehavior.ACCEPT_THEN_SILENT), ledger, partials)
        assertEquals(1, assertNotNull(partials.load(bigKey)).stalledResumes)

        // This time the watch continues and the connection drops a few blocks later.
        sync(watch(disconnectAfter = 4), ledger, partials)
        val kept = assertNotNull(partials.load(bigKey))
        assertEquals((CUT_AFTER + 4) * CHUNK, kept.bytes.size)
        assertEquals(0, kept.stalledResumes)
    }

    @Test
    fun activityAlreadyImportedByCableIsNotDownloadedAgainOverTheAir() = runTest {
        val activity = FitFixtures.activity(records = 1_500)
        assertTrue(activity.size > 10 * CHUNK, "the fixture is a large file (${activity.size} B)")
        val ledger = InMemorySyncLedger()
        ledger.markContent(activity, 1L)
        val file = FakeGarminWatch.SimFile(128, 4, 1, FitFixtures.night, activity)
        val key = DirectoryEntry(1, 128, 4, 1, 0, 0, activity.size.toLong(), FitFixtures.night).ledgerKey

        val w = watch(files = listOf(file))
        val sink = RawSink()
        val r = sync(w, ledger, InMemoryPartialDownloadStore(), sink)
        assertEquals(0, r.files.downloaded)
        assertEquals(1, r.files.skippedSameContent)
        assertTrue(sink.raw.isEmpty())
        assertEquals(1, w.transfersAborted)
        assertTrue(w.fileBytesSent <= 2L * CHUNK, "stopped after the start of the file, sent ${w.fileBytesSent} B")
        assertTrue(ledger.isSynced(key))

        val again = watch(files = listOf(file))
        sync(again, ledger, InMemoryPartialDownloadStore())
        assertEquals(listOf(0), again.downloadRequests.map { it.fileIndex }, "only the directory")
    }

    @Test
    fun differentFileOfTheSameSizeAndTheSameStartIsDownloadedAndProcessed() = runTest {
        // Two monitoring files of the same watch: same size, identical first kilobyte, different measurements later.
        val earlier = FitFixtures.envelope(ByteArray(6_000) { (it % 251).toByte() })
        val later = earlier.copyOf().also { it[5_000] = (it[5_000] + 1).toByte() }.let { FitFixtures.envelope(it.copyOfRange(FitFixtures.HEADER_BYTES, it.size - 2)) }
        assertEquals(earlier.size, later.size)
        assertContentEquals(earlier.copyOf(1_024), later.copyOf(1_024))
        val ledger = InMemorySyncLedger()
        ledger.markContent(earlier, 1L)

        val w = watch(files = listOf(FakeGarminWatch.SimFile(128, 32, 5, FitFixtures.night + 60, later)))
        val sink = RawSink()
        val r = sync(w, ledger, InMemoryPartialDownloadStore(), sink)
        assertEquals(1, r.files.downloaded, "a file that only starts like a known one is a new file")
        assertEquals(0, r.files.skippedSameContent)
        assertEquals(0, w.transfersAborted)
        assertContentEquals(later, sink.raw.single())
    }

    @Test
    fun smallFileWithKnownContentIsNotProcessedTwice() = runTest {
        val small = FitFixtures.hrv()
        val ledger = InMemorySyncLedger()
        ledger.markContent(small, 1L)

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
        assertTrue(ledger.isSynced(FitContentKey.of(big)))
    }

    @Test
    fun contentKeyCoversTheWholeFile() {
        val a = ByteArray(2_000) { it.toByte() }
        assertEquals(FitContentKey.of(a), FitContentKey.of(a.copyOf()))
        assertFalse(FitContentKey.of(a) == FitContentKey.of(a.copyOf().also { it[1_999] = 99 }), "a change in the last byte is another file")
        assertFalse(FitContentKey.of(a) == FitContentKey.of(a.copyOf().also { it[10] = 99 }))
        assertFalse(FitContentKey.of(a) == FitContentKey.of(a + 0))
    }

    @Test
    fun startOfAFileIdentifiesOnlyAnActivityWithTheWatchSerialAndCreationTime() {
        val activity = FitFixtures.activity(records = 200)
        val size = activity.size.toLong()
        val key = assertNotNull(FitHeadKey.of(size, activity))
        assertEquals(key, FitHeadKey.of(size, activity.copyOf(FitHeadKey.PREFIX_BYTES)), "the first 512 B are enough")
        fun keyOf(bytes: ByteArray) = FitHeadKey.of(bytes.size.toLong(), bytes)
        assertFalse(key == keyOf(FitFixtures.activity(t0 = FitFixtures.night, records = 200)), "another recording of the same length")

        fun fileId(type: File = File.ACTIVITY, serial: Long? = 3_456_789_012L, created: Long? = FitFixtures.night) = FileIdMesg().apply {
            this.type = type; manufacturer = Manufacturer.GARMIN; product = 3990
            if (serial != null) serialNumber = serial
            if (created != null) timeCreated = DateTime(created)
        }
        fun activityWith(fileId: FileIdMesg) = FitFixtures.activity(records = 200, fileId = fileId)
        assertNotNull(keyOf(activityWith(fileId())), "the control: a complete file_id")
        assertNull(keyOf(activityWith(fileId(serial = null))), "no serial number")
        assertNull(keyOf(activityWith(fileId(serial = 0L))), "an invalid serial number")
        assertNull(keyOf(activityWith(fileId(created = null))), "no creation time")
        assertNull(keyOf(activityWith(fileId(created = 5_000L))), "time since power-on, not a date")
        assertNull(keyOf(activityWith(fileId(type = File.MONITORING_B))), "a kind of file that keeps growing")
        assertNull(keyOf(FitFixtures.activity()), "a small file is cheap to download whole")
        assertNull(FitHeadKey.of(size + 1, activity), "the header gives another size than the directory")
        assertNull(keyOf(big), "not FIT messages at all")
        assertNull(keyOf(activity + activity), "two FIT files chained in one")
    }

    @Test
    fun wholeFitFileIsRecognisedByItsHeaderLengthAndChecksum() {
        val activity = FitFixtures.activity(records = 50)
        assertTrue(FitIntegrity.isWhole(activity), "a file written by the FIT SDK")
        assertTrue(FitIntegrity.isWhole(big))
        assertTrue(FitIntegrity.isWhole(activity + FitFixtures.monitoring()), "chained FIT files")
        assertFalse(FitIntegrity.isWhole(activity.copyOf(activity.size - 1)), "cut short")
        assertFalse(FitIntegrity.isWhole(activity + 0), "a byte too many")
        assertFalse(FitIntegrity.isWhole(activity.copyOf().also { it[activity.size / 2] = (it[activity.size / 2] + 1).toByte() }), "a changed byte")
        assertFalse(FitIntegrity.isWhole(big.copyOf(CUT_AFTER * CHUNK) + rewritten.copyOfRange(CUT_AFTER * CHUNK, BIG_BYTES)), "two versions glued together")
        assertFalse(FitIntegrity.isWhole(ByteArray(0)))
        assertFalse(FitIntegrity.isWhole(ByteArray(40) { 0xFF.toByte() }))
    }

    private companion object {
        const val CHUNK = 500
        const val BIG_BYTES = 20_000
        const val CUT_AFTER = 12
    }
}
