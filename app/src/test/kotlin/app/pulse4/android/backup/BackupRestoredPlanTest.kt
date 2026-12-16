package app.pulse4.android.backup

import app.pulse4.android.backup.BackupFixtures.NEW_IDENTITY
import app.pulse4.android.backup.BackupFixtures.NOW
import app.pulse4.android.backup.BackupFixtures.OLD_IDENTITY
import app.pulse4.android.backup.BackupFixtures.legacyArchive
import app.pulse4.android.backup.BackupFixtures.pass
import app.pulse4.android.backup.BackupFixtures.restoreBlob
import app.pulse4.android.backup.BackupFixtures.service
import app.pulse4.android.backup.BackupPlans.scheduled
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ExportRow
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.Settings
import app.pulse4.android.di.OwnPlan
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.ExportRecord
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.PlanService
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.SubmitResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * H2-05 / I-02: tréninkový plán po obnově zálohy. Plán psaný na starém telefonu se obnoví do databáze nového telefonu
 * (nová Reticulum identita) a hledá se přesně jako na obrazovce Tréninky: [OwnPlan.open] -> [RoomPlanStore.head].
 */
class BackupRestoredPlanTest {
    private val oldPlanId = "plan-${OLD_IDENTITY.take(8)}"
    private val newPlanId = "plan-${NEW_IDENTITY.take(8)}"

    /** Plán starého telefonu: revize 1 prázdná, každá další přidá jednu jednotku. */
    private fun seedOldPhone(db: AppDatabase, workouts: List<String> = listOf("sw1")): String {
        val planId = Settings(db).ownPlanId(OLD_IDENTITY)
        val store = RoomPlanStore(db)
        store.saveRevision(PlanRevision(planId, OLD_IDENTITY, 1, null, OLD_IDENTITY, 1_000L, emptyList()))
        workouts.forEach { add(db, planId, OLD_IDENTITY, it) }
        return planId
    }

    private fun add(db: AppDatabase, planId: String, author: String, workoutId: String, at: Long = NOW): SubmitResult {
        val store = RoomPlanStore(db)
        val head = requireNotNull(store.head(planId)) { "plán $planId nemá žádnou revizi" }
        return PlanService(store).submit(
            ChangeProposal("p-$workoutId-$at", planId, head.revision, author, listOf(PlanOp.Add(scheduled(workoutId, author))), at),
            at,
        )
    }

    private fun remove(db: AppDatabase, planId: String, author: String, workoutId: String, at: Long = NOW): SubmitResult {
        val store = RoomPlanStore(db)
        val head = requireNotNull(store.head(planId))
        return PlanService(store).submit(ChangeProposal("r-$workoutId-$at", planId, head.revision, author, listOf(PlanOp.Remove(workoutId)), at), at)
    }

    private fun backupFromOldPhone(workouts: List<String> = listOf("sw1"), legacy: Boolean = false): ByteArray = withJdbcRoomDb { src ->
        seedOldPhone(src, workouts)
        if (legacy) legacyArchive(src) else service(src, OLD_IDENTITY).export(pass)
    }

    private fun headIds(db: AppDatabase, planId: String) = RoomPlanStore(db).head(planId)?.workouts?.map(ScheduledWorkout::id)

    @Test
    fun `own training plan is shown after restoring the backup on a new phone`(): Unit = withJdbcRoomDb { dst ->
        val summary = service(dst, NEW_IDENTITY).restoreBlob(backupFromOldPhone())
        assertEquals(2, summary.planRevisions, "obě revize ze zálohy")
        assertTrue(summary.planAdopted)
        assertEquals(listOf(1L, 2L, 3L), dst.plans().revisions(oldPlanId).map { it.revision }, "třetí revizí plán přešel na novou identitu")
        // TrainingViewModel.init
        val shownPlanId = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        val head = RoomPlanStore(dst).head(shownPlanId)
        assertNotNull(head, "obnovený plán $oldPlanId je v databázi, ale obrazovka Tréninky otevírá $shownPlanId")
        assertEquals(listOf("sw1"), head.workouts.map { it.id })
        assertEquals(NEW_IDENTITY, head.ownerId)
    }

    @Test
    fun `restored own plan accepts an edit by its owner's new identity`(): Unit = withJdbcRoomDb { dst ->
        service(dst, NEW_IDENTITY).restoreBlob(backupFromOldPhone())
        val shownPlanId = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        val result = add(dst, shownPlanId, NEW_IDENTITY, "sw2")
        assertIs<SubmitResult.Accepted>(result, "obnovený plán odmítá svého vlastníka: $result")
        assertEquals(listOf("sw1", "sw2"), result.revision.workouts.map { it.id })
        assertTrue(result.revision.workouts.all { it.athleteId == NEW_IDENTITY && it.workout.ownerId == NEW_IDENTITY })
    }

    @Test
    fun `plan restored before the identity is known is adopted when the training screen opens`(): Unit = withJdbcRoomDb { dst ->
        // Obnovovací obrazovka: identita se zakládá až po obnově.
        val summary = service(dst, selfId = null).restoreBlob(backupFromOldPhone())
        assertFalse(summary.planAdopted)
        assertEquals(OLD_IDENTITY, RoomPlanStore(dst).head(oldPlanId)?.ownerId)

        val shownPlanId = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)

        assertEquals(oldPlanId, shownPlanId)
        assertIs<SubmitResult.Accepted>(add(dst, shownPlanId, NEW_IDENTITY, "sw2"))
        // Další otevření už nic nepřidává.
        val revisions = dst.plans().revisions(shownPlanId).size
        OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW + 1)
        assertEquals(revisions, dst.plans().revisions(shownPlanId).size)
    }

    @Test
    fun `opening the training tab before the restore does not hide the restored plan`(): Unit = withJdbcRoomDb { dst ->
        // Uživatel si na novém telefonu prohlédl prázdný plán: ID nového plánu je už uložené, revizi žádnou nemá.
        assertEquals(newPlanId, OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW))
        service(dst, NEW_IDENTITY).restoreBlob(backupFromOldPhone(listOf("sw1", "sw2")))
        val shownPlanId = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        assertEquals(listOf("sw1", "sw2"), headIds(dst, shownPlanId))
    }

    @Test
    fun `plan started on the new phone keeps its workouts and gains the restored ones`(): Unit = withJdbcRoomDb { dst ->
        val blob = withJdbcRoomDb { src ->
            val planId = seedOldPhone(src, listOf("old-1", "old-2"))
            val record = ExportRecord("exp-1", planId, 3, "old-2", "2026-12-14", garminWorkoutId = "998877")
            src.plans().putExport(ExportRow(record.exportId, record.planId, record.scheduledWorkoutId, Wire.json.encodeToString(ExportRecord.serializer(), record)))
            service(src, OLD_IDENTITY).export(pass)
        }
        val localPlan = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        RoomPlanStore(dst).saveRevision(PlanRevision(localPlan, NEW_IDENTITY, 1, null, NEW_IDENTITY, NOW, emptyList()))
        assertIs<SubmitResult.Accepted>(add(dst, localPlan, NEW_IDENTITY, "new-1"))

        service(dst, NEW_IDENTITY).restoreBlob(blob)

        assertEquals(localPlan, OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW), "místní plán zůstává tím, který aplikace otevírá")
        assertEquals(listOf("new-1", "old-1", "old-2"), headIds(dst, localPlan))
        assertTrue(RoomPlanStore(dst).head(localPlan)!!.workouts.all { it.athleteId == NEW_IDENTITY })
        // Stav exportu do Garminu jde s jednotkou, jinak by se exportovala podruhé.
        val moved = dst.plans().exports(localPlan).single()
        assertEquals("old-2", moved.scheduledWorkoutId)
        assertEquals(localPlan, Wire.json.decodeFromString(ExportRecord.serializer(), moved.json).planId)

        // Uživatel přenesenou jednotku smaže; opakovaná obnova téže zálohy ji nevrátí.
        assertIs<SubmitResult.Accepted>(remove(dst, localPlan, NEW_IDENTITY, "old-1"))
        val before = dst.plans().revisions(localPlan).size
        service(dst, NEW_IDENTITY).restoreBlob(blob)
        assertEquals(listOf("new-1", "old-2"), headIds(dst, localPlan))
        assertEquals(before, dst.plans().revisions(localPlan).size)
    }

    @Test
    fun `newer backup of the old phone adds only what was planned since the previous restore`(): Unit = withJdbcRoomDb { dst ->
        val (first, second) = withJdbcRoomDb { src ->
            val planId = seedOldPhone(src, listOf("old-1"))
            val a = service(src, OLD_IDENTITY).export(pass)
            add(src, planId, OLD_IDENTITY, "old-2")
            a to service(src, OLD_IDENTITY).export(pass)
        }
        val localPlan = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        RoomPlanStore(dst).saveRevision(PlanRevision(localPlan, NEW_IDENTITY, 1, null, NEW_IDENTITY, NOW, emptyList()))
        add(dst, localPlan, NEW_IDENTITY, "new-1")
        service(dst, NEW_IDENTITY).restoreBlob(first)
        assertIs<SubmitResult.Accepted>(remove(dst, localPlan, NEW_IDENTITY, "old-1"))

        service(dst, NEW_IDENTITY).restoreBlob(second)

        assertEquals(listOf("new-1", "old-2"), headIds(dst, localPlan), "old-1 uživatel smazal, old-2 přibyla až v novější záloze")
    }

    @Test
    fun `restoring an older backup into the same phone keeps the newer plan`(): Unit = withJdbcRoomDb { db ->
        val planId = seedOldPhone(db, listOf("sw1"))
        val svc = service(db, OLD_IDENTITY)
        val older = svc.export(pass)
        add(db, planId, OLD_IDENTITY, "sw2")
        remove(db, planId, OLD_IDENTITY, "sw1")
        val revisions = db.plans().allRevisions()

        val summary = svc.restoreBlob(older)

        assertEquals(revisions, db.plans().allRevisions(), "starší záloha nesmí přidat ani změnit žádnou revizi")
        assertEquals(listOf("sw2"), headIds(db, planId))
        assertEquals(0, summary.planRevisions)
        assertFalse(summary.planAdopted)
    }

    @Test
    fun `backup newer than the plan in the phone continues it`(): Unit = withJdbcRoomDb { db ->
        val planId = seedOldPhone(db, listOf("sw1"))
        val newer = withJdbcRoomDb { other ->
            // Tatáž historie (stejné časy vzniku), jen o dvě revize delší.
            seedOldPhone(other, listOf("sw1", "sw2", "sw3"))
            service(other, OLD_IDENTITY).export(pass)
        }
        val summary = service(db, OLD_IDENTITY).restoreBlob(newer)
        assertEquals(2, summary.planRevisions)
        assertEquals(listOf("sw1", "sw2", "sw3"), headIds(db, planId))
        assertEquals(listOf(1L, 2L, 3L, 4L), db.plans().revisions(planId).map { it.revision })
    }

    @Test
    fun `plan that diverged from the backup keeps local changes and gains what the backup added`(): Unit = withJdbcRoomDb { db ->
        val planId = seedOldPhone(db, listOf("common"))
        val backup = withJdbcRoomDb { other ->
            seedOldPhone(other, listOf("common"))
            add(other, planId, OLD_IDENTITY, "backup-1", at = NOW + 10)
            add(other, planId, OLD_IDENTITY, "backup-2", at = NOW + 20)
            service(other, OLD_IDENTITY).export(pass)
        }
        // Místně mezitím: společná jednotka smazána, jiná přidána (revize 3 a 4 se liší od zálohy).
        remove(db, planId, OLD_IDENTITY, "common", at = NOW + 5)
        add(db, planId, OLD_IDENTITY, "local-1", at = NOW + 6)
        val localRevisions = db.plans().revisions(planId)

        service(db, OLD_IDENTITY).restoreBlob(backup)

        assertEquals(localRevisions, db.plans().revisions(planId).take(localRevisions.size), "místní historie se nepřepisuje")
        assertEquals(listOf("local-1", "backup-1", "backup-2"), headIds(db, planId), "smazaná společná jednotka se nevrací")
        assertEquals(localRevisions.size + 1, db.plans().revisions(planId).size, "přibyla právě jedna slučovací revize")
        // Opakování nic nepřidá.
        service(db, OLD_IDENTITY).restoreBlob(backup)
        assertEquals(localRevisions.size + 1, db.plans().revisions(planId).size)
    }

    @Test
    fun `plan from a version 1 backup is shown and editable on a new phone`(): Unit = withJdbcRoomDb { dst ->
        val summary = service(dst, NEW_IDENTITY).restoreBlob(backupFromOldPhone(listOf("sw1", "sw2"), legacy = true))
        assertTrue(summary.planAdopted)
        val shownPlanId = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        assertEquals(listOf("sw1", "sw2"), headIds(dst, shownPlanId))
        assertIs<SubmitResult.Accepted>(add(dst, shownPlanId, NEW_IDENTITY, "sw3"))
    }

    @Test
    fun `plan revision this build cannot read ends the restored plan at the last readable revision`(): Unit = withJdbcRoomDb { dst ->
        val blob = withJdbcRoomDb { src ->
            val planId = seedOldPhone(src, listOf("sw1", "sw2"))
            // Revize 3 nese sport, který tato verze nezná (záloha z novější aplikace).
            val row = src.plans().revisions(planId).last()
            src.plans().replaceRevision(row.copy(json = row.json.replaceFirst("\"RUNNING\"", "\"ROWING\"")))
            service(src, OLD_IDENTITY).export(pass)
        }
        val summary = service(dst, NEW_IDENTITY).restoreBlob(blob)
        assertEquals(1, summary.skipped)
        val shownPlanId = OwnPlan.open(dst, Settings(dst), NEW_IDENTITY, null, NOW)
        assertEquals(listOf("sw1"), headIds(dst, shownPlanId), "plán zůstává čitelný a upravitelný")
        assertIs<SubmitResult.Accepted>(add(dst, shownPlanId, NEW_IDENTITY, "sw9"))
    }
}
