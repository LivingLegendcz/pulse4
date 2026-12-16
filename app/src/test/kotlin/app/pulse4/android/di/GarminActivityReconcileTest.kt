package app.pulse4.android.di

import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.ui.filterTopLevelActivities
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.fit.FitResult
import app.pulse4.fit.ParsedFit
import app.pulse4.sync.Wire
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D-05 a D-09: jedna aktivita z více zdrojů Garminu, úpravy a smazání v Garmin Connect. */
class GarminActivityReconcileTest {
    private class InMemoryActivityStore : ActivityImportStore {
        val activities = LinkedHashMap<String, ActivityRow>()
        val tracks = LinkedHashMap<String, TrackRow>()
        override fun allIds(): List<String> = activities.keys.toList()
        override fun get(id: String): ActivityRow? = activities[id]
        override fun track(id: String): TrackRow? = tracks[id]
        override fun upsert(row: ActivityRow) { activities[row.id] = row }
        override fun upsertTrack(row: TrackRow) { tracks[row.activityId] = row }
        override fun inTransaction(block: () -> Unit) = block()
        override fun delete(id: String) {
            activities.remove(id)
            tracks.remove(id)
        }
    }

    private val day = 86_400_000L
    private val startMs = Instant.parse("2026-08-15T07:00:00Z").toEpochMilli()
    private val nowMs = startMs + day

    private fun summary(r: ActivityRow) = ActivitySummaryRow(
        id = r.id, startUtcMs = r.startUtcMs, sport = r.sport, title = r.title, distanceM = r.distanceM,
        movingTimeS = r.movingTimeS, ascentM = r.ascentM, avgHeartRate = r.avgHeartRate, maxHeartRate = r.maxHeartRate,
        caloriesKcal = r.caloriesKcal, aerobicTe = r.aerobicTe, anaerobicTe = r.anaerobicTe, trainingLoad = r.trainingLoad,
        avgPowerW = r.avgPowerW, avgCadence = r.avgCadence, zoneId = r.zoneId,
    )

    private fun gmt(ms: Long) = Instant.ofEpochMilli(ms).toString().replace('T', ' ').removeSuffix("Z")

    private fun cloud(id: Long, name: String = "Ranní běh", typeKey: String = "running", distanceM: Double = 10_000.0, start: Long = startMs): JsonObject =
        Json.parseToJsonElement(
            """
            {"activityId": $id, "activityName": "$name", "startTimeGMT": "${gmt(start)}",
             "activityType": {"typeKey": "$typeKey"}, "distance": $distanceM, "duration": 3000.0, "movingDuration": 2950.0,
             "averageHR": 150.0, "maxHR": 171.0, "calories": 650.0}
            """.trimIndent(),
        ).jsonObject

    private fun sync(store: InMemoryActivityStore, items: List<JsonObject>, initial: Boolean = false, completeFromMs: Long? = null, now: Long = nowMs) =
        ImportService.syncGarminActivityElements(
            allActivityElements = items, isInitialSync = initial, nowMs = now, store = store, accountId = "acc-1",
            zoneId = "Europe/Prague", downloadFit = { null }, fetchDetailsJson = { "" }, completeWindowFromMs = completeFromMs,
        )

    private fun watchRun(start: Long = startMs) = ParsedFit(
        sport = Sport.RUNNING, startMs = start, totalTimeS = 3000.0, movingTimeS = 2950.0, distanceM = 10_000.0,
        ascentM = 80.0, avgHeartRate = 150, maxHeartRate = 171,
        points = listOf(TrackPoint(tMs = start, lat = 50.08, lon = 14.42)), laps = emptyList(), caloriesKcal = 650.0,
    )

    private fun importFromWatch(store: InMemoryActivityStore, fit: ParsedFit, hash: String = "0a1b2c", provider: Provider = Provider.GARMIN_DIRECT) =
        ImportService.importParsedFitSessions(
            parsed = FitResult.Ok(parsed = fit), hash = hash, nowMs = nowMs, garminObj = null, targetId = null, store = store,
            accountId = "acc-1", zoneId = "Europe/Prague", sourceProvider = provider,
        )

    private fun act(store: InMemoryActivityStore, id: String) =
        Wire.json.decodeFromString(Activity.serializer(), store.activities.getValue(id).json)

    // ---------- D-05 ----------

    @Test
    fun workout_read_from_the_watch_joins_its_cloud_copy_instead_of_becoming_a_second_activity() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)

        val result = importFromWatch(store, watchRun(startMs + 1_000))

        assertEquals(setOf("garmin-777001"), store.activities.keys)
        assertEquals(FitImportResult.Imported("garmin-777001"), result)
        assertNotNull(store.tracks["garmin-777001"], "the watch file supplies the track of the cloud activity")
        assertEquals(1, filterTopLevelActivities(store.activities.values.map(::summary)).count())
    }

    @Test
    fun workout_read_from_the_watch_without_a_cloud_copy_is_a_garmin_direct_activity() {
        val store = InMemoryActivityStore()
        importFromWatch(store, watchRun())
        assertEquals(Provider.GARMIN_DIRECT, act(store, "fit-0a1b2c").provider)
    }

    @Test
    fun a_manually_picked_fit_file_stays_a_manual_import() {
        val store = InMemoryActivityStore()
        importFromWatch(store, watchRun(), provider = Provider.MANUAL)
        assertEquals(Provider.MANUAL, act(store, "fit-0a1b2c").provider)
    }

    @Test
    fun cloud_copy_arriving_after_the_watch_file_takes_over_the_record_and_keeps_its_track() {
        val store = InMemoryActivityStore()
        importFromWatch(store, watchRun())
        assertEquals(setOf("fit-0a1b2c"), store.activities.keys)

        sync(store, listOf(cloud(777001, name = "Ranní běh u řeky").let { JsonObject(it + ("startTimeGMT" to Json.parseToJsonElement("\"${gmt(startMs + 2_000)}\""))) }))

        assertEquals(setOf("garmin-777001"), store.activities.keys)
        val merged = act(store, "garmin-777001")
        assertEquals(Provider.GARMIN_PERSONAL, merged.provider)
        assertEquals("Ranní běh u řeky", merged.title)
        assertEquals(80.0, merged.ascentM, "values only the watch file had are kept")
        assertEquals(setOf("garmin-777001"), store.tracks.keys)
    }

    @Test
    fun workouts_starting_more_than_two_seconds_apart_stay_separate() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)
        importFromWatch(store, watchRun(startMs + 3_000))
        assertEquals(setOf("garmin-777001", "fit-0a1b2c"), store.activities.keys)
    }

    @Test
    fun older_watch_imports_stored_as_manual_are_relabelled_by_their_file_hash() {
        val store = InMemoryActivityStore()
        importFromWatch(store, watchRun(), hash = "aaa", provider = Provider.MANUAL)
        importFromWatch(store, watchRun(startMs + day), hash = "bbb", provider = Provider.MANUAL)

        assertEquals(1, GarminActivityReconcile.relabelWatchImports(store, listOf("aaa", "zzz")))

        assertEquals(Provider.GARMIN_DIRECT, act(store, "fit-aaa").provider)
        assertEquals(Provider.MANUAL, act(store, "fit-bbb").provider, "a file the user picked by hand is not touched")
    }

    // ---------- D-09 ----------

    @Test
    fun activity_edited_in_garmin_connect_is_refreshed_by_the_next_sync() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)
        assertEquals(10_000.0, store.activities.getValue("garmin-777001").distanceM)

        sync(store, listOf(cloud(777001, name = "Túra s kočárkem", typeKey = "hiking", distanceM = 9_400.0)))

        val row = store.activities.getValue("garmin-777001")
        assertEquals(9_400.0, row.distanceM)
        assertEquals("Túra s kočárkem", row.title)
        assertEquals(Sport.HIKING.name, row.sport)
    }

    @Test
    fun refresh_keeps_what_the_list_does_not_carry() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)
        val withNotes = act(store, "garmin-777001").copy(notes = "bolelo koleno", tags = setOf("závod"), perceivedEffort = 7, ascentM = 80.0)
        store.upsert(app.pulse4.android.data.ActivityRow(
            id = withNotes.id, startUtcMs = withNotes.startUtcMs, sport = withNotes.sport.name,
            json = Wire.json.encodeToString(Activity.serializer(), withNotes), title = withNotes.title, distanceM = withNotes.distanceM,
        ))

        sync(store, listOf(cloud(777001, name = "Závod", typeKey = "unknown_new_type", distanceM = 10_050.0)))

        val after = act(store, "garmin-777001")
        assertEquals("Závod", after.title)
        assertEquals(10_050.0, after.distanceM)
        assertEquals("bolelo koleno", after.notes)
        assertEquals(setOf("závod"), after.tags)
        assertEquals(7, after.perceivedEffort)
        assertEquals(80.0, after.ascentM)
        assertEquals(Sport.RUNNING, after.sport, "an unknown cloud type does not erase the known sport")
    }

    @Test
    fun unchanged_activity_is_not_rewritten() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)
        val before = store.activities.getValue("garmin-777001")
        val fresh = act(store, "garmin-777001")
        assertNull(GarminActivityReconcile.refreshed(before, fresh))
    }

    @Test
    fun activity_deleted_in_garmin_connect_disappears_with_its_track_when_the_window_was_read_completely() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(1), cloud(2, start = startMs - day), cloud(3, start = startMs - 2 * day)), initial = true)
        store.upsertTrack(TrackRow("garmin-2", "[]"))

        sync(store, listOf(cloud(1), cloud(3, start = startMs - 2 * day)), completeFromMs = nowMs - GarminActivityReconcile.WINDOW_MS)

        assertEquals(setOf("garmin-1", "garmin-3"), store.activities.keys)
        assertTrue(store.tracks.isEmpty())
    }

    @Test
    fun a_partially_read_list_never_deletes_anything() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(1), cloud(2, start = startMs - day)), initial = true)
        sync(store, listOf(cloud(1)), completeFromMs = null)
        assertEquals(setOf("garmin-1", "garmin-2"), store.activities.keys)
    }

    @Test
    fun activities_outside_the_window_and_from_other_sources_are_never_deleted() {
        val store = InMemoryActivityStore()
        val old = startMs - 40 * day
        sync(store, listOf(cloud(1), cloud(2, start = old)), initial = true)
        importFromWatch(store, watchRun(startMs - 5 * day), hash = "watch")
        importFromWatch(store, watchRun(startMs - 6 * day), hash = "manual", provider = Provider.MANUAL)

        sync(store, listOf(cloud(1)), completeFromMs = nowMs - GarminActivityReconcile.WINDOW_MS)

        assertEquals(setOf("garmin-1", "garmin-2", "fit-watch", "fit-manual"), store.activities.keys)
    }

    @Test
    fun a_list_that_knows_none_of_the_local_activities_is_treated_as_another_account_and_deletes_nothing() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(1), cloud(2, start = startMs - day), cloud(3, start = startMs - 2 * day)), initial = true)

        sync(store, listOf(cloud(900, start = startMs - 3 * day)), completeFromMs = nowMs - GarminActivityReconcile.WINDOW_MS)

        assertTrue(store.activities.keys.containsAll(setOf("garmin-1", "garmin-2", "garmin-3")))
    }

    @Test
    fun deleting_a_multisport_activity_removes_its_legs() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(1), cloud(2, start = startMs - day)), initial = true)
        val parent = store.activities.getValue("garmin-2")
        store.upsert(parent.copy(id = "garmin-2-s1"))
        store.upsert(parent.copy(id = "garmin-2-s2"))
        store.upsertTrack(TrackRow("garmin-2-s1", "[]"))

        sync(store, listOf(cloud(1)), completeFromMs = nowMs - GarminActivityReconcile.WINDOW_MS)

        assertEquals(setOf("garmin-1"), store.activities.keys)
        assertTrue(store.tracks.isEmpty())
    }

    @Test
    fun reading_stops_once_a_page_reaches_past_the_thirty_day_window() {
        val inside = listOf(cloud(1), cloud(2, start = nowMs - 29 * day))
        assertTrue(!GarminActivityReconcile.pageReachesBeyondWindow(inside, nowMs))
        assertTrue(GarminActivityReconcile.pageReachesBeyondWindow(inside + cloud(3, start = nowMs - 31 * day), nowMs))
    }

    // ---------- F-12 ----------

    @Test
    fun rowing_paddling_and_yoga_are_other_activities_not_swimming_or_strength() {
        for (key in listOf("rowing_v2", "indoor_rowing", "kayaking_v2", "stand_up_paddleboarding_v2", "yoga", "breathwork", "mobility", "elliptical")) {
            assertEquals(Sport.OTHER, GarminActivityTypes.sportOf(key, null), key)
        }
        assertEquals(Sport.SWIMMING, GarminActivityTypes.sportOf("lap_swimming", null))
        assertEquals(Sport.STRENGTH, GarminActivityTypes.sportOf("strength_training", null))
        assertEquals(Sport.RUNNING, GarminActivityTypes.sportOf("some_new_run_type", 1))
        assertNull(GarminActivityTypes.sportOf("some_new_type", null))
    }

    @Test
    fun a_rowing_session_stored_as_swimming_is_corrected_by_the_next_sync() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(5, name = "Veslování", typeKey = "indoor_rowing")), initial = true)
        assertEquals(Sport.OTHER.name, store.activities.getValue("garmin-5").sport)
        val asBefore = act(store, "garmin-5").copy(sport = Sport.SWIMMING)
        store.upsert(store.activities.getValue("garmin-5").copy(sport = Sport.SWIMMING.name, json = Wire.json.encodeToString(Activity.serializer(), asBefore)))

        sync(store, listOf(cloud(5, name = "Veslování", typeKey = "indoor_rowing")))

        assertEquals(Sport.OTHER, act(store, "garmin-5").sport)
        assertEquals(Sport.OTHER.name, store.activities.getValue("garmin-5").sport)
    }
}
