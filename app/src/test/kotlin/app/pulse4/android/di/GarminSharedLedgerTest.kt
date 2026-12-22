package app.pulse4.android.di

import app.pulse4.garmin.ble.PartialDownload
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * BLE i USB-C zapisují do jedné evidence stažených souborů (dřív `synced.txt` a `usb-synced.txt` s jinými klíči)
 * a přerušená stažení se ukládají zapečetěná, aby příští synchronizace pokračovala od posledního ověřeného místa.
 */
class GarminSharedLedgerTest {
    private val root: File = Files.createTempDirectory("pulse4-garmin-ledger-").toFile()
    private val dir = File(root, "no_backup/garmin-ble").apply { mkdirs() }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun oldCableLedgerIsMergedIntoTheSharedOne() {
        File(dir, "synced.txt").writeText("128/4/1/1000/2048 5\n")
        File(dir, "usb-synced.txt").writeText("usb/activity/a.fit/2048/7 6\n")

        val ledger = GarminSyncLedger.forDir(dir)
        assertTrue(ledger.isSynced("128/4/1/1000/2048"))
        assertTrue(ledger.isSynced("usb/activity/a.fit/2048/7"))
        assertFalse(File(dir, "usb-synced.txt").exists())
        assertEquals(2, File(dir, GarminSyncLedger.FILE_NAME).readLines().count { it.isNotBlank() })
    }

    @Test
    fun bothPathsGetTheSameInstanceSoTheySeeEachOthersRecords() {
        val ble = GarminSyncLedger.forDir(dir)
        val usb = GarminSyncLedger.forDir(File(dir.path))
        assertSame(ble, usb)
        usb.markSynced("fitc/2048/abc", 9L)
        assertTrue(ble.isSynced("fitc/2048/abc"))
        assertEquals(listOf("fitc/2048/abc 9"), File(dir, GarminSyncLedger.FILE_NAME).readLines())
    }

    @Test
    fun ledgerRemovedFromOutsideIsReadAgain() {
        val ledger = GarminSyncLedger.forDir(dir)
        ledger.markSynced("128/4/1/1000/2048", 1L)
        File(dir, GarminSyncLedger.FILE_NAME).delete()
        assertFalse(ledger.isSynced("128/4/1/1000/2048"))
    }

    @Test
    fun partialDownloadSurvivesAsASealedFileAndIsListedWithoutOpeningIt() {
        var opened = 0
        val store = GarminPartialDownloads(File(dir, GarminPartialDownloads.DIR_NAME), ::xor, { opened++; xor(it) })
        val bytes = ByteArray(5_000) { it.toByte() }
        store.save("128/4/1/1000/20000", PartialDownload(20_000, 0x1234, bytes))

        assertEquals(setOf("128/4/1/1000/20000"), store.keys())
        assertEquals(0, opened)
        val sealed = File(dir, GarminPartialDownloads.DIR_NAME).listFiles().orEmpty().single()
        assertFalse(sealed.readBytes().toList().windowed(16).any { it == bytes.copyOf(16).toList() }, "stored sealed, not in plain text")

        val back = assertNotNull(store.load("128/4/1/1000/20000"))
        assertEquals(20_000, back.fileSize)
        assertEquals(0x1234, back.crc)
        assertContentEquals(bytes, back.bytes)
        store.clear("128/4/1/1000/20000")
        assertTrue(store.keys().isEmpty())
    }

    @Test
    fun storedStartRemembersFailedContinuationsAndAFileThatMustNotBeContinued() {
        val store = GarminPartialDownloads(File(dir, GarminPartialDownloads.DIR_NAME), ::xor, ::xor)
        store.save("128/4/1/1000/20000", PartialDownload(20_000, 7, ByteArray(5_000) { 1 }).stalledAgain())
        val stalled = assertNotNull(store.load("128/4/1/1000/20000"))
        assertEquals(1, stalled.stalledResumes)
        assertFalse(stalled.resumeDisabled)

        store.save("128/4/2/1000/30000", PartialDownload.noResume(30_000))
        val never = assertNotNull(store.load("128/4/2/1000/30000"))
        assertTrue(never.resumeDisabled)
        assertEquals(30_000, never.fileSize)
        assertEquals(setOf("128/4/1/1000/20000", "128/4/2/1000/30000"), store.keys())
    }

    @Test
    fun oldCableLedgerThatCannotBeReadDoesNotBreakTheSync() {
        File(dir, "synced.txt").writeText("128/4/1/1000/2048 5\n")
        // Not a file: reading it fails. The shared ledger must still answer and take new records.
        File(dir, "usb-synced.txt").mkdirs()

        val ledger = GarminSyncLedger.forDir(dir)
        assertTrue(ledger.isSynced("128/4/1/1000/2048"))
        assertFalse(ledger.isSynced("usb/activity/a.fit/2048/7"))
        ledger.markSynced("128/4/2/2000/100", 9L)
        assertTrue(ledger.isSynced("128/4/2/2000/100"))
        assertEquals(2, File(dir, GarminSyncLedger.FILE_NAME).readLines().count { it.isNotBlank() }, "nothing was added twice")
    }

    @Test
    fun unreadablePartialDownloadMeansStartingOver() {
        val store = GarminPartialDownloads(File(dir, GarminPartialDownloads.DIR_NAME), ::xor) { error("klíč souborů se změnil") }
        store.save("128/4/1/1000/20000", PartialDownload(20_000, 1, ByteArray(5_000)))
        assertNull(store.load("128/4/1/1000/20000"))
        assertTrue(store.keys().isEmpty(), "the unreadable record is removed")
    }

    @Test
    fun partialDownloadsAreErasedWithTheOtherHealthData() {
        val noBackup = File(root, "no_backup")
        val dirs = DataErasure.healthDataDirs(noBackup, File(root, "cache"))
        assertTrue(File(noBackup, "garmin-ble/" + GarminPartialDownloads.DIR_NAME) in dirs)
        assertFalse(File(noBackup, "garmin-ble") in dirs, "the ledger itself stays")
    }

    @Test
    fun fileNamesAreReversibleAndForeignFilesAreIgnored() {
        val key = "128/68/2/1097026400/812"
        assertEquals(key, GarminPartialDownloads.decodeName(GarminPartialDownloads.encodeName(key)))
        assertNull(GarminPartialDownloads.decodeName("xyz"))
        assertNull(GarminPartialDownloads.decodeName(""))
    }

    private fun xor(b: ByteArray) = ByteArray(b.size) { (b[it].toInt() xor 0x5A).toByte() }
}
