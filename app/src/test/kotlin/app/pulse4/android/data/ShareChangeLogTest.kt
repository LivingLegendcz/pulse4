package app.pulse4.android.data

import app.pulse4.android.withJdbcRoomDb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Evidence změn podkladů sdílení: každý zápis, který může změnit sdílený den nebo aktivitu, se musí objevit mezi
 * změnami k naplánování, ať ho provede kterákoli část aplikace. A žádná změna se nesmí ztratit, ani když přijde
 * právě během plánování.
 */
class ShareChangeLogTest {

    private fun obs(id: String, date: String?, value: Double = 60.0, deleted: Boolean = false) = ObservationRow(
        id = id, provider = "WITHINGS_API", accountId = "w", externalId = id, type = "WEIGHT",
        startUtcMs = 1_700_000_000_000L, endUtcMs = null, value = value, zoneId = "UTC", localDate = date,
        quality = "OK", sourceVersion = 1, deleted = deleted,
    )

    private fun activity(id: String, json: String = "{}") = ActivityRow(id = id, startUtcMs = 1_700_000_000_000L, sport = "RUNNING", json = json)

    @Test
    fun `the first use reports that earlier changes were not recorded`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db)

        assertFalse(log.ensureInstalled(), "nothing was recorded before the first installation: the planner must compare everything")
        assertTrue(log.ensureInstalled(), "from now on changes are recorded")
        assertTrue(ShareChangeLog(db).ensureInstalled(), "the installation survives a restart")
    }

    @Test
    fun `inserting, replacing, soft-deleting and deleting observations marks their days`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }

        db.observations().upsert(listOf(obs("a", "2026-12-01"), obs("b", "2026-12-02")))
        assertEquals(setOf("daily/2026-12-01", "daily/2026-12-02"), log.claim())
        log.release(keep = emptySet())
        assertTrue(log.claim().isEmpty(), "released changes are not reported again")

        db.observations().upsert(listOf(obs("a", "2026-12-01", value = 61.0)))
        assertEquals(setOf("daily/2026-12-01"), log.claim(), "a re-import that replaces the row")
        log.release(keep = emptySet())

        db.observations().markDeleted(listOf("b"))
        assertEquals(setOf("daily/2026-12-02"), log.claim(), "a measurement marked as wrong")
        log.release(keep = emptySet())

        db.observations().purgeDeletedBefore(Long.MAX_VALUE)
        assertEquals(setOf("daily/2026-12-02"), log.claim(), "a physically deleted row")
    }

    @Test
    fun `an observation that moves to another day marks both days`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }
        db.observations().upsert(listOf(obs("a", "2026-12-01")))
        log.claim()
        log.release(keep = emptySet())

        // Re-import se stejným id, ale jiným místním dnem (opravené časové pásmo): starý den hodnotu ztrácí.
        db.observations().upsert(listOf(obs("a", "2026-12-02")))

        assertEquals(setOf("daily/2026-12-01", "daily/2026-12-02"), log.claim())
    }

    @Test
    fun `observations without a local day are ignored`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }

        db.observations().upsert(listOf(obs("a", null)))
        db.observations().markDeleted(listOf("a"))

        assertTrue(log.claim().isEmpty())
    }

    @Test
    fun `activity and track writes mark the activity, a summary backfill does not`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }

        db.activities().upsert(activity("garmin-1"))
        assertEquals(setOf("activity/garmin-1"), log.claim())
        log.release(keep = emptySet())

        db.activities().upsertTrack(TrackRow("garmin-1", "[]"))
        assertEquals(setOf("activity/garmin-1"), log.claim(), "a track that arrived later")
        log.release(keep = emptySet())

        db.activities().updateSummary("garmin-1", "Běh", 5000.0, 1800.0, null, null, null, null, null, null, null, null, null, "UTC", 1800.0, "running")
        assertTrue(log.claim().isEmpty(), "filling the list columns does not change what is shared")

        db.activities().upsert(activity("garmin-1", json = """{"edited":true}"""))
        assertEquals(setOf("activity/garmin-1"), log.claim(), "an edited activity")
        log.release(keep = emptySet())

        db.activities().deleteAll()
        assertEquals(setOf("activity/garmin-1"), log.claim(), "a deleted activity")
    }

    @Test
    fun `a change that arrives while its day is being planned is kept for the next run`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }
        db.observations().upsert(listOf(obs("a", "2026-12-01"), obs("b", "2026-12-02")))
        assertEquals(2, log.claim().size)

        // Import zasáhne den 1. prosince ve chvíli, kdy plánovač už pracuje s jeho předchozím stavem.
        db.observations().upsert(listOf(obs("a", "2026-12-01", value = 62.0)))
        log.release(keep = emptySet())

        assertEquals(setOf("daily/2026-12-01"), log.claim())
    }

    @Test
    fun `changes claimed by a run that did not finish are handed out again`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }
        db.observations().upsert(listOf(obs("a", "2026-12-01")))
        assertEquals(setOf("daily/2026-12-01"), log.claim())

        // Běh skončil bez uzavření (plná fronta, pád procesu).
        assertEquals(setOf("daily/2026-12-01"), ShareChangeLog(db).claim())
    }

    @Test
    fun `keys kept or marked by the planner come back, clear drops everything`() = withJdbcRoomDb { db ->
        val log = ShareChangeLog(db).also { it.ensureInstalled() }
        db.observations().upsert(listOf(obs("a", "2026-12-01"), obs("b", "2026-12-02")))
        log.claim()
        log.release(keep = setOf("daily/2026-12-02"))
        assertEquals(setOf("daily/2026-12-02"), log.claim())
        log.release(keep = emptySet())

        log.mark(listOf("activity/garmin-9", "daily/2026-11-30"))
        assertEquals(setOf("activity/garmin-9", "daily/2026-11-30"), log.claim())

        log.clear()
        assertTrue(log.claim().isEmpty())
    }
}
