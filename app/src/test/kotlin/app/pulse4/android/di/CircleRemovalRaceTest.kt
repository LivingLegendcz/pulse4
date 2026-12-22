package app.pulse4.android.di

import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Group
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Sixth audit, finding 31: a member removed from a circle got one more batch of the owner's data, because a share
 * plan computed before the removal enqueued its items after the removal had cancelled the member's queue.
 */
class CircleRemovalRaceTest : ConsentWorld() {
    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun open(p: Party, recipient: Party, kind: String) =
        p.db.outbox().all().filter { it.recipient == recipient.id && it.kind == kind && it.state == DeliveryState.QUEUED.name }

    /** Yesterday's sleep of [owner], shared with the circle c1. */
    private fun shareSleepWithCircle(owner: Party, vararg recipients: Party): String {
        val day = today.minusDays(1)
        val startMs = day.atTime(6, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        owner.db.observations().upsert(
            listOf(
                MetricObservation(
                    id = "sleep-${owner.name}", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "sleep-${owner.name}",
                    type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = startMs + 3_600_000L, value = 25_200.0,
                    zoneId = "UTC", localDate = day.toString(), quality = Quality.OK,
                ).toRow(),
            ),
        )
        val g = grant(owner, "grant-${owner.name}", recipients.mapTo(HashSet()) { it.id }, groupId = "c1")
        owner.share.saveGrantWithPolicy(g).getOrThrow()
        return g.id
    }

    @Test
    fun `a plan that runs while the admin removes a member leaves nothing queued for that member`() {
        val admin = adult("admin", 3); val stays = adult("stays", 4); val removed = adult("removed", 5)
        admin.knows(stays, removed)
        val circle = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, stays.id, removed.id), 1L, admins = setOf(admin.id))
        admin.share.saveGroup(circle)
        shareSleepWithCircle(admin, stays, removed)

        // The share worker has read grants and circles and is about to enqueue.
        val inPlan = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        admin.duringPlan = { inPlan.countDown(); goOn.await(WAIT_S, TimeUnit.SECONDS) }
        val plan = thread { admin.share.planAndEnqueue(now + 10) }
        assertTrue(inPlan.await(WAIT_S, TimeUnit.SECONDS), "precondition: the plan reached the day it shares")
        // The admin removes the member on the circles screen meanwhile. It used to finish at once, before the plan
        // enqueued; now it waits for the plan.
        val removal = thread { admin.share.removeMemberFromGroup(circle, removed.id).getOrThrow() }
        removal.join(HEAD_START_MS)
        goOn.countDown()
        plan.join(); removal.join()

        assertTrue(open(admin, stays, Kinds.PROJECTION_UPSERT).isNotEmpty(), "precondition: the plan did enqueue the day")
        assertEquals(emptyList(), open(admin, removed, Kinds.PROJECTION_UPSERT), "nothing waits for the removed member")
        assertTrue(removed.id !in admin.group("c1")!!.members)
    }

    @Test
    fun `a plan that runs while a member takes the circle over leaves nothing queued for the admin that left`() {
        val admin = adult("admin", 3); val heir = adult("heir", 4); val stays = adult("stays", 5)
        admin.knows(heir, stays); heir.knows(admin, stays)
        val circle = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, heir.id, stays.id), 1L, admins = setOf(admin.id))
        admin.share.saveGroup(circle)
        assertIs<Outcome.Applied>(membership(admin, heir, circle, now))
        heir.joinInvited(now)
        admin.share.initiateAdminHandover("c1", heir.id, now + 1).getOrThrow()
        deliver(admin, heir, now + 2)
        assertEquals(heir.id, heir.group("c1")?.pendingAdminHandover?.targetMemberId, "precondition: the offer arrived")
        shareSleepWithCircle(heir, admin, stays)

        val inPlan = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        heir.duringPlan = { inPlan.countDown(); goOn.await(WAIT_S, TimeUnit.SECONDS) }
        val plan = thread { heir.share.planAndEnqueue(now + 10) }
        assertTrue(inPlan.await(WAIT_S, TimeUnit.SECONDS), "precondition: the plan reached the day it shares")
        // Accepting makes the admin that offered the circle leave it.
        val accept = thread { heir.share.acceptAdminHandover("c1", now + 11).getOrThrow() }
        accept.join(HEAD_START_MS)
        goOn.countDown()
        plan.join(); accept.join()

        assertTrue(admin.id !in heir.group("c1")!!.members, "precondition: the former admin left")
        assertTrue(open(heir, stays, Kinds.PROJECTION_UPSERT).isNotEmpty(), "precondition: the plan did enqueue the day")
        assertEquals(emptyList(), open(heir, admin, Kinds.PROJECTION_UPSERT), "nothing waits for the admin that left")
    }

    @Test
    fun `what a running plan queued for a member that a received update dropped is cancelled after the update`() {
        val admin = adult("admin", 3); val me = adult("me", 4); val removed = adult("removed", 5)
        me.knows(admin, removed); admin.knows(me, removed)
        val circle = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, me.id, removed.id), 1L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, me, circle, now))
        me.joinInvited(now)
        val grantId = shareSleepWithCircle(me, admin, removed)

        // The admin's update that drops the member is handled in the receive transaction, without the plan lock.
        assertIs<Outcome.Applied>(membership(admin, me, circle.copy(members = circle.members - removed.id, version = 2L), now + 1))
        // A share plan computed before the update enqueues its item for the member only now.
        fun stale(kind: String, id: String, underGrant: String?) = MessageBuilder(me.id).build(removed.id, kind, "daily", id, 5L, "{}", now + 2).let {
            val e = it.envelope
            OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, underGrant, Wire.encode(it), now + 2)
        }
        me.outbox.enqueue(stale(Kinds.PROJECTION_UPSERT, "2026-12-20", grantId))
        me.outbox.enqueue(stale(Kinds.PROJECTION_REMOVE, "2026-12-19", null))
        assertEquals(1, open(me, removed, Kinds.PROJECTION_UPSERT).size, "precondition")

        // What the transport does right after the receive transaction commits (afterReceive).
        me.share.drainPendingRevokes(now + 3)
        assertEquals(emptyList(), open(me, removed, Kinds.PROJECTION_UPSERT), "the late item is cancelled")
        assertEquals(1, open(me, removed, Kinds.PROJECTION_REMOVE).size, "a removal request still goes out")
        assertEquals("[]", me.settings.getRaw(RecipientRecheck.KEY), "the note is cleared once it was checked")

        // Nothing for the members that stayed is touched.
        me.share.planAndEnqueue(now + 4)
        assertTrue(open(me, admin, Kinds.PROJECTION_UPSERT).isNotEmpty())
        me.share.drainPendingRevokes(now + 5)
        assertTrue(open(me, admin, Kinds.PROJECTION_UPSERT).isNotEmpty())
    }

    private fun waitingForUpdate(p: Party, recipient: Party) =
        p.db.outbox().awaitingPeerUpgrade().filter { it.recipient == recipient.id && it.kind == Kinds.PROJECTION_UPSERT }

    /** What the transport does for a member whose app said it does not know shared days: they wait for its update. */
    private fun parkDaysFor(p: Party, recipient: Party, nowMs: Long): Int =
        p.outbox.parkUnsupported(nowMs) { to, kind -> !(to == recipient.id && kind == Kinds.PROJECTION_UPSERT) }

    /**
     * I-09 met audits 2 and 31: a message whose kind the member's older app does not know waits in the queue until the
     * member updates. The places that cancel what is queued for a dropped member kept their own list of states and did
     * not know this one, so the day went out to the former member once the member updated the app.
     */
    @Test
    fun `a day that waits for the app update of a member the admin removes does not go out after the update`() {
        val admin = adult("admin", 3); val stays = adult("stays", 4); val removed = adult("removed", 5)
        admin.knows(stays, removed)
        val circle = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, stays.id, removed.id), 1L, admins = setOf(admin.id))
        admin.share.saveGroup(circle)
        shareSleepWithCircle(admin, stays, removed)
        admin.share.planAndEnqueue(now + 10)
        assertTrue(open(admin, removed, Kinds.PROJECTION_UPSERT).isNotEmpty(), "precondition: the day is queued for the member")
        assertTrue(parkDaysFor(admin, removed, now + 11) > 0)
        assertTrue(waitingForUpdate(admin, removed).isNotEmpty(), "precondition: the day waits for the member's update")

        admin.share.removeMemberFromGroup(circle, removed.id).getOrThrow()

        assertEquals(emptyList(), waitingForUpdate(admin, removed), "nothing waits for the removed member's update")
        assertEquals(0, admin.outbox.requeueRejectedByPeer(removed.id, setOf(Kinds.PROJECTION_UPSERT), now + 20), "the member updated the app")
        assertEquals(emptyList(), open(admin, removed, Kinds.PROJECTION_UPSERT), "the day does not go out to the removed member")
        assertTrue(open(admin, stays, Kinds.PROJECTION_UPSERT).isNotEmpty(), "the member that stayed is not touched")
    }

    @Test
    fun `a day that waits for the app update of a member that a received update dropped does not go out after the update`() {
        val admin = adult("admin", 3); val me = adult("me", 4); val removed = adult("removed", 5)
        me.knows(admin, removed); admin.knows(me, removed)
        val circle = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, me.id, removed.id), 1L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, me, circle, now))
        me.joinInvited(now)
        val grantId = shareSleepWithCircle(me, admin, removed)
        me.share.planAndEnqueue(now + 1)
        assertTrue(parkDaysFor(me, removed, now + 2) > 0)
        assertTrue(waitingForUpdate(me, removed).isNotEmpty(), "precondition: the day waits for the member's update")

        // The admin's update that drops the member cancels inside the receive transaction.
        assertIs<Outcome.Applied>(membership(admin, me, circle.copy(members = circle.members - removed.id, version = 2L), now + 3))
        assertEquals(emptyList(), waitingForUpdate(me, removed), "nothing waits for the dropped member's update")

        // A share plan computed before the update enqueues its item only now, and the transport parks it as well.
        val late = MessageBuilder(me.id).build(removed.id, Kinds.PROJECTION_UPSERT, "daily", "2026-12-20", 5L, "{}", now + 4).let {
            val e = it.envelope
            OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, grantId, Wire.encode(it), now + 4)
        }
        me.outbox.enqueue(late)
        assertEquals(1, parkDaysFor(me, removed, now + 5))
        assertEquals(listOf(late.eventId), waitingForUpdate(me, removed).map { it.eventId }, "precondition")

        // What the transport does right after the receive transaction commits (afterReceive).
        me.share.drainPendingRevokes(now + 6)

        assertEquals(emptyList(), waitingForUpdate(me, removed), "the late item is cancelled although it only waited for the update")
        assertEquals(0, me.outbox.requeueRejectedByPeer(removed.id, setOf(Kinds.PROJECTION_UPSERT), now + 20), "the member updated the app")
        assertEquals(emptyList(), open(me, removed, Kinds.PROJECTION_UPSERT))
        assertTrue(open(me, admin, Kinds.PROJECTION_UPSERT).isNotEmpty(), "the member that stayed is not touched")
    }

    private companion object {
        const val WAIT_S = 10L
        const val HEAD_START_MS = 400L
    }
}
