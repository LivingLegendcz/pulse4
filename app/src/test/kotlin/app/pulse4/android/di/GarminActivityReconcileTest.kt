package app.pulse4.android.di

import app.pulse4.fit.FitSessionIndex
import app.pulse4.domain.hasLegs
import app.pulse4.android.ui.atmosphere
import app.pulse4.android.data.ActivityEditRow
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.ui.filterTopLevelActivities
import app.pulse4.domain.Activity
import app.pulse4.domain.DistanceFrom
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.TrimWindow
import app.pulse4.android.reticulum.GarminActivityEditApi
import app.pulse4.provider.ProviderError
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
import kotlin.test.assertSame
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
            edits.remove(id)
        }

        val edits = LinkedHashMap<String, ActivityEditRow>()
        override fun edit(id: String): ActivityEditRow? = edits[id]
        override fun saveEdit(row: ActivityEditRow) { edits[row.activityId] = row }
        override fun deleteEdit(id: String) { edits.remove(id) }
        override fun waitingEditIds(): List<String> = edits.values.filter { it.waiting }.map { it.activityId }
        override fun trimmedStartingBetween(fromMs: Long, toMs: Long): List<String> =
            edits.values.filter { it.originalStartUtcMs != null && it.originalStartUtcMs in fromMs..toMs }.map { it.activityId }
    }

    private val day = 86_400_000L
    private val startMs = Instant.parse("2026-08-15T07:00:00Z").toEpochMilli()
    private val nowMs = startMs + day

    private fun summary(r: ActivityRow) = ActivitySummaryRow(
        id = r.id, startUtcMs = r.startUtcMs, sport = r.sport, title = r.title, distanceM = r.distanceM,
        movingTimeS = r.movingTimeS, ascentM = r.ascentM, avgHeartRate = r.avgHeartRate, maxHeartRate = r.maxHeartRate,
        caloriesKcal = r.caloriesKcal, aerobicTe = r.aerobicTe, anaerobicTe = r.anaerobicTe, trainingLoad = r.trainingLoad,
        avgPowerW = r.avgPowerW, avgCadence = r.avgCadence, zoneId = r.zoneId, durationS = r.durationS,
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

    private fun sync(store: InMemoryActivityStore, items: List<JsonObject>, initial: Boolean = false, completeFromMs: Long? = null, now: Long = nowMs, cut: TrimWindow? = null) =
        ImportService.syncGarminActivityElements(
            allActivityElements = items, isInitialSync = initial, nowMs = now, store = store, accountId = "acc-1",
            zoneId = "Europe/Prague", downloadFit = { null }, fetchDetailsJson = { "" }, completeWindowFromMs = completeFromMs, cloudTrim = { cut },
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
        sync(store, listOf(cloud(777001)))
        assertSame(before, store.activities.getValue("garmin-777001"))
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

    // ---------- úpravy uživatele ----------

    private class FakeGarmin(var failWith: (JsonObject) -> ProviderError? = { null }) : GarminActivityEditApi {
        val sent = mutableListOf<Pair<String, JsonObject>>()
        override fun updateActivity(activityId: String, fields: JsonObject) {
            failWith(fields)?.let { throw it }
            sent += activityId to fields
        }
        val trims = mutableListOf<Pair<String, TrimWindow?>>()
        override fun deleteActivity(activityId: String) = error("nothing is deleted here")
        override fun trimActivity(activityId: String, window: TrimWindow?) { trims += activityId to window }
        override fun activityTypes() = listOf(
            Json.parseToJsonElement("""{"typeId": 6, "typeKey": "trail_running", "parentTypeId": 1, "isHidden": false}""").jsonObject,
        )
        override fun activitySummary(activityId: String): JsonObject? = null
    }

    private val rename = ActivityChange(title = "Závod v lese", garminType = "trail_running", notes = "Bahno", effort = 7, feel = 75)

    private fun longRun(start: Long = startMs) = watchRun(start).copy(
        points = (0..300).map { TrackPoint(tMs = start + it * 10_000L, heartRate = if (it < 60) 100 else 160, speedMps = 3.3, distanceM = it * 33.3) },
    )

    private fun trimmed(store: InMemoryActivityStore, id: String) =
        assertTrue(ActivityEditing.trim(store, id, TrimWindow(startMs + 600_000, startMs + 3_000_000)))

    @Test
    fun an_edit_reaches_the_same_garmin_activity_and_a_stale_list_does_not_undo_it() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)
        assertTrue(ActivityEditing.save(store, "garmin-777001", rename))
        sync(store, listOf(cloud(777001)))
        assertEquals("Závod v lese", act(store, "garmin-777001").title, "the list read before sending still has the old name")

        val garmin = FakeGarmin()
        ActivityEditUpload(store, garmin).run(nowMs)

        val (number, fields) = garmin.sent.single()
        assertEquals("777001", number)
        assertEquals(
            Json.parseToJsonElement(
                """{"activityName": "Závod v lese", "activityTypeDTO": {"typeId": 6, "typeKey": "trail_running", "parentTypeId": 1},
                    "description": "Bahno", "summaryDTO": {"directWorkoutRpe": 70, "directWorkoutFeel": 75}}""",
            ),
            fields,
        )
        sync(store, listOf(cloud(777001)), now = nowMs + 5_000)
        assertEquals("Závod v lese", act(store, "garmin-777001").title, "Garmin shows a change a few seconds late")
        sync(store, listOf(cloud(777001, name = "Závod v lese", typeKey = "trail_running")), now = nowMs + 60_000)
        sync(store, listOf(cloud(777001, name = "Jinak", typeKey = "trail_running")), now = nowMs + 120_000)
        assertEquals("Jinak", act(store, "garmin-777001").title, "once confirmed, a later rename in Garmin Connect wins again")
        assertEquals(setOf("garmin-777001"), store.activities.keys)
    }

    private fun count(meters: Double, from: DistanceFrom? = DistanceFrom.PULSE) = ActivityChange(distance = DistanceChange(meters, from))

    @Test
    fun a_counted_distance_is_sent_and_stays_marked_as_an_estimate_until_garmin_changes_it() {
        val store = InMemoryActivityStore()
        val id = "garmin-777001"
        sync(store, listOf(cloud(777001, distanceM = 0.0)), initial = true)
        ActivityEditing.save(store, id, count(6_200.0))
        sync(store, listOf(cloud(777001, distanceM = 0.0)))
        assertEquals(6_200.0, act(store, id).distanceM, "a list without the distance does not erase it")

        val garmin = FakeGarmin()
        ActivityEditUpload(store, garmin).run(nowMs)
        assertEquals(Json.parseToJsonElement("""{"summaryDTO": {"distance": 6200.0}}"""), garmin.sent.single().second)
        sync(store, listOf(cloud(777001, distanceM = 6_199.9)), now = nowMs + 60_000)
        assertEquals(DistanceFrom.PULSE, act(store, id).distanceFrom)

        sync(store, listOf(cloud(777001, distanceM = 7_000.0)), now = nowMs + 120_000)
        assertEquals(7_000.0, act(store, id).distanceM)
        assertNull(act(store, id).distanceFrom, "someone typed another distance in Garmin Connect")
        assertTrue(store.edits.isEmpty())
    }

    @Test
    fun a_counted_distance_garmin_never_shows_stays_here_and_can_be_removed() {
        val store = InMemoryActivityStore()
        val id = "garmin-777001"
        sync(store, listOf(cloud(777001, distanceM = 0.0)), initial = true)
        ActivityEditing.save(store, id, count(6_200.0))
        ActivityEditUpload(store, FakeGarmin()).run(nowMs)
        repeat(2) { sync(store, listOf(cloud(777001, distanceM = 0.0)), now = nowMs + 3_600_000L * (it + 1)) }
        assertEquals(6_200.0, act(store, id).distanceM)
        assertEquals(setOf(EditField.DISTANCE), ActivityEditing.decode(store.edits.getValue(id)).rejected)

        ActivityEditing.save(store, id, count(0.0, from = null))
        assertNull(act(store, id).distanceM)
        assertNull(act(store, id).distanceFrom)
    }

    @Test
    fun a_counted_distance_shrinks_with_a_trim_and_comes_back_with_the_original_length() {
        val store = InMemoryActivityStore()
        val whole = longRun()
        importFromWatch(store, whole.copy(distanceM = null, points = whole.points.map { it.copy(distanceM = null, speedMps = null) }))
        val id = "fit-0a1b2c"
        ActivityEditing.save(store, id, count(10_000.0, DistanceFrom.LAPS))
        trimmed(store, id)
        assertEquals(8_000.0, act(store, id).distanceM!!, 60.0)
        ActivityEditing.save(store, id, count(4_000.0, DistanceFrom.LAPS))
        assertEquals(4_000.0, act(store, id).distanceM, "the distance belongs to the part that is left")
        ActivityEditing.untrim(store, id)
        assertEquals(5_000.0, act(store, id).distanceM!!, 60.0)
    }

    @Test
    fun an_edit_made_before_the_activity_reached_the_account_moves_to_it_and_is_sent_once() {
        val store = InMemoryActivityStore()
        importFromWatch(store, longRun())
        ActivityEditing.save(store, "fit-0a1b2c", ActivityChange(title = "Závod"))
        val garmin = FakeGarmin()
        ActivityEditUpload(store, garmin).run(nowMs)
        assertTrue(garmin.sent.isEmpty())

        sync(store, listOf(cloud(777001)))
        repeat(2) { ActivityEditUpload(store, garmin).run(nowMs) }

        assertEquals(setOf("garmin-777001"), store.activities.keys)
        assertEquals("Závod", act(store, "garmin-777001").title)
        assertEquals(listOf("777001"), garmin.sent.map { it.first })
    }

    @Test
    fun one_refused_field_does_not_take_the_others_with_it_and_an_outage_keeps_everything_waiting() {
        val store = InMemoryActivityStore()
        sync(store, listOf(cloud(777001)), initial = true)
        ActivityEditing.save(store, "garmin-777001", ActivityChange(title = "Závod", notes = "Bahno"))
        val garmin = FakeGarmin { ProviderError.Timeout() }
        assertTrue(runCatching { ActivityEditUpload(store, garmin).run(nowMs) }.isFailure)
        assertEquals(setOf(EditField.TITLE, EditField.NOTES), ActivityEditing.decode(store.edits.getValue("garmin-777001")).waiting)

        garmin.failWith = { if ("description" in it) ProviderError.Server(400) else null }
        ActivityEditUpload(store, garmin).run(nowMs)

        val edit = ActivityEditing.decode(store.edits.getValue("garmin-777001"))
        assertEquals(setOf(EditField.NOTES), edit.rejected)
        assertEquals(setOf(EditField.TITLE), edit.sent.keys)
        assertTrue(edit.waiting.isEmpty())
        assertEquals("Bahno", act(store, "garmin-777001").notes)
    }

    @Test
    fun a_trimmed_activity_stays_trimmed_and_the_same_workout_never_comes_back_as_a_second_one() {
        val store = InMemoryActivityStore()
        importFromWatch(store, longRun())
        val before = act(store, "fit-0a1b2c")
        trimmed(store, "fit-0a1b2c")
        assertEquals(8_000.0, act(store, "fit-0a1b2c").distanceM!!, 50.0)

        sync(store, listOf(cloud(777001)))
        sync(store, listOf(cloud(777001, name = "Nový název")))
        importFromWatch(store, longRun(), hash = "ffff01")

        assertEquals(setOf("garmin-777001"), store.activities.keys)
        val cut = act(store, "garmin-777001")
        assertEquals("Nový název", cut.title)
        assertEquals(startMs + 600_000, cut.startUtcMs)
        assertEquals(8_000.0, cut.distanceM!!, 50.0)
        assertEquals(241, ActivityEditing.track(store.tracks.getValue("garmin-777001").json).size)

        ActivityEditing.untrim(store, "garmin-777001")
        assertEquals(before.distanceM, act(store, "garmin-777001").distanceM)
        assertEquals(301, ActivityEditing.track(store.tracks.getValue("garmin-777001").json).size)
        assertTrue(store.edits.isEmpty())
    }

    @Test
    fun a_trim_done_in_garmin_connect_cuts_the_local_track_too_and_its_undo_brings_it_back() {
        for (watchFirst in listOf(true, false)) {
            val store = InMemoryActivityStore()
            if (watchFirst) importFromWatch(store, longRun()) else sync(store, listOf(cloud(777001)), initial = true)
            if (!watchFirst) importFromWatch(store, longRun())
            repeat(2) { sync(store, listOf(short), cut = window) }

            assertEquals(setOf("garmin-777001"), store.activities.keys)
            assertEquals(8_100.0, act(store, "garmin-777001").distanceM, "the numbers are Garmin's")
            assertEquals(241, ActivityEditing.track(store.tracks.getValue("garmin-777001").json).size)

            sync(store, listOf(cloud(777001)))
            assertEquals(10_000.0, act(store, "garmin-777001").distanceM)
            assertEquals(301, ActivityEditing.track(store.tracks.getValue("garmin-777001").json).size)
        }
    }

    private val window = TrimWindow(startMs + 600_000, startMs + 3_000_000)
    private val short = JsonObject(cloud(777001, distanceM = 8_100.0, start = window.fromMs) + ("duration" to Json.parseToJsonElement("2400.0")))
    private fun points(store: InMemoryActivityStore) = ActivityEditing.track(store.tracks.getValue("garmin-777001").json).size
    private fun trimmedRun(garmin: FakeGarmin) = InMemoryActivityStore().also { store ->
        sync(store, listOf(cloud(777001)), initial = true)
        importFromWatch(store, longRun())
        trimmed(store, "garmin-777001")
        ActivityEditUpload(store, garmin).run(nowMs)
    }

    @Test
    fun a_trim_and_its_undo_reach_the_same_garmin_activity_and_late_lists_change_nothing() {
        val garmin = FakeGarmin()
        val store = trimmedRun(garmin)
        sync(store, listOf(cloud(777001)), now = nowMs + 5_000)
        assertEquals(241, points(store), "the list still has the old length")
        repeat(2) { sync(store, listOf(short), now = nowMs + 60_000, cut = window) }
        assertEquals(8_100.0, act(store, "garmin-777001").distanceM, "confirmed: the numbers are Garmin's")

        ActivityEditing.untrim(store, "garmin-777001")
        ActivityEditUpload(store, garmin).run(nowMs + 120_000)
        assertEquals(listOf("777001" to window, "777001" to null), garmin.trims)
        sync(store, listOf(short), now = nowMs + 125_000, cut = window)
        assertEquals(301, points(store), "the old short form in a late list does not trim it again")
        sync(store, listOf(cloud(777001)), now = nowMs + 180_000)

        assertEquals(301, points(store))
        assertEquals(10_000.0, act(store, "garmin-777001").distanceM)
        assertEquals(setOf("garmin-777001"), store.activities.keys)
        assertTrue(store.edits.isEmpty())
    }

    @Test
    fun a_new_selection_starts_from_the_full_length_in_garmin_too() {
        val garmin = FakeGarmin()
        val store = trimmedRun(garmin)
        ActivityEditing.untrim(store, "garmin-777001")
        ActivityEditing.trim(store, "garmin-777001", TrimWindow(startMs, startMs + 1_204_000))
        ActivityEditUpload(store, garmin).run(nowMs + 1_000)
        assertEquals(listOf(window, null, TrimWindow(startMs, startMs + 1_200_000)), garmin.trims.map { it.second }, "times of real points")
        sync(store, listOf(short), now = nowMs + 5_000, cut = window)
        assertEquals(121, points(store))
    }

    @Test
    fun a_trim_garmin_never_shows_is_reported_and_still_applies_here() {
        val store = trimmedRun(FakeGarmin())
        repeat(2) { sync(store, listOf(cloud(777001)), now = nowMs + ActivityEditing.SENT_GRACE_MS + 1) }
        assertEquals(setOf(EditField.TRIM), ActivityEditing.decode(store.edits.getValue("garmin-777001")).rejected)
        assertEquals(241, points(store))
    }

    @Test
    fun a_ride_recorded_by_two_devices_at_once_stays_two_activities() {
        val store = InMemoryActivityStore()
        importFromWatch(store, longRun())
        sync(store, listOf(cloud(777001, start = startMs + 60_000)))
        assertEquals(setOf("fit-0a1b2c", "garmin-777001"), store.activities.keys)
    }

    @Test
    fun duration_is_the_watch_timer_whatever_the_source_calls_moving_time() {
        val store = InMemoryActivityStore()
        // Posilovna: účet hlásí hodinu na stopkách a jen pár minut pohybu.
        val gym = Json.parseToJsonElement(cloud(777002, typeKey = "strength_training").toString().replace("2950.0", "240.0")).jsonObject
        sync(store, listOf(gym), initial = true)
        assertEquals(3000.0, store.activities.getValue("garmin-777002").durationS)
        // Soubor z hodinek: 50 minut na stopkách, s pauzou hodina od začátku do konce.
        val file = watchRun(startMs - day).copy(totalTimeS = 3600.0, movingTimeS = 3000.0)
        importFromWatch(store, file)
        assertEquals(3000.0, store.activities.getValue("fit-0a1b2c").durationS)
        sync(store, listOf(cloud(777003, start = startMs - day)))
        assertEquals(3000.0, store.activities.getValue("garmin-777003").durationS)
    }

    // ---------- druhy aktivit ----------

    private fun rest(kind: String?, start: Long = startMs, sport: Sport = Sport.OTHER) = ParsedFit(
        sport = sport, startMs = start, totalTimeS = 300.0, movingTimeS = 300.0, distanceM = null, ascentM = null,
        avgHeartRate = 58, maxHeartRate = 70, points = emptyList(), laps = emptyList(), kind = kind,
    )

    private fun importParts(store: InMemoryActivityStore, vararg parts: ParsedFit) = ImportService.importParsedFitSessions(
        FitResult.Ok(parts.first(), parts.toList()), "0a1b2c", nowMs, store = store, accountId = "acc-1", zoneId = "UTC", sourceProvider = Provider.GARMIN_DIRECT,
    )

    @Test
    fun `breathing from the watch is called breathwork and never multisport`() {
        val store = InMemoryActivityStore()
        importFromWatch(store, rest("breathwork"))
        val row = store.activities.getValue("fit-0a1b2c")
        assertEquals(listOf("Dechové cvičení", "breathwork", "OTHER"), listOf(row.title, row.garminType, row.sport))
        assertEquals("DECHOVÉ CVIČENÍ", Sport.OTHER.atmosphere(row.title.orEmpty(), row.garminType).disciplineTag)
        assertEquals("OSTATNÍ", Sport.OTHER.atmosphere("Cokoli").disciplineTag)
        assertEquals("MULTISPORT", Sport.OTHER.atmosphere("Závod", "multi_sport").disciplineTag)
        // Vlastní profil v hodinkách, jehož druh Garmin nepopisuje, se jmenuje jako v hodinkách.
        importFromWatch(store, rest(null, startMs + day).copy(profileName = "Otužování"), hash = "0c")
        assertEquals("Otužování", store.activities.getValue("fit-0c").title)
    }

    @Test
    fun `parts of one kind stay that kind and only different sports make a multisport`() {
        val breath = InMemoryActivityStore().also { importParts(it, rest("breathwork"), rest("breathwork", startMs + 300_000)) }
        val whole = act(breath, "fit-0a1b2c")
        assertEquals("breathwork" to "Dechové cvičení", whole.garminType to breath.activities.getValue(whole.id).title)
        assertTrue(whole.hasLegs)
        assertEquals("2. Dechové cvičení", act(breath, "fit-0a1b2c-s2").title)

        val race = InMemoryActivityStore().also { importParts(it, rest("cycling", sport = Sport.CYCLING), rest("running", startMs + 300_000, Sport.RUNNING)) }
        assertEquals("multi_sport" to "Multisport (2 úseky)", act(race, "fit-0a1b2c").let { it.garminType to it.title })
    }

    @Test
    fun `an account that says only other keeps the kind from the watch in both orders`() {
        val first = InMemoryActivityStore()
        importFromWatch(first, rest("breathwork"))
        val listed = cloud(7, name = "Dýchání", typeKey = "other")
        sync(first, listOf(listed))
        assertEquals("breathwork", act(first, "garmin-7").garminType)

        val second = InMemoryActivityStore()
        sync(second, listOf(listed))
        importFromWatch(second, rest("breathwork"))
        assertEquals("breathwork" to "Dýchání", act(second, "garmin-7").let { it.garminType to it.title })
        sync(second, listOf(listed))
        assertEquals("breathwork", act(second, "garmin-7").garminType)
    }

    @Test
    fun `older activities get their kind from the stored file and keep what the user changed`() {
        val store = InMemoryActivityStore()
        importFromWatch(store, rest(null))
        importFromWatch(store, rest(null, startMs + day), hash = "0b")
        assertTrue(ActivityEditing.save(store, "fit-0b", ActivityChange(title = "Ráno u vody", garminType = "yoga")))
        val files = mapOf(
            "0a1b2c" to listOf(FitSessionIndex(Sport.OTHER, startMs, "breathwork")),
            "0b" to listOf(FitSessionIndex(Sport.OTHER, startMs + day, "breathwork")),
        )
        ActivityKindRepair.run(store, store.allIds()) { files[it].orEmpty() }
        assertEquals("Dechové cvičení" to "breathwork", store.activities.getValue("fit-0a1b2c").let { it.title to it.garminType })
        assertEquals("Ráno u vody" to "yoga", store.activities.getValue("fit-0b").let { it.title to it.garminType })

        val old = InMemoryActivityStore()
        importParts(old, rest("cycling", sport = Sport.CYCLING), rest(null, startMs + 300_000))
        ActivityKindRepair.run(old, old.allIds()) { List(2) { FitSessionIndex(Sport.OTHER, startMs, "breathwork") } }
        assertEquals("Dechové cvičení" to "breathwork", old.activities.getValue("fit-0a1b2c").let { it.title to it.garminType })
        assertEquals("2. Dechové cvičení", act(old, "fit-0a1b2c-s2").title)
    }
}
