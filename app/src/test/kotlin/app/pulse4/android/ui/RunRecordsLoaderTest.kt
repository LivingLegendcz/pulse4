package app.pulse4.android.ui

import app.pulse4.analytics.RunEffort
import app.pulse4.analytics.RunRecords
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer

class RunRecordsLoaderTest {
    private fun AppDatabase.save(id: String, distanceM: Double, timeS: Double, change: (Activity) -> Activity = { it }) {
        val a = change(Activity(id, Provider.GARMIN_PERSONAL, "me", id, Sport.RUNNING, 1_000, "Europe/Prague", totalTimeS = timeS, distanceM = distanceM))
        activities().upsert(a.toRow(Wire.json.encodeToString(Activity.serializer(), a)))
    }

    private fun AppDatabase.saveTrack(id: String, paces: List<Double>) {
        val points = paces.runningFold(0.0, Double::plus).mapIndexed { km, t -> TrackPoint((t * 1000).toLong(), distanceM = km * 1000.0) }
        activities().upsertTrack(TrackRow(id, Wire.json.encodeToString(ListSerializer(TrackPoint.serializer()), points)))
    }

    /** Všechno, co načtení postupně vydá: rekord na 1 km každého běhu. */
    private fun AppDatabase.load(settings: Settings, tracks: Set<String>): List<Map<String, Double>> = runBlocking {
        buildList {
            val rows = activities().allSummariesNow().filter { RunRecords.counts(Sport.valueOf(it.sport), it.garminType) }
            RunRecordsLoader.load(this@load, settings, rows, tracks) { runs -> add(runs.associate { r -> r.id to r.efforts.first { it.distanceM == 1000.0 }.let { if (it.average) -it.timeS else it.timeS } }) }
        }
    }

    @Test
    fun `segments are remembered and only a changed run is computed again`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        db.save("a", 3000.0, 900.0)
        db.save("walk", 3000.0, 900.0) { it.copy(sport = Sport.WALKING) }
        assertEquals(listOf(mapOf("a" to -300.0)), db.load(settings, emptySet()))

        // Trasa se dotáhla po otevření aktivity: průměr nahradí skutečný úsek. Druhý běh zůstává z paměti.
        db.save("b", 2000.0, 700.0)
        db.saveTrack("a", listOf(320.0, 260.0, 320.0))
        assertEquals(mapOf("a" to 260.0, "b" to -350.0), db.load(settings, setOf("a")).last())

        // Nezměněný běh se znovu nečte, ani když jeho trasa zmizí; nový se připojí k zapamatovaným.
        db.activities().deleteAllTracks()
        db.save("c", 1000.0, 200.0)
        assertEquals(listOf(mapOf("a" to 260.0, "b" to -350.0), mapOf("a" to 260.0, "b" to -350.0, "c" to -200.0)), db.load(Settings(db), setOf("a")))

        db.activities().delete("a")
        db.save("b", 1000.0, 360.0)
        assertEquals(mapOf("b" to -360.0, "c" to -200.0), db.load(settings, emptySet()).last())
        assertEquals(mapOf("b" to RunRecords.Measured(listOf(RunEffort(1000.0, 360.0, average = true))), "c" to RunRecords.Measured(listOf(RunEffort(1000.0, 200.0, average = true)))), RunRecordsLoader.remembered(settings))
    }

    @Test
    fun `run with a wrong distance stays out of the pace estimate`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        db.save("ok", 10_000.0, 3670.0)
        db.save("jump", 12_000.0, 3600.0) { it.copy(fastestSplit1kS = 267.0, fastestSplit5kS = 798.0) }
        runBlocking { RunRecordsLoader.load(db, settings, db.activities().allSummariesNow(), emptySet()) {} }
        val runs = RunRecordsLoader.remembered(settings)
        assertEquals(mapOf("ok" to 10_000.0, "jump" to null), db.activities().allSummariesNow().associate { it.id to it.toThresholdSession(runs[it.id]).distanceM })
    }
}
