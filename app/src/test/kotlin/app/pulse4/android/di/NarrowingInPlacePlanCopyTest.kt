package app.pulse4.android.di

import app.pulse4.sharing.Field
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.SentMarkers
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanPublication
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Zúžení sdílení beze změny id (audit 2026-12, kolo 7, z main) nad kopiemi společných plánů z dávky 2 (A-02).
 * Úklid po zúžení posuzoval jen dny a aktivity podle toho, co příjemci aktivní sdílení ještě dávají; kopii plánu
 * posuzoval jen podle seznamu příjemců zúženého sdílení. To nestačí v obou směrech: plán může tomu, koho jedno sdílení
 * vyřadilo, dál dávat jiné sdílení, a příjemce, který ve sdílení zůstal, mohl o právo k plánu přijít.
 */
class NarrowingInPlacePlanCopyTest {
    private val now = System.currentTimeMillis()
    private val today = LocalDate.now()
    private val plan = "plan-josef"
    private val key = PlanPublication.planKey(plan)

    private fun SharePhone.sent(recipient: String) =
        assertNotNull(db.inbox().sent(recipient, key)).let { SentMarkers.decode(it.version, it.contentHash) }

    @Test
    fun `a plan copy another sharing still gives stays when its viewer is dropped from one sharing`() = SharePhones().use { phones ->
        val josef = PlanPhone(phones.phone("josef", "eva", "tom"))
        val eva = PlanPhone(phones.phone("eva", "josef"))
        josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
        val both = josef.sharing.shareWith(plan, setOf("eva", "tom"), PlanRight.VIEW, today, now).getOrThrow()
        josef.sharing.shareWith(plan, setOf("eva"), PlanRight.VIEW, today, now).getOrThrow()
        assertTrue(deliver(josef, eva, now).isNotEmpty())
        assertEquals(1, eva.collaboration.sharedPlans().size)
        val held = josef.phone.sent("eva")

        // Same id, Eva dropped from the first sharing. The second one still gives her the plan.
        assertTrue(josef.phone.share.saveGrantWithPolicy(both.copy(recipients = setOf("tom"))).isSuccess)

        assertEquals(emptyList(), josef.phone.openTo("eva").map { it.kind }, "Eva keeps her right to the plan, nothing is taken back")
        val after = josef.phone.sent("eva")
        assertEquals(held.contentHash, after.contentHash, "the copy Eva holds was recorded as removed")
        assertTrue(SentMarkers.mayHoldCopy(after))
        josef.phone.share.planAndEnqueue(now + 1_000)
        deliver(josef, eva, now + 1_000)
        assertEquals(listOf("a"), eva.plan("josef").plan.workouts.map { it.id })
        assertEquals(0, josef.phone.share.planAndEnqueue(now + 2_000))
    }

    @Test
    fun `a plan right taken away under the same sharing id withdraws the waiting copy and takes back the delivered one at once`() =
        SharePhones().use { phones ->
            val josef = PlanPhone(phones.phone("josef", "eva", "tom"))
            val eva = PlanPhone(phones.phone("eva", "josef"))
            josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20")))
            // One sharing with data and with the plan, as the sharing editor saves it.
            val grant = ShareGrant(
                "g1", "josef", setOf("eva", "tom"), setOf(Field.WEIGHT), planRights = mapOf(plan to PlanRight.VIEW),
                scope = TimeScope.from(today.minusDays(30)), createdAtMs = 1,
            )
            assertTrue(josef.phone.share.saveGrantWithPolicy(grant).isSuccess)
            assertEquals(2, josef.phone.share.flushPlanNotifications(now))
            assertTrue(deliver(josef, eva, now).isNotEmpty()) // Eva holds the plan
            assertEquals(1, eva.collaboration.sharedPlans().size)
            val waiting = josef.phone.openTo("tom").single { it.kind == Kinds.PLAN_REVISION } // Tom's copy is still in the queue

            // Same id and the same recipients, only the plan is no longer part of the sharing.
            assertTrue(josef.phone.share.saveGrantWithPolicy(grant.copy(planRights = emptyMap())).isSuccess)

            // Before any planning run: the copy in the queue can no longer leave the phone …
            assertEquals(DeliveryState.CANCELLED.name, josef.phone.db.outbox().find(waiting.eventId)!!.state)
            assertTrue(josef.phone.openTo("tom").none { it.kind == Kinds.PLAN_REVISION })
            // … and Eva is asked to remove the copy she holds; until she confirms, the ledger says the removal is on its way.
            val removal = josef.phone.openTo("eva").single()
            assertEquals(Kinds.PROJECTION_REMOVE, removal.kind)
            assertEquals(PlanPublication.PLAN_OBJECT, removal.objectType)
            assertEquals(plan, removal.objectId)
            val queued = josef.phone.sent("eva")
            assertEquals(SentMarkers.REMOVED, queued.contentHash)
            assertEquals(removal.objectVersion, queued.version)
            assertTrue(queued.ackedVersion < queued.version, "a removal that is still on its way reads as confirmed")

            assertEquals(0, josef.phone.share.planAndEnqueue(now + 1_000), "the removals are on their way, nothing more to send")
            deliver(josef, eva, now + 1_000)
            assertEquals(emptyList(), eva.collaboration.sharedPlans())
            assertEquals(0, josef.phone.share.planAndEnqueue(now + 2_000))
        }
}
