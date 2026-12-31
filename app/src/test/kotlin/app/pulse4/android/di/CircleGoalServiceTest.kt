package app.pulse4.android.di

import app.pulse4.android.data.GrantRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.CircleGoal
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import app.pulse4.sync.CircleGoalSport
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import app.pulse4.ui.CircleGoalProgress.State
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shared goal of a circle between phones, over real databases, outbox and receiver. */
class CircleGoalServiceTest {
    private val phones = SharePhones()
    private val now = System.currentTimeMillis()
    private val day = 24 * 3_600_000L

    @AfterTest
    fun tearDown() = phones.close()

    private inner class Side(val phone: SharePhone) {
        val asked = ArrayList<Pair<String, Category>>()
        val goals = CircleGoalService(
            { phone.db }, phone.settings, phone.outbox, { phone.self }, { phone.share.effectiveGrants() },
            { self, group, at -> phone.share.consent.mayBroadcastGroup(self, group, at) },
            askFor = { circle, category -> asked += circle to category },
        )
        private val receiver = Receiver(
            phone.self, RoomReceiverStore(phone.db), goals.handlers(), AckSink { from, ack -> phone.outbox.onAck(from, ack) },
        )

        fun put(group: Group) = phone.db.grants().upsertGroup(GroupRow(group.id, group.version, Wire.json.encodeToString(Group.serializer(), group)))
        fun waiting(at: Long = now) = phone.outbox.due(at).filter { it.kind == Kinds.CIRCLE_GOAL }.map { it.recipient }.sorted()
        fun km() = goals.goalOf(CIRCLE)?.let { it.target / 1000 }
        fun set(km: Long, at: Long) =
            goals.set(CIRCLE, CircleGoalMetric.DISTANCE, CircleGoalSport.ALL, CircleGoalPeriod.WEEK, km * 1000, at)

        fun sendTo(other: Side, at: Long): List<Outcome> = phone.outbox.due(at, recipient = other.phone.self).map { item ->
            phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, at)
            other.receiver.receive(phone.self, item.wire, at).also { o -> o.ack?.let { receiver.receive(other.phone.self, Wire.encode(it), at) } }
        }
    }

    private fun circle(vararg members: String, admins: Set<String> = setOf("alice"), version: Long = 1) =
        Group(CIRCLE, "Rodina", ownerId = "alice", adminId = admins.first(), members = members.toSet(), version = version, admins = admins)

    private fun three(admins: Set<String> = setOf("alice")): Triple<Side, Side, Side> {
        val ids = listOf("alice", "bob", "carl")
        val sides = ids.map { id -> Side(phones.phone(id, *(ids - id).toTypedArray())).also { it.put(circle("alice", "bob", "carl", admins = admins)) } }
        return Triple(sides[0], sides[1], sides[2])
    }

    private fun shareActivities(side: Side, vararg to: String) = share(side, Field.ACT_SUMMARY, *to)

    private fun share(side: Side, field: Field, vararg to: String) {
        val grant = ShareGrant(
            "g-${side.phone.self}", side.phone.self, to.toSet(), setOf(field),
            scope = TimeScope.from(side.phone.today.minusDays(60)), groupId = CIRCLE, createdAtMs = 1,
        )
        side.phone.db.grants().upsert(GrantRow(grant.id, false, Wire.json.encodeToString(ShareGrant.serializer(), grant)))
    }

    @Test
    fun `members get the goal, every change and the end, each once`() {
        val (alice, bob, carl) = three()
        assertTrue(alice.set(100, now).isSuccess)
        assertEquals(listOf("bob", "carl"), alice.waiting())
        assertIs<Outcome.Applied>(alice.sendTo(bob, now).single())
        alice.sendTo(carl, now)
        assertEquals(100L, bob.km())
        assertEquals(100L, carl.km())

        alice.goals.maintain(now + 30 * day)
        assertTrue(alice.waiting(now + 30 * day).isEmpty(), "a confirmed goal is not sent again")

        alice.set(50, now + 1)
        alice.sendTo(bob, now + 1)
        assertEquals(50L, bob.km())
        bob.goals.maintain(now + 2)
        assertTrue(bob.waiting().isEmpty(), "a member does not pass the goal on")

        assertTrue(alice.goals.end(CIRCLE, now + 3).isSuccess)
        assertNull(alice.goals.goalOf(CIRCLE))
        alice.sendTo(bob, now + 3)
        assertNull(bob.goals.goalOf(CIRCLE))
    }

    @Test
    fun `older message arriving late brings nothing back`() {
        val (alice, bob, _) = three()
        alice.set(100, now)
        val old = alice.phone.outbox.due(now, recipient = "bob").single()
        alice.goals.end(CIRCLE, now + 1)
        alice.sendTo(bob, now + 1)
        val stale = assertNotNull(CircleGoal.parse(Wire.decode(old.wire)!!.payload))
        assertEquals(HandlerResult.Stale, bob.goals.receive("alice", "bob", stale, now + 2))
        assertNull(bob.goals.goalOf(CIRCLE))
    }

    @Test
    fun `only an admin sets the goal and only an admin is believed`() {
        val (alice, bob, carl) = three()
        assertFalse(bob.goals.canManage("bob", circle("alice", "bob", "carl")))
        assertTrue(bob.set(5, now).isFailure)
        // A changed app that thinks it is an admin.
        bob.put(circle("alice", "bob", "carl", admins = setOf("bob")))
        assertTrue(bob.set(5, now).isSuccess)
        assertIs<Outcome.Rejected>(bob.sendTo(carl, now).single())
        assertNull(carl.goals.goalOf(CIRCLE))
        alice.set(100, now + 1)
        val huge = alice.goals.goalOf(CIRCLE)!!.copy(rev = Long.MAX_VALUE)
        assertIs<HandlerResult.Rejected>(carl.goals.receive("alice", "carl", huge, now))
        assertIs<HandlerResult.Rejected>(carl.goals.receive("alice", "carl", huge.copy(circleId = "other", rev = now), now))
    }

    @Test
    fun `removed member forgets the goal and gets it again after return`() {
        val (alice, bob, _) = three()
        alice.set(100, now)
        alice.sendTo(bob, now)
        listOf(alice, bob).forEach { it.put(circle("alice", "carl", version = 2)) }
        alice.goals.maintain(now + 1)
        bob.goals.maintain(now + 1)
        assertNull(bob.goals.goalOf(CIRCLE))

        listOf(alice, bob).forEach { it.put(circle("alice", "bob", "carl", version = 3)) }
        alice.goals.maintain(now + 2)
        alice.sendTo(bob, now + 2)
        assertEquals(100L, bob.km())
    }

    @Test
    fun `invited member gets the goal only after joining`() {
        val (alice, _, _) = three()
        alice.put(circle("alice", "bob", "carl").copy(invited = setOf("bob")))
        alice.set(100, now)
        assertEquals(listOf("carl"), alice.waiting())
        alice.put(circle("alice", "bob", "carl"))
        alice.goals.maintain(now + 1)
        assertTrue("bob" in alice.waiting())
    }

    @Test
    fun `another admin takes the goal over when its author leaves`() {
        val (alice, bob, carl) = three(admins = setOf("alice", "bob"))
        alice.set(100, now)
        alice.sendTo(bob, now)
        alice.sendTo(carl, now)
        bob.goals.maintain(now + 1)
        assertTrue(bob.waiting().isEmpty(), "while the author is an admin, the others stay quiet")

        listOf(bob, carl).forEach { it.put(circle("bob", "carl", "dana", admins = setOf("bob"), version = 2)) }
        bob.phone.pairWith("dana")
        bob.goals.maintain(now + 2)
        assertEquals(listOf("carl", "dana"), bob.waiting())
        bob.sendTo(carl, now + 2)
        assertEquals(100L, carl.km())
        assertTrue(bob.set(60, now + 3).isSuccess)
        bob.sendTo(carl, now + 3)
        assertEquals(60L, carl.km())
    }

    @Test
    fun `older app gets the goal after its update and a lost one is repeated`() {
        val (alice, _, _) = three()
        alice.set(100, now)
        alice.phone.ackAllTo("bob", now, Ack.Status.REJECTED, "UNKNOWN_SCHEMA")
        alice.phone.ackAllTo("carl", now, Ack.Status.REJECTED, "NOT_PERMITTED")
        alice.goals.maintain(now + 1)
        assertTrue(alice.waiting().isEmpty())
        alice.goals.maintain(now + 2 * day)
        assertEquals(listOf("carl"), alice.waiting(now + 2 * day), "the app that does not know goals waits for its update")
        alice.phone.outbox.requeueRejectedByPeer("bob", setOf(Kinds.CIRCLE_GOAL), now + 3 * day)
        assertEquals(listOf("bob", "carl"), alice.waiting(now + 3 * day))
    }

    @Test
    fun `own activities count only when the circle gets them`() {
        val (alice, _, _) = three()
        alice.set(100, now)
        alice.phone.putActivity("run", now)
        val group = circle("alice", "bob", "carl")
        fun mine() = alice.goals.progress("alice", group, emptyList(), alice.phone.today)!!
        assertEquals(State.NOT_SHARING, mine().members.first().state)
        assertEquals(0.0, mine().total)
        shareActivities(alice, "stranger")
        assertEquals(State.NOT_SHARING, mine().members.first().state, "nobody of the circle gets them")
        shareActivities(alice, "bob")
        assertEquals(5_000.0, mine().total)
        assertEquals(State.COUNTED, mine().members.first().state)
    }

    @Test
    fun `a time goal counts the duration, also from a member with an older version`() {
        val (alice, _, _) = three()
        val today = alice.phone.today
        alice.goals.set(CIRCLE, CircleGoalMetric.TIME, CircleGoalSport.ALL, CircleGoalPeriod.WEEK, 36_000, now)
        val received = listOf("garmin-9" to 240.0, "fit-9" to 3000.0).map { (id, moving) ->
            ReceivedRow("bob", "activity", id, 1, """{"activityId":"$id","sport":"STRENGTH","localDate":"$today","totalTimeS":3600.0,"movingTimeS":$moving}""")
        }
        assertEquals(6600.0, alice.goals.progress("alice", circle("alice", "bob", "carl"), received, today)!!.total)
    }

    @Test
    fun `steps count for whoever sends them, others are named as not sending`() {
        val (alice, _, _) = three()
        val today = alice.phone.today
        assertTrue(alice.goals.set(CIRCLE, CircleGoalMetric.STEPS, CircleGoalSport.RUNNING, CircleGoalPeriod.WEEK, 100_000, now).isSuccess)
        assertEquals(CircleGoalSport.ALL, alice.goals.goalOf(CIRCLE)!!.sport)
        assertEquals(listOf(CIRCLE to Category.STEPS), alice.asked)
        alice.phone.db.observations().upsert(
            listOf(Provider.GARMIN_PERSONAL to 9_000.0, Provider.WITHINGS_API to 8_000.0).map { (provider, count) ->
                MetricObservation("$provider", provider, "acc", null, MetricType.STEPS, now, now, count, "UTC", today.toString()).toRow()
            },
        )
        fun day(author: String, fields: String) =
            ReceivedRow(author, "daily", "$today", 1, """{"ownerId":"$author","grantId":"g","date":"$today","fields":{$fields},"producedAtMs":1}""")
        val received = listOf(day("bob", """"STEPS_DAILY":4000.0"""), day("carl", """"HRV_DAILY":50.0"""), day("stranger", """"STEPS_DAILY":4000.0"""))
        fun progress() = alice.goals.progress("alice", circle("alice", "bob", "carl"), received, today)!!
        assertEquals(listOf(State.NOT_SHARING, State.COUNTED, State.NOT_SHARING), progress().members.map { it.state })
        share(alice, Field.STEPS_DAILY, "bob")
        assertEquals(13_000.0, progress().total)
    }

    @Test
    fun `received activities count for members only, legs of a multisport not twice`() {
        val (alice, _, _) = three()
        alice.set(100, now)
        val today = alice.phone.today
        fun row(author: String, id: String, body: String) = ReceivedRow(author, "activity", id, 1, """{"activityId":"$id","sport":"RUNNING","localDate":"$today"$body}""")
        val received = listOf(
            row("bob", "a", ""","totalTimeS":1800.0,"distanceM":7000.0,"route":[{"lat":50.0,"lon":14.0}]"""),
            row("bob", "garmin-1-s1", ""","totalTimeS":600.0,"distanceM":3000.0"""),
            row("carl", "b", ""), // only the route is shared, no summary
            row("stranger", "c", ""","totalTimeS":600.0,"distanceM":9000.0"""),
            ReceivedRow("bob", "activity", "broken", 1, "{"),
        )
        val p = alice.goals.progress("alice", circle("alice", "bob", "carl"), received, today)!!
        assertEquals(7_000.0, p.total)
        assertEquals(listOf("alice" to State.NOT_SHARING, "bob" to State.COUNTED, "carl" to State.NOT_SHARING), p.members.map { it.id to it.state })
    }

    @Test
    fun `child cannot set a goal in a circle its guardian did not approve`() {
        val kid = Side(phones.phone("kid", "bob"))
        kid.phone.share.declareAge(AgeState.MINOR, now)
        val own = Group(CIRCLE, "Kamarádi", ownerId = "kid", adminId = "kid", members = setOf("kid", "bob"), version = 1, admins = setOf("kid"))
        kid.put(own)
        assertEquals(kid.phone.share.consent.mayBroadcastGroup("kid", own, now), kid.goals.canManage("kid", own))
        assertFalse(kid.goals.canManage("kid", own))
        assertTrue(kid.set(100, now).isFailure)
        assertTrue(kid.waiting().isEmpty())
    }

    @Test
    fun `goal follows a change of identity`() {
        val (alice, bob, _) = three()
        alice.set(100, now)
        alice.sendTo(bob, now)
        val received = CircleGoalService.TYPE.decode(CircleGoalService.TYPE.remap(bob.phone.settings.getRaw(CircleGoalService.KEY), "alice", "alice2", own = false))
        assertEquals("alice2", received?.notes?.get(CIRCLE)?.from)
        val raw = alice.phone.settings.getRaw(CircleGoalService.KEY)
        assertEquals(setOf("carl"), CircleGoalService.TYPE.decode(CircleGoalService.TYPE.remap(raw, "bob", "bob2", own = false))?.notes?.get(CIRCLE)?.sent?.keys)
        assertEquals(emptySet(), CircleGoalService.TYPE.decode(CircleGoalService.TYPE.remap(raw, "alice", "alice2", own = true))?.notes?.get(CIRCLE)?.sent?.keys)
        assertNull(CircleGoalService.TYPE.remap(raw, "nobody", "other", own = false))
    }

    private companion object {
        const val CIRCLE = "circle-1"
    }
}
