package app.pulse4.android.di

import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.TrackRow
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sladění aktivit s Garmin Connect (d-garmin) nad plánovačem sdílení, který přepočítává jen objekty nahlášené
 * evidencí změn (a-sync). Sladění aktivity fyzicky maže: když zmizí v Garmin Connect, nebo když se kopie z hodinek
 * sloučí pod cloudové id. Příjemce, který už aktivitu má, o ni musí přijít také; jinak by mu smazaná nebo zdvojená
 * aktivita zůstala napořád, protože plánovač se k objektu, který už v databázi není, sám nevrátí.
 */
class ActivityDeletionRetractionTest {
    private val phones = SharePhones()

    @AfterTest
    fun tearDown() = phones.close()

    /** Úložiště aktivit nad databází telefonu, stejné jako produkční `roomActivityImportStore`. */
    private fun roomStore(db: AppDatabase): ActivityImportStore = object : ActivityImportStore {
        override fun allIds(): List<String> = db.activities().allIds()
        override fun get(id: String): ActivityRow? = db.activities().get(id)
        override fun track(id: String): TrackRow? = db.activities().track(id)
        override fun upsert(row: ActivityRow) = db.activities().upsert(row)
        override fun upsertTrack(row: TrackRow) = db.activities().upsertTrack(row)
        override fun inTransaction(block: () -> Unit) = db.runInTransaction(block)
        override fun between(fromMs: Long, toMs: Long): List<ActivityRow> = db.activities().between(fromMs, toMs)
        override fun delete(id: String) {
            db.activities().delete(id)
            db.activities().deleteTrack(id)
        }
    }

    private fun SharePhone.shareActivitiesWith(recipient: String) = share.saveGrantWithPolicy(
        ShareGrant(
            id = "g-act", ownerId = self, recipients = setOf(recipient), fields = setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE),
            scope = TimeScope.continuousFrom(today.minusDays(40)), createdAtMs = 1L,
        ),
    ).getOrThrow()

    private fun track(startMs: Long): List<TrackPoint> =
        (0 until 60).map { i -> TrackPoint(tMs = startMs + i * 10_000L, lat = 49.40 + i * 2e-4, lon = 15.59 + i * 2e-4, heartRate = 130 + i % 20) }

    private fun SharePhone.kindsFor(recipient: String, objectId: String): List<String> =
        rowsTo(recipient, objectId).sortedBy { it.objectVersion }.map { it.kind }

    @Test
    fun `an activity deleted in Garmin Connect is taken back from the recipient who already has it`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        alice.shareActivitiesWith("bob")
        val now = System.currentTimeMillis()
        alice.putActivity("garmin-1001", now - 3 * DAY_MS, track(now - 3 * DAY_MS))
        alice.putActivity("garmin-1002", now - 2 * DAY_MS, track(now - 2 * DAY_MS))
        assertTrue(alice.share.planAndEnqueue(now) > 0)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(listOf("garmin-1001", "garmin-1002"), bob.receivedFrom("alice"))
        assertEquals(0, alice.share.planAndEnqueue(now + 30_000), "precondition: nothing changed, nothing is planned")

        // Úplně načtené okno seznamu Garmin Connect už druhou aktivitu nezná: uživatel ji tam smazal.
        val removed = GarminActivityReconcile.removeMissing(
            roomStore(alice.db), fetchedIds = setOf("garmin-1001"), completeFromMs = now - 30 * DAY_MS, nowMs = now + 40_000,
        )
        assertEquals(listOf("garmin-1002"), removed)
        assertNull(alice.db.activities().get("garmin-1002"))

        assertEquals(1, alice.share.planAndEnqueue(now + 60_000), "the deletion is planned although the activity no longer exists")
        assertEquals(Kinds.PROJECTION_REMOVE, alice.kindsFor("bob", "garmin-1002").last())
        assertTrue(alice.rowsTo("bob", "garmin-1001").none { it.kind == Kinds.PROJECTION_REMOVE }, "the other activity stays shared")
        assertTrue(exchange(alice, bob, now + 60_000).all { it is Outcome.Applied })
        assertEquals(listOf("garmin-1001"), bob.receivedFrom("alice"))
    }

    @Test
    fun `an activity deleted by the user is taken back from the recipient and a restored one is sent again`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        alice.shareActivitiesWith("bob")
        val now = System.currentTimeMillis()
        alice.putActivity("garmin-1001", now - 3 * DAY_MS, track(now - 3 * DAY_MS))
        fun deliver(at: Long): List<String> {
            alice.share.planAndEnqueue(at)
            assertTrue(exchange(alice, bob, at).all { it is Outcome.Applied })
            return bob.receivedFrom("alice")
        }
        assertEquals(listOf("garmin-1001"), deliver(now))

        assertTrue(DeletedActivities.delete(RoomActivityStore(alice.db), "garmin-1001", inGarmin = false, now + 30_000))
        assertEquals(emptyList(), deliver(now + 60_000))

        assertTrue(DeletedActivities.restore(RoomActivityStore(alice.db, guarded = false), "garmin-1001"))
        assertEquals(listOf("garmin-1001"), deliver(now + 120_000))
    }

    @Test
    fun `a watch copy merged under its Garmin Connect id is one activity at the recipient too`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        alice.shareActivitiesWith("bob")
        val now = System.currentTimeMillis()
        val start = now - 2 * DAY_MS
        // Trénink nejdřív přišel jako soubor přímo z hodinek a tak se i nasdílel.
        alice.putActivity("fit-abc123", start, track(start))
        assertTrue(alice.share.planAndEnqueue(now) > 0)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(listOf("fit-abc123"), bob.receivedFrom("alice"))

        // Později ho přinese i Garmin Connect: záznam přejde pod cloudové id a kopie ze souboru zmizí.
        val store = roomStore(alice.db)
        val cloud = Activity(
            id = "garmin-2001", provider = Provider.GARMIN_PERSONAL, accountId = "a", externalId = "2001", sport = Sport.RUNNING,
            startUtcMs = start + 1_000, zoneId = alice.zone.id, totalTimeS = 1800.0, distanceM = 5000.0, title = "Ranní běh",
        )
        val fileCopy = checkNotNull(GarminActivityReconcile.twin(store, cloud.startUtcMs, excludeId = cloud.id, onlyFileCopies = true))
        GarminActivityReconcile.adoptFileCopy(store, fileCopy, cloud)
        assertEquals(listOf("garmin-2001"), alice.db.activities().allIds())

        assertTrue(alice.share.planAndEnqueue(now + 60_000) > 0)
        assertEquals(Kinds.PROJECTION_REMOVE, alice.kindsFor("bob", "fit-abc123").last(), "the file copy is taken back")
        assertEquals(listOf(Kinds.PROJECTION_UPSERT), alice.kindsFor("bob", "garmin-2001"))
        assertTrue(exchange(alice, bob, now + 60_000).all { it is Outcome.Applied })
        assertEquals(listOf("garmin-2001"), bob.receivedFrom("alice"), "one training, not the same one twice")
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}
