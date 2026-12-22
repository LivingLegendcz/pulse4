package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.fit.FitSessionIndex
import app.pulse4.sync.Wire
import app.pulse4.ui.MaintenanceStatus
import java.io.File
import java.security.GeneralSecurityException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G-07: index FIT souborů pro úklid vymyšlených hodnot se ukládá průběžně. Dřív se při každém běhu stavěl znovu
 * a bez kontroly zastavení úlohy, takže na velké historii úklid nikdy nedošel k první dávce.
 */
class FabricatedCleanupFitIndexTest {
    private val done = "migration.fabricated_activity_cleanup_v2"
    private val failures = "migration.fabricated_activity_cleanup_failures"

    // Zapečetění v testu: značka na začátku, aby bylo vidět, že index na disk jde jen přes seal/open.
    private val sealMark: Byte = 0x50
    private val seal: (ByteArray) -> ByteArray = { byteArrayOf(sealMark) + it }
    private val open: (ByteArray) -> ByteArray = { require(it.first() == sealMark) { "not sealed" }; it.copyOfRange(1, it.size) }

    private fun seedGarminActivities(db: AppDatabase, n: Int) {
        for (i in 1..n) {
            val act = Activity(
                id = "garmin-$i", provider = Provider.GARMIN_PERSONAL, accountId = "garmin-main", externalId = "$i",
                sport = Sport.RUNNING, startUtcMs = 1_700_000_000_000L + i * 100_000L, zoneId = "Europe/Prague",
                totalTimeS = 900.0, movingTimeS = 900.0, distanceM = 3_000.0,
            )
            db.activities().upsert(act.toRow(Wire.json.encodeToString(Activity.serializer(), act)))
        }
    }

    /** FIT soubory bez odkazu z aktivit; obsah je jen jméno souboru (FIT parser v nich nenajde žádnou relaci). */
    private fun writeUnreferencedFitFiles(dir: File, n: Int): List<String> = (1..n).map { i ->
        val name = "%064x".format(i)
        File(dir, "$name.fit.enc").writeText(name)
        name
    }

    private fun withFitDir(block: (File) -> Unit) {
        val fitDir = File.createTempFile("cleanup-index-", "").apply { delete(); mkdirs() }
        try {
            block(fitDir)
        } finally {
            fitDir.deleteRecursively()
        }
    }

    private fun index(fitDir: File, saveEvery: Int = 20) = FabricatedCleanupFitIndex.sealedIn(fitDir, seal, open, saveEvery)

    @Test
    fun `indexing stopped by the system keeps its progress and the next run reads only the remaining files`(): Unit = withJdbcRoomDb { db ->
        seedGarminActivities(db, 2)
        val settings = Settings(db)
        withFitDir { fitDir ->
            writeUnreferencedFitFiles(fitDir, 10)
            val reads = mutableListOf<String>()
            val decrypt: (ByteArray) -> ByteArray = { bytes -> reads += bytes.decodeToString(); bytes }
            // Běh 1: systém úlohu zastaví po čtyřech přečtených souborech (uloženo po třech a zbytek při ukončení).
            assertFailsWith<CancellationException> {
                ServiceMigrations.runFabricatedCleanupWithRetryCap(settings) {
                    ServiceMigrations.migrateLegacyFabricatedActivities(
                        db = db, settings = settings, fitDir = fitDir, decryptFit = decrypt, batchSize = 1,
                        isActive = { reads.size < 4 }, fitIndex = index(fitDir, saveEvery = 3),
                    )
                }
            }
            assertEquals(4, reads.size)
            assertNull(settings.getRaw(failures), "a stop by the system is not a failure")
            assertTrue(File(fitDir, FabricatedCleanupFitIndex.FILE_NAME).isFile)

            // Běh 2 v novém procesu: soubory z běhu 1 se znovu nečtou a úklid doběhne.
            val firstRun = reads.toList()
            reads.clear()
            val afterRestart = Settings(db)
            ServiceMigrations.migrateLegacyFabricatedActivities(
                db = db, settings = afterRestart, fitDir = fitDir, decryptFit = decrypt, batchSize = 1, fitIndex = index(fitDir),
            )
            assertEquals(6, reads.size, "only the files not indexed before the stop are read: $reads")
            assertTrue(reads.none { it in firstRun })
            assertEquals("1", afterRestart.getRaw(done))
            assertFalse(File(fitDir, FabricatedCleanupFitIndex.FILE_NAME).exists(), "a finished cleanup deletes the index")
        }
    }

    @Test
    fun `a file that could not be decrypted is read again later and a file without sessions is not`(): Unit = withJdbcRoomDb { db ->
        seedGarminActivities(db, 1)
        val settings = Settings(db)
        withFitDir { fitDir ->
            val (locked, plain, third) = writeUnreferencedFitFiles(fitDir, 3)
            val reads = mutableListOf<String>()
            val decrypt: (ByteArray) -> ByteArray = { bytes ->
                val name = bytes.decodeToString()
                reads += name
                if (name == locked) throw GeneralSecurityException("key not available yet")
                bytes
            }
            assertFailsWith<CancellationException> {
                ServiceMigrations.migrateLegacyFabricatedActivities(
                    db = db, settings = settings, fitDir = fitDir, decryptFit = decrypt, isActive = { reads.size < 2 },
                    fitIndex = index(fitDir),
                )
            }
            assertEquals(listOf(locked, plain), reads)
            reads.clear()
            ServiceMigrations.migrateLegacyFabricatedActivities(
                db = db, settings = settings, fitDir = fitDir, decryptFit = decrypt, fitIndex = index(fitDir),
            )
            assertEquals(listOf(locked, third), reads)
        }
    }

    @Test
    fun `the stored index keeps start and sport, is sealed on disk and an unreadable index is rebuilt`() = withFitDir { fitDir ->
        val files = writeUnreferencedFitFiles(fitDir, 2).map { File(fitDir, "$it.fit.enc") }
        val sessions = listOf(FitSessionIndex(Sport.CYCLING, 1_700_000_000_000L), FitSessionIndex(Sport.RUNNING, 1_700_000_900_000L))
        index(fitDir).build(files, isActive = { true }) { sessions }
        val stored = File(fitDir, FabricatedCleanupFitIndex.FILE_NAME).readBytes()
        assertEquals(sealMark, stored.first())

        var reads = 0
        val again = index(fitDir).build(files, isActive = { true }) { reads++; emptyList() }
        assertEquals(0, reads)
        assertEquals(mapOf(files[0] to sessions, files[1] to sessions), again)

        File(fitDir, FabricatedCleanupFitIndex.FILE_NAME).writeBytes(byteArrayOf(1, 2, 3))
        val rebuilt = index(fitDir).build(files, isActive = { true }) { reads++; emptyList() }
        assertEquals(2, reads)
        assertEquals(mapOf(files[0] to emptyList<FitSessionIndex>(), files[1] to emptyList()), rebuilt)
    }

    @Test
    fun `the status report tells an abandoned cleanup from a finished one`() {
        fun status(vararg values: Pair<String, String>): MaintenanceStatus = MaintenanceReport.statuses(mapOf(*values)::get).single()
        assertEquals(MaintenanceStatus.State.PENDING, status().state)
        val abandoned = status(failures to "3", ServiceMigrations.KEY_FABRICATED_CLEANUP_ABANDONED to "garmin-12")
        assertEquals(MaintenanceStatus.State.ABANDONED, abandoned.state)
        assertEquals(3, abandoned.failures)
        assertEquals(MaintenanceStatus.State.DONE, status(failures to "1", done to "1").state)
        assertEquals(MaintenanceReport.FABRICATED_CLEANUP, abandoned.task)
    }
}
