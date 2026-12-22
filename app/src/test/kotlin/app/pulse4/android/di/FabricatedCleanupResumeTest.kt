package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sync.Wire
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer

/** G-07: jednorázový úklid aktivit naváže po přerušení, kde skončil, a vzdaný běh se nezapíše jako hotový. */
class FabricatedCleanupResumeTest {
    private val done = "migration.fabricated_activity_cleanup_v2"
    private val failures = "migration.fabricated_activity_cleanup_failures"

    private fun seedActivities(db: AppDatabase, n: Int) {
        val tracks = ListSerializer(TrackPoint.serializer())
        // Vloženo pozpátku: pořadí zpracování nesmí záviset na pořadí řádků v databázi.
        for (i in n downTo 1) {
            val act = Activity(
                id = "garmin-$i", provider = Provider.GARMIN_PERSONAL, accountId = "garmin-main", externalId = "$i",
                sport = Sport.RUNNING, startUtcMs = 1_700_000_000_000L + i * 100_000L, zoneId = "Europe/Prague",
                totalTimeS = 900.0, movingTimeS = 900.0, distanceM = 3_000.0,
            )
            db.activities().upsert(act.toRow(Wire.json.encodeToString(Activity.serializer(), act)))
            val track = listOf(TrackPoint(tMs = act.startUtcMs, lat = 1.0, lon = 2.0, cadence = 85, staminaPct = 80.0))
            db.activities().upsertTrack(TrackRow(act.id, Wire.json.encodeToString(tracks, track)))
        }
    }

    private fun withFitDir(block: (File) -> Unit) {
        val fitDir = File.createTempFile("cleanup-fit-", "").apply { delete(); mkdirs() }
        try {
            block(fitDir)
        } finally {
            fitDir.deleteRecursively()
        }
    }

    private fun stamina(db: AppDatabase, id: String): Double? =
        Wire.json.decodeFromString(ListSerializer(TrackPoint.serializer()), checkNotNull(db.activities().track(id)).json).first().staminaPct

    @Test
    fun `cleanup resumes after an interrupted run instead of starting over`(): Unit = withJdbcRoomDb { db ->
        seedActivities(db, 4)
        val settings = Settings(db)
        withFitDir { fitDir ->
            // Běh 1: proces skončí po dvou dávkách.
            runCatching {
                ServiceMigrations.migrateLegacyFabricatedActivities(
                    db = db, settings = settings, fitDir = fitDir, decryptFit = { it }, batchSize = 1,
                    onProgress = { processed, _ -> if (processed == 2) error("simulated process death") },
                )
            }
            assertNull(settings.getRaw(done))
            // Nový proces: nastavení se čtou z databáze.
            val afterRestart = Settings(db)
            val progress = mutableListOf<Pair<Int, Int>>()
            ServiceMigrations.migrateLegacyFabricatedActivities(
                db = db, settings = afterRestart, fitDir = fitDir, decryptFit = { it }, batchSize = 1,
                onProgress = { processed, total -> progress += processed to total },
            )
            assertEquals(listOf(3 to 4, 4 to 4), progress)
            assertEquals("1", afterRestart.getRaw(done))
            (1..4).forEach { assertNull(stamina(db, "garmin-$it"), "garmin-$it was cleaned") }
        }
    }

    @Test
    fun `a stopped job ends between batches keeps its progress and is not counted as a failure`(): Unit = withJdbcRoomDb { db ->
        seedActivities(db, 6)
        val settings = Settings(db)
        withFitDir { fitDir ->
            var batches = 0
            assertFailsWith<CancellationException> {
                ServiceMigrations.runFabricatedCleanupWithRetryCap(settings) {
                    ServiceMigrations.migrateLegacyFabricatedActivities(
                        db = db, settings = settings, fitDir = fitDir, decryptFit = { it }, batchSize = 2,
                        isActive = { batches < 2 }, onProgress = { _, _ -> batches++ },
                    )
                }
            }
            assertEquals(2, batches)
            assertNull(settings.getRaw(failures), "a stop by the system is not a failure")
            assertNull(settings.getRaw(done))

            // Kolikrát chce: zastavení se nikdy nezapočítá a úklid se nakonec dokončí.
            val progress = mutableListOf<Int>()
            assertTrue(
                ServiceMigrations.runFabricatedCleanupWithRetryCap(settings) {
                    ServiceMigrations.migrateLegacyFabricatedActivities(
                        db = db, settings = settings, fitDir = fitDir, decryptFit = { it }, batchSize = 2,
                        onProgress = { processed, _ -> progress += processed },
                    )
                },
            )
            assertEquals(listOf(6), progress)
            assertEquals("1", settings.getRaw(done))
        }
    }

    @Test
    fun `cleanup given up after repeated errors is recorded as abandoned and not as done`(): Unit = withJdbcRoomDb { db ->
        seedActivities(db, 3)
        val settings = Settings(db)
        withFitDir { fitDir ->
            fun failingRun() = ServiceMigrations.runFabricatedCleanupWithRetryCap(settings, maxFailures = 2) {
                ServiceMigrations.migrateLegacyFabricatedActivities(
                    db = db, settings = settings, fitDir = fitDir, decryptFit = { it }, batchSize = 1,
                    onProgress = { _, _ -> error("storage error") },
                )
            }
            assertFailsWith<IllegalStateException> { failingRun() }
            assertEquals("1", settings.getRaw(failures))
            assertFalse(failingRun())
            assertNull(settings.getRaw(done), "abandoned is not done")
            assertNotNull(settings.getRaw(ServiceMigrations.KEY_FABRICATED_CLEANUP_ABANDONED))
            // Další starty už nic nespouštějí.
            var ran = false
            assertFalse(ServiceMigrations.runFabricatedCleanupWithRetryCap(settings, maxFailures = 2) { ran = true })
            assertFalse(ran)
            // Obnova starší zálohy stav úklidu maže, aby proběhl znovu.
            assertTrue(ServiceMigrations.FABRICATED_CLEANUP_STATE_KEYS.contains(ServiceMigrations.KEY_FABRICATED_CLEANUP_ABANDONED))
        }
    }
}
