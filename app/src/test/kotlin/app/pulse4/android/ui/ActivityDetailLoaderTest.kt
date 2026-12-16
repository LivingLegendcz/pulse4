package app.pulse4.android.ui

import android.content.Context
import android.content.ContextWrapper
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Wire
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer

/** Detail aktivity přes skutečný `loadUnifiedActivity`: vlastní i sdílená aktivita. */
class ActivityDetailLoaderTest {
    private val start = 1_767_000_000_000L // 2025-12-29

    /** Rovný běh na sever, 1 Hz, se vzdáleností z hodinek. */
    private fun straightRun(durationS: Int, speedAt: (Int) -> Double, hrAt: (Int) -> Int?, eleAt: (Double) -> Double = { 250.0 }): List<TrackPoint> {
        var lat = 50.0
        var dist = 0.0
        return (0..durationS).map { s ->
            if (s > 0) {
                dist += speedAt(s)
                lat += speedAt(s) / 111_195.0
            }
            TrackPoint(tMs = start + s * 1000L, lat = lat, lon = 14.4, elevationM = eleAt(dist), heartRate = hrAt(s), speedMps = speedAt(s), distanceM = dist)
        }
    }

    private fun activity(track: List<TrackPoint>, sport: Sport = Sport.RUNNING, deviceGap: Double? = null) = Activity(
        id = "act-1", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, sport = sport,
        startUtcMs = start, zoneId = "Europe/Prague", totalTimeS = (track.last().tMs - start) / 1000.0,
        movingTimeS = (track.last().tMs - start) / 1000.0, distanceM = track.last().distanceM, ascentM = 0.0, avgHeartRate = 150,
        avgGradeAdjustedSpeedMps = deviceGap,
    )

    private fun locator(db: AppDatabase): ServiceLocator {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        return ServiceLocator(ctx, dbOverride = db)
    }

    /** Odesílatel (ActivityProjector) -> řádek v inboxu příjemce -> loadUnifiedActivity. */
    private fun receiveShared(track: List<TrackPoint>, fields: Set<Field>): LoadedActivityDetail = withJdbcRoomDb { db ->
        val act = activity(track)
        val grant = ShareGrant(
            id = "g1", ownerId = "owner", recipients = setOf("me"), fields = fields,
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
        )
        val proj = assertNotNull(ActivityProjector.project(grant, act, track, emptyList(), emptyList()))
        db.inbox().putObject(ReceivedRow("peerauthor", "activity", act.id, 1L, Wire.json.encodeToString(ActivityProjection.serializer(), proj)))
        assertNotNull(loadUnifiedActivity(locator(db), "shared:peerauthor:${act.id}"))
    }

    private fun loadOwn(act: Activity, track: List<TrackPoint>): LoadedActivityDetail = withJdbcRoomDb { db ->
        db.activities().upsert(act.toRow(Wire.json.encodeToString(Activity.serializer(), act)))
        db.activities().upsertTrack(TrackRow(act.id, Wire.json.encodeToString(ListSerializer(TrackPoint.serializer()), track)))
        assertNotNull(loadUnifiedActivity(locator(db), act.id))
    }

    @Test
    fun `shared run with a route shows the owner's best efforts and no invented timeline`() {
        // Rovnoměrných 10 km za 50:00. Dříve: 1 km za 11 s z vymyšlené sekundové osy trasy.
        val loaded = receiveShared(straightRun(3000, { 10_000.0 / 3000.0 }, { 150 }), setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE))
        val shown = loaded.bestEfforts.associate { it.label to it.timeS }
        assertEquals(300.0, assertNotNull(shown["1 km"]), 1.0)
        assertEquals(120.0, assertNotNull(shown["400 m"]), 1.0)
        assertEquals(3000.0, assertNotNull(shown["10 km"]), 3.0)
        assertTrue(loaded.track.isEmpty(), "route has no times, so no track points: ${loaded.track.take(3)}")
        assertTrue(assertNotNull(loaded.sharedProjection?.route).size > 100)
    }

    @Test
    fun `shared run without the summary shows no best efforts`() {
        val loaded = receiveShared(straightRun(3000, { 10_000.0 / 3000.0 }, { 150 }), setOf(Field.ACT_ROUTE))
        assertTrue(loaded.bestEfforts.isEmpty())
        assertNull(loaded.gapPaceSPerKm)
    }

    @Test
    fun `shared chart channels keep their own time`() {
        val track = straightRun(3000, { s -> if (s < 1500) 2.5 else 4.0 }, { s -> if (s < 1500) null else 140 + (s % 17) })
        val loaded = receiveShared(track, setOf(Field.ACT_SUMMARY, Field.ACT_CHARTS, Field.ACT_ROUTE))
        val wrong = loaded.track.filter { p -> p.speedMps?.let { abs(it - if (p.tMs < 1_500_000L) 2.5 else 4.0) > 0.01 } ?: false }
        assertTrue(wrong.isEmpty(), "${wrong.size}/${loaded.track.size} points carry a speed from another time")
        assertTrue(loaded.track.none { it.hasPosition })
        assertEquals(156, loaded.maxHeartRate)
    }

    @Test
    fun `bike ride gets no running pace model and no running best efforts`() {
        // Hodina na kole 30 km/h ve zvlněném terénu (±4 %).
        val track = straightRun(3600, { 8.3333 }, { 140 }) { d -> 300.0 + 12.0 * kotlin.math.sin(d / 400.0) }
        val loaded = loadOwn(activity(track, Sport.CYCLING), track)
        assertEquals(Sport.CYCLING, loaded.sport)
        assertNull(loaded.gapPaceSPerKm)
        assertTrue(loaded.bestEfforts.isEmpty())
    }

    @Test
    fun `own hill run gets the grade adjustment and garmin value wins when present`() {
        // 10 min do kopce +10 % rychlostí 3,0 m/s: 333 s/km skutečné tempo, 201 s/km po rovině.
        val track = straightRun(600, { 3.0 }, { 160 }) { d -> 300.0 + d * 0.10 }
        val own = loadOwn(activity(track), track)
        assertEquals(201.0, assertNotNull(own.gapPaceSPerKm), 2.0)
        assertFalse(own.gapFromDevice)
        assertTrue(own.bestEfforts.any { it.label == "1 km" })

        val garmin = loadOwn(activity(track, deviceGap = 4.5), track)
        assertEquals(1000.0 / 4.5, assertNotNull(garmin.gapPaceSPerKm), 1e-6)
        assertTrue(garmin.gapFromDevice)
    }
}
