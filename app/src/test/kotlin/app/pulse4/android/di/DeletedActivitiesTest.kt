package app.pulse4.android.di

import app.pulse4.android.TestDatabases
import app.pulse4.android.data.TrackRow
import app.pulse4.android.reticulum.GarminActivityEditApi
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.TrimWindow
import app.pulse4.fit.FitResult
import app.pulse4.fit.ParsedFit
import app.pulse4.provider.ProviderError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Smazání aktivity uživatelem nad skutečnou databází: nevrátí se z žádného zdroje a z Garminu zmizí jen na výslovnou volbu. */
class DeletedActivitiesTest {
    private val databases = TestDatabases()
    private val db = databases.create()
    private val store = RoomActivityStore(db)
    private val open = RoomActivityStore(db, guarded = false)
    private val start = Instant.parse("2026-08-15T07:00:00Z").toEpochMilli()
    private val now = start + DAY
    private val downloads = mutableListOf<String>()
    private val garmin = FakeGarmin()

    @AfterTest
    fun tearDown() = databases.close()

    private class FakeGarmin(var answer: ProviderError? = null) : GarminActivityEditApi {
        val calls = mutableListOf<String>()
        override fun deleteActivity(activityId: String) {
            calls += activityId
            answer?.let { throw it }
        }
        override fun updateActivity(activityId: String, fields: JsonObject) = error("a deleted activity must not be edited")
        override fun trimActivity(activityId: String, window: TrimWindow?) = error("a deleted activity must not be trimmed")
        override fun activityTypes() = emptyList<JsonObject>()
        override fun activitySummary(activityId: String): JsonObject? = null
    }

    private fun sync(vararg numbers: Long) = ImportService.syncGarminActivityElements(
        allActivityElements = numbers.map { n ->
            Json.parseToJsonElement(
                """{"activityId": $n, "activityName": "Ranní běh", "startTimeGMT": "${Instant.ofEpochMilli(start + (n - 1) * 3 * HOUR).toString().replace('T', ' ').removeSuffix("Z")}",
                    "activityType": {"typeKey": "running"}, "distance": 10000.0, "duration": 3000.0}""",
            ).jsonObject
        },
        isInitialSync = false, nowMs = now, store = store, accountId = "acc", zoneId = "Europe/Prague",
        downloadFit = { downloads += it; null }, fetchDetailsJson = { "" }, completeWindowFromMs = start - DAY,
    )

    private fun session(from: Long = start) = ParsedFit(
        sport = Sport.RUNNING, startMs = from, totalTimeS = 3000.0, movingTimeS = 2950.0, distanceM = 10_000.0, ascentM = 80.0, avgHeartRate = 150,
        maxHeartRate = 171, points = (0..300).map { TrackPoint(tMs = from + it * 10_000L, heartRate = 150, distanceM = it * 33.3) }, laps = emptyList(), caloriesKcal = 650.0,
    )

    private fun file(hash: String = "0a1b", provider: Provider = Provider.GARMIN_DIRECT, vararg sessions: ParsedFit = arrayOf(session())) =
        ImportService.importParsedFitSessions(FitResult.Ok(sessions.first(), sessions.toList()), hash, now, null, null, store, "acc", "Europe/Prague", provider)

    private fun ids() = store.allIds().sorted()
    private fun delete(id: String, inGarmin: Boolean = false) = assertTrue(DeletedActivities.delete(store, id, inGarmin, now))
    private fun send() = ActivityEditUpload(store, garmin).run(now)
    private fun state(id: String) = DeletedActivities.of(store.edit(id))
    private fun activity(id: String) = ActivityEditing.activity(store.get(id)!!.json)!!

    @Test
    fun `an activity deleted only here stays in Garmin and no source brings it back`() {
        sync(1, 2)
        file()
        ActivityEditing.save(store, "garmin-1", ActivityChange(title = "Závod"))
        delete("garmin-1")
        downloads.clear()

        sync(1, 2)
        file()
        file(hash = "ffff")
        store.upsertTrack(TrackRow("garmin-1", "[]"))
        send()

        assertEquals(listOf("garmin-2"), ids())
        assertFalse(db.activities().hasTrack("garmin-1") || db.activities().hasTrack("fit-0a1b"), "no orphaned route")
        assertFalse("1" in downloads, "its file is not downloaded again and again")
        assertTrue(garmin.calls.isEmpty(), "Garmin is touched only when the user asks")

        assertTrue(DeletedActivities.restore(open, "garmin-1"))
        assertEquals("Závod", activity("garmin-1").title)
        assertEquals(setOf(EditField.TITLE), ActivityEditing.decode(store.edit("garmin-1")!!).waiting)
        assertEquals(301, ActivityEditing.track(store.track("garmin-1")!!.json).size)
        sync(1, 2)
        assertEquals(listOf("garmin-1", "garmin-2"), ids())
    }

    @Test
    fun `an activity deleted before it reached the account is deleted there once it gets its number`() {
        file()
        delete("fit-0a1b", inGarmin = true)
        send()
        assertTrue(garmin.calls.isEmpty(), "the account does not know it yet")

        sync(1, 2)
        repeat(2) { send() }

        assertEquals(listOf("1"), garmin.calls)
        assertEquals(GarminDeletion.DONE, state("garmin-1")?.garmin)
        assertFalse(DeletedActivities.restore(open, "garmin-1"), "the next download would remove it again")
        assertNull(store.edit("garmin-1")!!.originalTrack)
        // Seznam Garminu se mění se zpožděním a hodinky soubor pořád mají.
        sync(1, 2)
        file()
        assertEquals(listOf("garmin-2"), ids())
    }

    @Test
    fun `an outage postpones the deletion in Garmin and a refusal leaves it restorable`() {
        sync(1, 2, 3)
        listOf("garmin-1", "garmin-2", "garmin-3").forEach { delete(it, inGarmin = true) }
        garmin.answer = ProviderError.Timeout()
        assertTrue(runCatching { send() }.isFailure)
        assertEquals(GarminDeletion.WAITING, state("garmin-1")?.garmin)
        assertTrue(DeletedActivities.restore(open, "garmin-3"), "restoring cancels a waiting deletion")

        garmin.calls.clear()
        garmin.answer = ProviderError.Server(403)
        send()
        assertEquals(listOf("1", "2"), garmin.calls)
        assertEquals(GarminDeletion.REFUSED, state("garmin-1")?.garmin)
        assertTrue(DeletedActivities.restore(open, "garmin-1"))

        delete("garmin-1", inGarmin = true)
        garmin.answer = ProviderError.Server(404)
        send()
        assertEquals(GarminDeletion.DONE, state("garmin-1")?.garmin, "already gone from the account")
        assertEquals(listOf("garmin-3"), ids())
    }

    @Test
    fun `a trimmed activity is recognized by its whole length and comes back trimmed`() {
        file()
        assertTrue(ActivityEditing.trim(store, "fit-0a1b", TrimWindow(start + 600_000, start + 3_000_000)))
        val before = activity("fit-0a1b")
        delete("fit-0a1b")
        file(hash = "ffff")
        assertEquals(emptyList(), ids())

        assertTrue(DeletedActivities.restore(open, "fit-0a1b"))
        assertEquals(before, activity("fit-0a1b"))
        ActivityEditing.untrim(store, "fit-0a1b")
        assertEquals(301, ActivityEditing.track(store.track("fit-0a1b")!!.json).size)
    }

    @Test
    fun `a multisport activity goes and comes back with all its legs`() {
        val legs = arrayOf(session(), session(start + 3_100_000))
        file(sessions = legs)
        val all = listOf("fit-0a1b", "fit-0a1b-s1", "fit-0a1b-s2")
        assertEquals(all, ids())
        assertFalse(DeletedActivities.delete(store, "fit-0a1b-s1", false, now), "a leg belongs to the whole")
        delete("fit-0a1b")
        file(sessions = legs)
        assertEquals(emptyList(), ids())
        assertEquals(1, DeletedActivities.restorable(store).size)
        assertTrue(DeletedActivities.restore(open, "fit-0a1b"))
        assertEquals(all, ids())

        delete("fit-0a1b")
        DeletedActivities.purge(store, "fit-0a1b")
        file(sessions = legs)
        assertEquals(emptyList(), ids())
    }

    @Test
    fun `after 30 days only a trace is left and it still works`() {
        file()
        delete("fit-0a1b")
        assertEquals(0, DeletedActivities.purgeOld(store, now + 29 * DAY).size)
        assertEquals(1, DeletedActivities.purgeOld(store, now + 31 * DAY).size)
        val trace = assertNotNull(store.edit("fit-0a1b"))
        assertNull(trace.originalTrack)
        assertNull(ActivityEditing.original(trace)!!.distanceM)
        assertTrue(DeletedActivities.restorable(store).isEmpty())
        file()
        assertEquals(emptyList(), ids())
    }

    @Test
    fun `a file picked by the user brings the activity back`() {
        file()
        delete("fit-0a1b")
        file(provider = Provider.MANUAL)
        assertEquals(listOf("fit-0a1b"), ids())
        assertTrue(store.deleted().isEmpty())
    }

    @Test
    fun `deleting one of two copies does not stop the other one`() {
        file()
        val scaleCopy = Activity("withings-9", Provider.WITHINGS_API, "acc", "9", Sport.RUNNING, start + 1_000, "Europe/Prague", 2990.0)
        ActivityEditing.put(store, scaleCopy)
        delete("withings-9")
        ActivityEditing.put(store, scaleCopy)
        sync(1)
        assertEquals(listOf("garmin-1"), ids())
    }

    @Test
    fun `the list knows which distance was only counted`() {
        file()
        fun marked() = db.activities().allSummariesNow().single().distanceEstimated
        ActivityEditing.save(store, "fit-0a1b", ActivityChange(title = "Hokej"))
        assertFalse(marked())
        ActivityEditing.save(store, "fit-0a1b", ActivityChange(distance = DistanceChange(6_000.0, app.pulse4.domain.DistanceFrom.STEPS)))
        assertTrue(marked())
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
