package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sync.CapabilityExchange
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review H2-V01 together with I-09: members of a circle that never paired with each other still tell each other what
 * their apps understand. What one shares with the circle goes to the other one directly, so a message of a kind the
 * other one's app does not know yet has to wait for that app's update, exactly as it does for a contact. Without
 * the exchange such a message was sent again and again to a phone that silently dropped it, until it expired.
 *
 * Every device is a real phone of [CircleBridgeWorld]: the announcements pass the production receiver, which takes
 * from such a member only the kinds of [Kinds.circleScoped].
 */
class CircleMembersCapabilitiesFlowTest : CircleBridgeWorld() {
    private lateinit var groupId: String

    /** The admin pairs with Me and with Carl and founds a circle of the three; Me and Carl never meet. */
    private fun circleOfThree(): Triple<Device, Device, Device> {
        val admin = Device("spravce", 1)
        val me = Device("ja", 61)
        val carl = Device("karel", 121)
        listOf(admin, me, carl).forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }
        admin.scanQrOf(me); me.scanQrOf(admin)
        admin.scanQrOf(carl); carl.scanQrOf(admin)
        admin.onSameWifiAs(me, carl); me.onSameWifiAs(admin, carl); carl.onSameWifiAs(admin, me)
        val circle = admin.share.newCircle("Běžci", setOf(me.id, carl.id))
        groupId = circle.id
        admin.share.saveAndBroadcastGroup(circle)
        admin.pump(now)
        me.processIncoming(); carl.processIncoming()
        assertNotNull(me.share.groups()[groupId], "precondition: the circle reached Me")
        assertNotNull(carl.share.groups()[groupId], "precondition: the circle reached Carl")
        assertEquals(emptyList(), me.share.unpairedRecipients(groupId), "precondition: the admin passed Carl's key on to Me")
        assertEquals(emptyList(), carl.share.unpairedRecipients(groupId))
        return Triple(admin, me, carl)
    }

    private fun Device.announcementsTo(other: Device) =
        db.outbox().all().filter { it.kind == Kinds.CAPABILITIES && it.recipient == other.id }.map { it.state }

    private fun Device.knowsOf(other: Device, kind: String): Boolean? = transport.capabilities.book.supports(other.id, kind)

    @Test
    fun `members that only the admin paired with tell each other what their apps understand`() {
        val (admin, me, carl) = circleOfThree()
        settle(now + 1, admin, me, carl)

        assertEquals(listOf(DeliveryState.ACKED.name), me.announcementsTo(carl), me.outboxSummary(carl.id))
        assertEquals(listOf(DeliveryState.ACKED.name), carl.announcementsTo(me), carl.outboxSummary(me.id))
        assertEquals(true, me.knowsOf(carl, Kinds.PROJECTION_UPSERT))
        assertEquals(true, carl.knowsOf(me, Kinds.PROJECTION_UPSERT))
        assertEquals(true, me.knowsOf(admin, Kinds.PROJECTION_UPSERT), "and the contact as before")
        assertNull(me.db.contacts().get(carl.id), "they are still no contacts")
        assertNull(carl.db.contacts().get(me.id))

        // Once told, nobody is told again.
        settle(now + hour, admin, me, carl)
        assertEquals(1, me.announcementsTo(carl).size)
        assertEquals(1, carl.announcementsTo(me).size)
    }

    @Test
    fun `what a member's app does not understand yet waits for its update and reaches it then`() {
        val (admin, me, carl) = circleOfThree()
        settle(now + 1, admin, me, carl)

        // Carl's phone runs a version that knows circles but takes no shared days yet: that is what it announces.
        val older = CapabilityExchange.own(setOf(Kinds.MEMBERSHIP_UPDATE, Kinds.PROJECTION_REMOVE))
        carl.outbox.enqueue(CapabilityExchange.outboxItem(MessageBuilder(carl.id), me.id, older, seen = null, nowMs = now + hour, version = now + hour))
        carl.sendTo(now + hour, me)
        assertEquals(false, me.knowsOf(carl, Kinds.PROJECTION_UPSERT), "precondition: Me took the announcement. ${carl.outboxSummary(me.id)}")

        // Me shares last night's sleep with the circle. The admin gets it; Carl's copy does not leave the phone.
        val day = shareSleepToCircle(me, groupId, now + hour + 1)
        me.pump(now + hour + 2)
        admin.processIncoming(); carl.processIncoming()
        assertEquals(listOf(day), admin.receivedDailyFrom(me))
        assertEquals(emptyList(), carl.receivedDailyFrom(me))
        val waiting = me.db.outbox().awaitingPeerUpgrade()
        assertEquals(listOf(Triple(carl.id, Kinds.PROJECTION_UPSERT, day)), waiting.map { Triple(it.recipient, it.kind, it.objectId) }, me.outboxSummary(carl.id))

        // Carl updates the app. It announces what it understands now, and the day that waited goes out to him.
        settle(now + 2 * hour, admin, me, carl)
        assertEquals(true, me.knowsOf(carl, Kinds.PROJECTION_UPSERT))
        assertEquals(listOf(day), carl.receivedDailyFrom(me), "Me's outbox for Carl: ${me.outboxSummary(carl.id)}")
        assertEquals(emptyList(), me.db.outbox().awaitingPeerUpgrade().map { it.eventId })
    }
}
