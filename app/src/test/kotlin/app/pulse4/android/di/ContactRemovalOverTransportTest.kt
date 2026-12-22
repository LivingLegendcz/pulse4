package app.pulse4.android.di

import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Eighth audit, finding 7: a guardian who deleted the child's contact queued the message that ends the family link
 * and cancelled it in the same call with the rest of the contact's queue. The child's phone kept a verified guardian
 * for good: its requests went unanswered and nothing could release it.
 *
 * The removal keeps that message (and the requests to delete shared data) since batch 1, and the tests next to
 * `ContactRemovalTest` hand the queued message to the other phone's receiver directly. Here the phones are real
 * bridges with the real transport on both sides, after all the batch-2 changes to the removal, the queue and the
 * transport: the message has to leave the phone for somebody who is no contact any more, the child has to act on it,
 * and the guardian's phone has to take the confirmation from a removed contact and only then forget its key.
 */
class ContactRemovalOverTransportTest : CircleBridgeWorld() {
    private fun linked(child: Device, guardian: Device): FamilyLink {
        child.pairedWith(guardian)
        assertTrue(child.share.declareAge(AgeState.MINOR, now))
        assertTrue(guardian.share.declareAge(AgeState.ADULT, now))
        val link = child.share.sendChildFamilyLinkRequest(guardian.contactRow(), now).getOrThrow()
        settle(now, child, guardian)
        assertNotNull(guardian.share.respondFamilyLink(link.id, true, now + 1), "precondition: the guardian accepted the request")
        settle(now + 1, guardian, child)
        assertEquals(FamilyLinkStatus.VERIFIED, child.linkStatus(link), "precondition: the child has a verified guardian")
        assertEquals(FamilyLinkStatus.VERIFIED, guardian.linkStatus(link), "precondition")
        return link
    }

    private fun Device.linkStatus(link: FamilyLink) = share.familyLinks().single { it.id == link.id }.status

    private fun Device.queued(recipient: Device, kind: String) = db.outbox().all().filter { it.recipient == recipient.id && it.kind == kind }

    private fun Device.cleaningUpAfter(other: Device) =
        PendingContactRemovals.decode(settings.getRaw(PendingContactRemovals.KEY)).any { it.identity == other.id }

    @Test
    fun `a guardian who deletes the child's contact ends the family link on the child's phone`() {
        val child = Device("dite", 1); val guardian = Device("rodic", 61)
        val link = linked(child, guardian)

        val summary = guardian.share.deleteContact(child.id, now + 30).getOrThrow()

        assertEquals(1, summary.revokedLinks)
        assertNull(guardian.db.contacts().get(child.id), "the child is no contact of the guardian any more")
        assertEquals(
            listOf(DeliveryState.QUEUED.name), guardian.queued(child, Kinds.FAMILY_LINK_REVOKE).map { it.state },
            "the message that ends the link waits to be sent: ${guardian.outboxSummary(child.id)}",
        )
        assertTrue(guardian.cleaningUpAfter(child), "the child's key is kept while that message waits")

        settle(now + 31, guardian, child)

        assertEquals(FamilyLinkStatus.REVOKED, child.linkStatus(link), "the child still believes it has a verified guardian")
        assertEquals(
            listOf(DeliveryState.ACKED.name), guardian.queued(child, Kinds.FAMILY_LINK_REVOKE).map { it.state },
            "the confirmation of a removed contact was not taken: ${guardian.outboxSummary(child.id)}",
        )
        // The next share run finishes the clean-up: nothing waits for the child, so its key goes.
        guardian.share.planAndEnqueue(now + 60)
        assertFalse(guardian.cleaningUpAfter(child))
        guardian.transport.ensureContactsRegistered()
        assertFalse(guardian.bridge.hasRegisteredContacts(), "the removed child's key stayed in the transport")
    }

    @Test
    fun `nothing else that waited for the deleted child leaves the guardian's phone`() {
        val child = Device("dite", 1); val guardian = Device("rodic", 61)
        val link = linked(child, guardian)
        // Something ordinary waits for the child: yesterday's sleep, shared directly and not sent yet.
        val day = shareSleepTo(guardian, child)
        assertEquals(
            listOf(day to DeliveryState.QUEUED.name), guardian.queued(child, Kinds.PROJECTION_UPSERT).map { it.objectId to it.state },
            "precondition: the day waits for the child",
        )

        guardian.share.deleteContact(child.id, now + 30).getOrThrow()
        settle(now + 31, guardian, child)

        assertEquals(FamilyLinkStatus.REVOKED, child.linkStatus(link))
        assertEquals(emptyList(), child.receivedDailyFrom(guardian), "the guardian's day reached a child it had deleted")
        assertEquals(listOf(DeliveryState.CANCELLED.name), guardian.queued(child, Kinds.PROJECTION_UPSERT).map { it.state })
    }

    /**
     * The audit's second half: nothing ever said the end of a link again. A child whose phone was off for the two
     * weeks the guardian's phone keeps a removed contact's key cannot be told any more: nothing can be encrypted for
     * it. When the two pair again, the child's phone still counts on the guardian; now its first request is answered
     * with the end of the link.
     */
    @Test
    fun `a child that was away while its key was kept is told when it turns to the guardian after a new pairing`() {
        val child = Device("dite", 1); val guardian = Device("rodic", 61)
        val link = linked(child, guardian)
        // The guardian deleted the child's contact more than two weeks ago; the child's phone has been off since.
        val deletedAt = now - PendingContactRemovals.KEEP_KEY_MS - hour
        guardian.share.deleteContact(child.id, deletedAt).getOrThrow()
        guardian.share.planAndEnqueue(now)
        assertFalse(guardian.cleaningUpAfter(child), "precondition: the key was given up")
        assertEquals(
            listOf(DeliveryState.CANCELLED.name), guardian.queued(child, Kinds.FAMILY_LINK_REVOKE).map { it.state },
            "precondition: without the key the message could not go out any more",
        )
        assertEquals(FamilyLinkStatus.VERIFIED, child.linkStatus(link), "precondition: the child was never told")

        // They meet again and the guardian scans the child's code. The child's phone asks its guardian as before.
        guardian.scanQrOf(child)
        guardian.onSameWifiAs(child)
        val wish = ShareGrant(
            id = "grant-of-the-child", ownerId = child.id, recipients = setOf(guardian.id), fields = setOf(Field.SLEEP_DURATION),
            scope = TimeScope.continuousFrom(LocalDate.now(ZoneId.of(child.settings.zoneId)).minusDays(5)), createdAtMs = now,
        )
        assertTrue(child.share.saveGrantWithPolicy(wish).exceptionOrNull() is ConsentPendingException, "precondition: the child's phone asks the guardian")
        settle(now + 1, child, guardian)

        assertEquals(
            FamilyLinkStatus.REVOKED, child.linkStatus(link),
            "the child's phone still counts on a guardian that refuses everything; child's queue: ${child.outboxSummary(guardian.id)}; " +
                "guardian's queue: ${guardian.outboxSummary(child.id)}",
        )
        assertEquals(emptyList(), guardian.share.pendingGuardianInboxNow(), "the former guardian got nothing to decide")
        // The message given up two weeks ago has left the queue since; the one sent now was confirmed.
        assertEquals(
            listOf(DeliveryState.ACKED.name), guardian.queued(child, Kinds.FAMILY_LINK_REVOKE).map { it.state },
            "guardian's queue: ${guardian.outboxSummary(child.id)}",
        )
    }

    /** [owner] shares yesterday's sleep with the contact [recipient]; the day is planned and waits in the queue. */
    private fun shareSleepTo(owner: Device, recipient: Device): String {
        val today = LocalDate.now(ZoneId.of(owner.settings.zoneId))
        val day = today.minusDays(1)
        val startMs = day.atTime(6, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        owner.db.observations().upsert(
            listOf(
                MetricObservation(
                    id = "sleep-${owner.name}", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "sleep-${owner.name}",
                    type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = startMs + hour, value = 25_200.0,
                    zoneId = "UTC", localDate = day.toString(), quality = Quality.OK,
                ).toRow(),
            ),
        )
        val grant = ShareGrant(
            id = "grant-sleep-${owner.name}", ownerId = owner.id, recipients = setOf(recipient.id), fields = setOf(Field.SLEEP_DURATION),
            scope = TimeScope.continuousFrom(today.minusDays(5)), createdAtMs = now,
        )
        owner.share.saveGrantWithPolicy(grant).getOrThrow()
        assertTrue(owner.share.planAndEnqueue(now + 20) > 0, "precondition: the day was planned")
        return day.toString()
    }
}
