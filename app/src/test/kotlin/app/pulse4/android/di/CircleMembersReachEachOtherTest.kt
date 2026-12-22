package app.pulse4.android.di

import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleMerge
import app.pulse4.sync.CircleWire
import app.pulse4.sync.MemberKey
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Review H2-V01: members of a circle reach each other although each of them paired only with the admin. Every
 * device is a real phone of [CircleBridgeWorld]; messages travel through the production send and receive paths.
 */
class CircleMembersReachEachOtherTest : CircleBridgeWorld() {
    private lateinit var groupId: String

    /** Admin pairs (both ways) with Me and with Carl and creates a circle of the three. Me and Carl never met. */
    private fun circleOfThree(): Triple<Device, Device, Device> {
        val admin = Device("spravce", 1)
        val me = Device("ja", 61)
        val carl = Device("karel", 121)
        listOf(admin, me, carl).forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }
        admin.scanQrOf(me); me.scanQrOf(admin)
        admin.scanQrOf(carl); carl.scanQrOf(admin)
        admin.onSameWifiAs(me, carl); me.onSameWifiAs(admin, carl); carl.onSameWifiAs(admin, me)

        // Sixth audit (2): the circle is founded the way the circles screen does it, so its id is bound to the admin
        // and the members' phones take it from the admin's signed history, without a question.
        val circle = admin.share.newCircle("Běžci", setOf(me.id, carl.id))
        groupId = circle.id
        admin.share.saveAndBroadcastGroup(circle)
        admin.pump(now)
        me.processIncoming(); carl.processIncoming()
        assertNotNull(me.share.groups()[groupId], "precondition: the circle reached Me")
        assertNotNull(carl.share.groups()[groupId], "precondition: the circle reached Carl")
        assertTrue(me.share.circleInvitations().isEmpty() && carl.share.circleInvitations().isEmpty(), "nobody was asked")
        return Triple(admin, me, carl)
    }

    private fun shareSleepToCircle(who: Device, at: Long = now): String = shareSleepToCircle(who, groupId, at)

    @Test
    fun `every member of a circle receives what another member shares to the circle`() {
        val (admin, me, carl) = circleOfThree()
        assertEquals(emptyList(), me.share.unpairedRecipients(groupId), "the admin passed Carl's key on to Me")
        assertEquals(admin.id, me.passedOnKeys().getValue(carl.id).vouchedBy)
        assertEquals("karel", me.passedOnKeys().getValue(carl.id).name)

        val day = shareSleepToCircle(me)
        me.pump(now)
        admin.processIncoming(); carl.processIncoming()
        me.processIncoming()

        assertEquals(listOf(day), admin.receivedDailyFrom(me))
        assertEquals(listOf(day), carl.receivedDailyFrom(me), "Me's outbox for Carl: ${me.outboxSummary(carl.id)}")
        assertTrue(me.db.outbox().all().filter { it.recipient == carl.id }.all { it.state == "ACKED" }, me.outboxSummary(carl.id))
    }

    @Test
    fun `a member that only the admin paired with shares back`() {
        val (admin, me, carl) = circleOfThree()
        val day = shareSleepToCircle(carl)
        carl.pump(now)
        admin.processIncoming(); me.processIncoming()
        carl.processIncoming()

        assertEquals(listOf(day), me.receivedDailyFrom(carl), "Carl's outbox for Me: ${carl.outboxSummary(me.id)}")
        assertEquals(listOf(day), admin.receivedDailyFrom(carl))
    }

    @Test
    fun `a member removed from the circle gets nothing more and is no longer heard`() {
        val (admin, me, carl) = circleOfThree()
        shareSleepToCircle(me)
        me.pump(now)
        carl.processIncoming(); me.processIncoming()

        admin.share.removeMemberFromGroup(admin.share.groups().getValue(groupId), carl.id).getOrThrow()
        admin.pump(now + 1)
        me.processIncoming(); carl.processIncoming()
        assertFalse(carl.id in me.share.groups().getValue(groupId).members, "precondition: Me took the removal")

        // A new day of Me goes to the admin only.
        val nextDay = LocalDate.now(ZoneId.of(me.settings.zoneId)).toString()
        val startMs = LocalDate.parse(nextDay).atTime(1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        me.db.observations().upsert(
            listOf(
                MetricObservation(
                    id = "sleep-2", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "sleep-2",
                    type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = startMs + hour, value = 20_000.0,
                    zoneId = "UTC", localDate = nextDay, quality = Quality.OK,
                ).toRow(),
            ),
        )
        me.share.planAndEnqueue(now + 2)
        assertTrue(me.db.outbox().all().none { it.recipient == carl.id && it.kind == "projection.upsert" && it.objectId == nextDay }, me.outboxSummary(carl.id))

        // Carl is no longer a member: what it sends now is not taken (only the removal of what it shared would be).
        val carlUpsert = app.pulse4.sync.MessageBuilder(carl.id).build(
            me.id, app.pulse4.sync.Kinds.PROJECTION_UPSERT, "daily", nextDay, 9, "{\"sleep\":1}", now + 3,
        )
        val rx = app.pulse4.sync.Receiver(me.id, app.pulse4.android.data.RoomReceiverStore(me.db), app.pulse4.sync.BuiltInHandlers.all(), { _, _ -> })
        val outcome = rx.receive(carl.id, app.pulse4.sync.Wire.encode(carlUpsert), now + 3)
        assertEquals(app.pulse4.sync.RejectReason.UNKNOWN_CONTACT, assertIs<app.pulse4.sync.Outcome.Rejected>(outcome).reason)
        assertEquals(app.pulse4.sync.Kinds.circleCleanup, app.pulse4.android.data.RoomReceiverStore(me.db).kindsFromCircleMember(carl.id, me.id))
    }

    @Test
    fun `a circle made before keys were passed on gets them with the admin's next share run`() {
        val (admin, me, carl) = circleOfThree()
        // As if the circle had come from a release without keys: nobody knows anybody's key, nothing was sent.
        me.settings.put(CircleMemberKeys.KEY, "[]")
        carl.settings.put(CircleMemberKeys.KEY, "[]")
        admin.settings.put(CircleKeyring.KEYS_SENT_KEY, "{}")
        assertEquals(listOf(carl.id), me.share.unpairedRecipients(groupId))

        admin.share.planAndEnqueue(now + 1)
        admin.pump(now + 1)
        me.processIncoming(); carl.processIncoming()

        assertEquals(emptyList(), me.share.unpairedRecipients(groupId))
        assertEquals(emptyList(), carl.share.unpairedRecipients(groupId))
        // The next run sends nothing again: the keys did not change.
        val queued = admin.db.outbox().all().size
        admin.share.planAndEnqueue(now + 2)
        assertEquals(queued, admin.db.outbox().all().size)
    }

    @Test
    fun `only an admin vouches and only for a key that belongs to the member`() {
        val (admin, me, carl) = circleOfThree()
        val stranger = Device("cizi", 181)
        me.settings.put(CircleMemberKeys.KEY, "[]")
        val group = me.share.groups().getValue(groupId)
        fun payload(keys: Map<String, MemberKey>) = CircleWire.encode(group, CircleMerge.unchanged(group), keys)

        // Carl is a plain member: it cannot vouch for anybody.
        assertEquals(0, me.share.circleKeys.importFrom(me.id, carl.id, group, payload(mapOf(admin.id to MemberKey(admin.info.publicKeyB64))), now))
        // The admin cannot pass a stranger's key off as Carl's, nor vouch for someone outside the circle.
        assertEquals(0, me.share.circleKeys.importFrom(me.id, admin.id, group, payload(mapOf(carl.id to MemberKey(stranger.info.publicKeyB64))), now))
        assertEquals(0, me.share.circleKeys.importFrom(me.id, admin.id, group, payload(mapOf(stranger.id to MemberKey(stranger.info.publicKeyB64))), now))
        assertTrue(me.passedOnKeys().isEmpty())
        assertEquals(1, me.share.circleKeys.importFrom(me.id, admin.id, group, payload(mapOf(carl.id to MemberKey(carl.info.publicKeyB64, "Karel"))), now))

        // An invited member (a minor waiting for its guardian) is not passed on until it joins.
        val withInvited = admin.share.groups().getValue(groupId).let { it.copy(members = it.members + stranger.id, invited = setOf(stranger.id)) }
        admin.scanQrOf(stranger)
        assertEquals(setOf(me.id, carl.id), admin.share.circleKeys.vouchable(withInvited, admin.id).keys)
        assertEquals(setOf(me.id, carl.id, stranger.id), admin.share.circleKeys.vouchable(withInvited.copy(invited = emptySet()), admin.id).keys)
        assertTrue(me.share.circleKeys.vouchable(group, me.id).isEmpty(), "a plain member passes nothing on")
    }

    @Test
    fun `a member added back after its phone dropped what the others shared gets it again`() {
        val (admin, me, carl) = circleOfThree()
        val day = shareSleepToCircle(me)
        me.pump(now)
        admin.processIncoming(); carl.processIncoming()
        me.processIncoming()
        assertEquals(listOf(day), carl.receivedDailyFrom(me), "precondition: Carl got Me's day")

        // The admin removes Carl. Me is away and takes the update only later.
        admin.share.removeMemberFromGroup(admin.share.groups().getValue(groupId), carl.id).getOrThrow()
        admin.pump(now + 1)
        carl.processIncoming()
        // Two weeks later Carl's phone drops Me's key and what Me shared with it (they share no circle any more).
        val day15 = 15 * 24 * hour
        carl.share.planAndEnqueue(now + 2)
        carl.share.planAndEnqueue(now + 2 + day15)
        assertEquals(emptyList(), carl.receivedDailyFrom(me), "precondition: Carl's phone dropped Me's data with Me's key")

        // The admin adds Carl back; Me takes the removal and the return together and keeps sharing with Carl.
        val back = now + 3 + day15
        admin.share.addMemberToGroup(groupId, carl.id).getOrThrow()
        admin.pump(back)
        carl.processIncoming(); me.processIncoming()
        val narrowed = me.share.grants().single { it.id == "grant-sleep-${me.name}" }
        me.share.saveGrantWithPolicy(narrowed.copy(recipients = narrowed.recipients + carl.id)).getOrThrow()
        me.share.planAndEnqueue(back + 1)
        carl.pump(back + 1)
        me.pump(back + 1)
        carl.processIncoming()

        assertEquals(listOf(day), carl.receivedDailyFrom(me), "Carl is a member again; Me's outbox for Carl: ${me.outboxSummary(carl.id)}")
    }
}
