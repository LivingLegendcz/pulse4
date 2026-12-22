package app.pulse4.android.di

import app.pulse4.android.data.CircleCharterStore
import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.IdentityAliasStore
import app.pulse4.android.data.toRow
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.notify.RecordingPoster
import app.pulse4.android.notify.withFamilyNotices
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.android.ui.CircleDrafts
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Sport
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdmissions
import app.pulse4.sharing.Field
import app.pulse4.sharing.IdentityChangeKind
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import app.pulse4.ui.RequestKind
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review I-01 / G-01 together with what batch 2 added to circles: the signed admin history (sixth audit, 2), members
 * that only the admin paired with (review H2-V01) and messages that wait for a contact's update (review I-09). A
 * change of key, or a move to a new phone, has to leave all of it working.
 */
internal class IdentityCirclesFlowTest : IdentityWorld() {
    private val delivered = HashSet<String>()

    private fun adults(vararg phones: Phone) = phones.forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    /** Everything the phones have for each other is delivered, with the answers, until nobody has anything left. */
    private fun settle(at: Long, vararg phones: Phone) {
        var rounds = 0
        do {
            var moved = 0
            for (from in phones) for (to in phones) if (from !== to) moved += passOn(from, to, at)
            check(++rounds < SETTLE_ROUNDS * 4) { "the phones never stop talking" }
        } while (moved > 0)
    }

    /** What [from] has for [to] and did not deliver yet, with the answers; the number of messages. */
    private fun passOn(from: Phone, to: Phone, at: Long): Int {
        val items = from.outbox.due(at).filter { it.recipient == to.id && delivered.add(it.eventId) }
        for (item in items) {
            val out = to.receiver.receive(from.id, item.wire, at)
            out.ack?.let { ack -> from.outbox.onAck(to.id, Wire.json.decodeFromString(Ack.serializer(), ack.payload)) }
        }
        return items.size
    }

    private fun Phone.passedOn(): Map<String, CircleMemberKey> = CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).associateBy { it.identity }

    /** One night of sleep on [day], so that a share run has something to send. */
    private fun Phone.slept(day: LocalDate) {
        val startMs = day.atTime(1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        db.observations().upsert(
            listOf(
                MetricObservation(
                    id = "sleep-$name-$day", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "sleep-$name-$day",
                    type = MetricType.SLEEP_DURATION, startUtcMs = startMs, endUtcMs = startMs + 3_600_000L, value = 25_200.0,
                    zoneId = "UTC", localDate = day.toString(), quality = Quality.OK,
                ).toRow(),
            ),
        )
    }

    private fun Phone.dailyFrom(author: String): List<String> = db.inbox().objectsNow("daily").filter { it.author == author }.map { it.objectId }.sorted()

    /** Settings of [phone] that still name [identity] anywhere in their value or key. */
    private fun settingsNaming(phone: Phone, identity: String): Set<String> =
        phone.db.settings().allNow().filter { identity in it.value || identity in it.key }.mapTo(HashSet()) { it.key }

    /** The admin pairs with Mia and with Petr and founds a circle of the three; Mia and Petr never meet. */
    private inner class Trio {
        val admin = Phone("Admin", 1)
        val mia = Phone("Mia", 2)
        val petr = Phone("Petr", 3)
        val circleId: String
        val firstDay: LocalDate = today.minusDays(2)

        init {
            adults(admin, mia, petr)
            admin.knows(mia, petr); mia.knows(admin); petr.knows(admin)
            val circle = admin.share.newCircle("Run", setOf(mia.id, petr.id))
            circleId = circle.id
            admin.share.saveAndBroadcastGroup(circle)
            settle(now + 1, admin, mia, petr)
            assertEquals(emptyList(), mia.share.unpairedRecipients(circleId), "precondition: the admin passed Petr's key on to Mia")
            assertEquals(emptyList(), petr.share.unpairedRecipients(circleId))
            // Both share their sleep with the whole circle.
            mia.slept(firstDay); petr.slept(firstDay)
            mia.share.saveGrantWithPolicy(grant(mia, "g-mia", setOf(admin.id, petr.id), circleId)).getOrThrow()
            petr.share.saveGrantWithPolicy(grant(petr, "g-petr", setOf(admin.id, mia.id), circleId)).getOrThrow()
            assertTrue(mia.share.planAndEnqueue(now + 2) > 0)
            assertTrue(petr.share.planAndEnqueue(now + 2) > 0)
            settle(now + 3, admin, mia, petr)
            assertEquals(listOf(firstDay.toString()), petr.dailyFrom(mia.id), "precondition: Petr holds what Mia shared")
            assertEquals(listOf(firstDay.toString()), mia.dailyFrom(petr.id))
        }
    }

    @Test
    fun `a circle stays provable when its only admin changes its key`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val carol = Phone("Carol", 3)
        adults(alice, bob, carol)
        alice.knows(bob); bob.knows(alice)
        val run = alice.share.newCircle("Run", setOf(bob.id))
        alice.share.saveAndBroadcastGroup(run)
        settle(now + 1, alice, bob)
        assertTrue(bob.share.charters.verified(bob.share.groups().getValue(run.id)), "precondition: Bob took the circle on its signed history")
        val oldAlice = alice.id

        val progress = alice.identity.startRotation(now + 10).getOrThrow()
        val newAlice = progress.newId
        settle(now + 11, alice, bob)
        assertEquals(newAlice, bob.share.groups().getValue(run.id).adminId)
        assertTrue(alice.identity.requestSwitch(force = false))
        assertTrue(alice.restart(now + 20))
        assertEquals(newAlice, alice.id)

        // The old key's last act: the history now leads from the founder to the new identity, for anybody to check.
        val mine = alice.share.groups().getValue(run.id)
        val charter = assertNotNull(alice.share.charters.charter(run.id))
        assertTrue(CircleAdmissions.proves(run.id, newAlice, charter, CharterSignatures()))
        assertFalse(CircleAdmissions.proves(run.id, oldAlice, charter, CharterSignatures()))
        assertTrue(alice.share.charters.verified(mine))
        assertEquals(
            setOf(IdentityAliasStore.KEY, IdentityService.ROTATION_KEY, CircleCharterStore.KEY),
            settingsNaming(alice, oldAlice),
            "only the records of the change itself and the signed history still name the old identity",
        )

        // The members get it with the circle the new identity sends after the switch.
        alice.share.planAndEnqueue(now + 21)
        settle(now + 22, alice, bob)
        assertTrue(bob.share.charters.verified(bob.share.groups().getValue(run.id)), "Bob can prove the admin of his circle again")
        assertEquals(setOf(IdentityAliasStore.KEY, CircleCharterStore.KEY), settingsNaming(bob, oldAlice))

        // Somebody who never saw the old identity takes the circle from the new one without a question.
        alice.knows(carol); carol.knows(alice)
        alice.share.addMemberToGroup(run.id, carol.id).getOrThrow()
        settle(now + 30, alice, bob, carol)
        assertEquals(emptyList(), carol.share.circleInvitations(), "nothing to ask: the history proves the sender")
        val atCarol = carol.share.groups().getValue(run.id)
        assertEquals(newAlice, atCarol.adminId)
        assertTrue(carol.share.charters.verified(atCarol))

        // And the new identity keeps signing: its promotion of Bob is proven on a phone that knows neither change.
        alice.share.promoteCircleAdmin(run.id, bob.id).getOrThrow()
        settle(now + 40, alice, bob, carol)
        assertEquals(setOf(newAlice, bob.id), carol.share.charters.view(carol.share.groups().getValue(run.id)).admins)
        assertTrue(CircleAdmissions.proves(run.id, bob.id, carol.share.charters.charter(run.id), CharterSignatures()))
    }

    @Test
    fun `a member that only the admin paired with follows another member's new key`() {
        val t = Trio()
        val (admin, mia, petr) = Triple(t.admin, t.mia, t.petr)
        val oldMia = mia.id

        val progress = mia.identity.startRotation(now + 10).getOrThrow()
        val newMia = progress.newId
        val newKey = IdentityKeys.of(assertNotNull(mia.secrets.pending)).publicKeyB64
        assertEquals(listOf(admin.id), progress.contacts.map { it.id })
        assertEquals(1 to 2, progress.circleMembers to progress.recipients, "Petr is told too")

        // Petr gets the notice straight from Mia and checks it against the key the admin passed on.
        assertIs<Outcome.Applied>(deliver(mia, petr, now + 11).single())
        val key = assertNotNull(petr.passedOn()[newMia], "the passed-on key moved to the new identity")
        assertEquals(listOf(newKey, "Mia", admin.id), listOf(key.publicKeyB64, key.name, key.vouchedBy))
        assertNull(petr.passedOn()[oldMia])
        assertNull(petr.db.contacts().get(newMia), "Mia is still nobody Petr paired with")
        assertEquals(IdentityChangeKind.SIGNED_ROTATION, petr.identity.aliases().aliasOf(oldMia)?.kind)
        assertEquals(setOf(admin.id, newMia, petr.id), petr.share.groups().getValue(t.circleId).members)
        assertEquals(listOf(t.firstDay.toString()), petr.dailyFrom(newMia), "what Mia shared stays, under her new id")
        assertEquals(emptyList(), petr.dailyFrom(oldMia))
        assertEquals(setOf(admin.id, newMia), petr.share.grants().single { it.id == "g-petr" }.recipients, "and Petr keeps sharing with her")
        assertNotNull(petr.db.inbox().sent(newMia, "daily/${t.firstDay}"), "without sending again what she already has")
        assertEquals(emptyList(), petr.share.unpairedRecipients(t.circleId))
        assertEquals(listOf(newMia), petr.rotatedContacts)
        assertEquals(setOf(IdentityAliasStore.KEY), settingsNaming(petr, oldMia) - CircleCharterStore.KEY)

        // The admin follows as a contact; its copy of the circle reaches Petr and changes nothing more.
        settle(now + 12, mia, admin)
        settle(now + 13, admin, petr)
        assertEquals(setOf(admin.id, newMia, petr.id), petr.share.groups().getValue(t.circleId).members)
        assertEquals(newKey, petr.passedOn().getValue(newMia).publicKeyB64)

        // The switch waited for the contact only.
        assertTrue(assertNotNull(mia.identity.rotationProgress(now + 14)).complete)
        assertTrue(mia.identity.requestSwitch(force = false))
        assertTrue(mia.restart(now + 20))
        assertEquals(newMia, mia.id)

        // Both keep sharing with each other, each under the key the other one now knows.
        val nextDay = today.minusDays(1)
        mia.slept(nextDay); petr.slept(nextDay)
        mia.share.planAndEnqueue(now + 21); petr.share.planAndEnqueue(now + 21)
        settle(now + 22, admin, mia, petr)
        assertEquals(listOf(t.firstDay.toString(), nextDay.toString()), petr.dailyFrom(newMia))
        assertEquals(listOf(t.firstDay.toString(), nextDay.toString()), mia.dailyFrom(petr.id))
    }

    @Test
    fun `the new key of a member that only the admin paired with is announced as a circle member's, not as a contact's`() {
        val t = Trio()
        val (admin, mia, petr) = Triple(t.admin, t.mia, t.petr)
        fun notes(phone: Phone): Pair<IncomingRequestNotifier, RecordingPoster> {
            val poster = RecordingPoster()
            return IncomingRequestNotifier(phone.settings, poster)
                .withFamilyNotices({ phone.family }, { phone.identity }, phone.db, { phone.id }, { phone.share.ageState() }, nowMs = { now + 12 }) to poster
        }
        val (petrNotes, petrShown) = notes(petr)
        val (adminNotes, adminShown) = notes(admin)

        val progress = mia.identity.startRotation(now + 10).getOrThrow()
        assertIs<Outcome.Applied>(deliver(mia, petr, now + 11).single())
        settle(now + 11, mia, admin)
        petrNotes.reconcile(); adminNotes.reconcile()

        // Petr never paired with Mia: the name is the one the admin passed on, and the notice has to say so.
        val toPetr = petrShown.visible.values.single()
        assertEquals(RequestKind.CONTACT_KEY_CHANGED, toPetr.kind)
        assertTrue(toPetr.key.startsWith(progress.newId + "@"))
        assertEquals("Mia" to true, toPetr.from to toPetr.fromCircleMember)
        // The admin paired with her: a contact under the admin's own name for her.
        val toAdmin = adminShown.visible.values.single()
        assertEquals("Mia" to false, toAdmin.from to toAdmin.fromCircleMember)
    }

    /** A run of yesterday that [this] shares with the whole circle, in a sharing setting of its own. */
    private fun Phone.sharesRun(circleId: String, recipients: Set<String>, at: Long) {
        val startMs = today.minusDays(1).atTime(8, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val run = Activity(
            id = "run-1", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = "run-1", sport = Sport.RUNNING,
            startUtcMs = startMs, zoneId = "UTC", totalTimeS = 1800.0, distanceM = 5000.0,
        )
        db.activities().upsert(run.toRow(Wire.json.encodeToString(Activity.serializer(), run)))
        share.saveGrantWithPolicy(
            ShareGrant(
                id = "g-run", ownerId = id, recipients = recipients, fields = setOf(Field.ACT_SUMMARY),
                scope = TimeScope.continuousFrom(today.minusDays(5)), groupId = circleId, createdAtMs = at,
            ),
        ).getOrThrow()
        assertTrue(share.planAndEnqueue(at) > 0)
    }

    private fun Phone.runsFrom(author: String): List<String> = db.inbox().objectsNow("activity").filter { it.author == author }.map { it.objectId }

    private fun Phone.runsQueuedFor(recipient: String, at: Long): List<String> =
        outbox.due(at).filter { it.recipient == recipient && it.kind == Kinds.PROJECTION_UPSERT && it.objectType == "activity" }.map { it.objectId }

    @Test
    fun `a member that missed the notice gets again what the others keep under the new identity`() {
        val t = Trio()
        val (admin, mia, petr) = Triple(t.admin, t.mia, t.petr)
        // A fourth member, paired with the admin only, like the other two.
        val dana = Phone("Dana", 4)
        adults(dana)
        admin.knows(dana); dana.knows(admin)
        admin.share.addMemberToGroup(t.circleId, dana.id).getOrThrow()
        settle(now + 4, admin, mia, petr, dana)
        assertEquals(emptyList(), mia.share.unpairedRecipients(t.circleId), "precondition: Mia can reach Dana through the key the admin passed on")
        mia.sharesRun(t.circleId, setOf(admin.id, petr.id, dana.id), now + 5)
        settle(now + 6, admin, mia, petr, dana)
        assertEquals(listOf("run-1"), petr.runsFrom(mia.id), "precondition: Petr holds Mia's run")
        assertEquals(listOf("run-1"), dana.runsFrom(mia.id))
        val oldMia = mia.id

        val progress = mia.identity.startRotation(now + 10).getOrThrow()
        val newMia = progress.newId
        assertEquals(2, progress.circleMembers)
        // Petr's phone is off. The admin (her only contact) and Dana take the notice; the switch waits for the contact only.
        settle(now + 11, mia, admin, dana)
        assertTrue(assertNotNull(mia.identity.rotationProgress(now + 12)).complete)
        assertTrue(mia.identity.requestSwitch(force = false))
        assertTrue(mia.restart(now + 20))
        assertEquals(newMia, mia.id)
        mia.share.planAndEnqueue(now + 21)

        // The run itself says nothing about its owner, so nobody who followed is sent it a second time. Petr cannot
        // know that the member who came is Mia: for him everything is compared and sent again.
        assertEquals(listOf("run-1"), mia.runsQueuedFor(petr.id, now + 22))
        assertEquals(emptyList(), mia.runsQueuedFor(dana.id, now + 22), "Dana followed: she holds the run under the new id")
        assertEquals(emptyList(), mia.runsQueuedFor(admin.id, now + 22))
        assertEquals(listOf("run-1"), dana.runsFrom(newMia))

        // Petr is back. From the admin he learns that the old member left and a new one, with a key, came; the
        // run and the night arrive from her again and are hers under the new id.
        settle(now + 22, admin, mia, petr, dana)
        assertEquals(setOf(admin.id, newMia, petr.id, dana.id), petr.share.groups().getValue(t.circleId).members)
        assertEquals(listOf("run-1"), petr.runsFrom(newMia))
        assertEquals(listOf(t.firstDay.toString()), petr.dailyFrom(newMia))
        assertNull(petr.identity.aliases().aliasOf(oldMia), "Petr never saw the signed change")

        // It is done once: the next run of the planner has nothing more for him.
        mia.share.planAndEnqueue(now + 30)
        assertEquals(emptyList(), mia.runsQueuedFor(petr.id, now + 31))
    }

    @Test
    fun `the admin's news of a new key may arrive before the member's own notice`() {
        val t = Trio()
        val (admin, mia, petr) = Triple(t.admin, t.mia, t.petr)
        val oldMia = mia.id
        val newMia = mia.identity.startRotation(now + 10).getOrThrow().newId
        val notice = mia.outbox.due(now + 11).single { it.kind == Kinds.IDENTITY_ROTATE && it.recipient == petr.id }

        // The admin follows first and tells the circle: for Petr the old member is gone and a new one came.
        settle(now + 11, mia, admin)
        settle(now + 12, admin, petr)
        assertEquals(setOf(admin.id, newMia, petr.id), petr.share.groups().getValue(t.circleId).members)
        assertNotNull(petr.passedOn()[newMia])
        assertNotNull(petr.passedOn()[oldMia], "the key of a member that left is kept for the clean-up")

        // Mia's own notice comes late, from an identity Petr shares no circle with any more. It is still taken.
        assertIs<Outcome.Applied>(petr.receiver.receive(oldMia, notice.wire, now + 13))
        assertNull(petr.passedOn()[oldMia])
        assertEquals(IdentityChangeKind.SIGNED_ROTATION, petr.identity.aliases().aliasOf(oldMia)?.kind)
        assertEquals(listOf(t.firstDay.toString()), petr.dailyFrom(newMia), "what Mia shared before is hers again")
        assertEquals(emptyList(), petr.dailyFrom(oldMia))
        // Anything else from the retired identity stays refused, and the notice itself is answered again when repeated.
        val other = MessageBuilder(oldMia).build(petr.id, Kinds.PROJECTION_UPSERT, "daily", "2026-01-01", 9, "{}", now + 14)
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(petr.receiver.receive(oldMia, Wire.encode(other), now + 14)).reason)
        assertNotNull(assertIs<Outcome.Duplicate>(petr.receiver.receive(oldMia, notice.wire, now + 15)).ack)
    }

    @Test
    fun `a cancelled rotation takes back the notices for circle members too`() {
        rotationCancelWindowMs = IdentityService.CANCEL_WINDOW_MS
        val t = Trio()
        val (mia, petr) = t.mia to t.petr

        val started = mia.identity.startRotation(now + 10).getOrThrow()
        assertEquals(1, started.circleMembers)
        assertEquals(now + 10 + IdentityService.CANCEL_WINDOW_MS, started.cancellableUntilMs)
        assertTrue(mia.outbox.due(now + 11).none { it.kind == Kinds.IDENTITY_ROTATE }, "nothing about the rotation leaves during the time to cancel")
        assertFalse(mia.identity.requestSwitch(force = true, nowMs = now + 11), "a switch now would throw the notices away unsent")

        assertTrue(mia.identity.cancelRotation(now + 12))
        val notices = mia.db.outbox().all().filter { it.kind == Kinds.IDENTITY_ROTATE }
        assertEquals(setOf(t.admin.id, petr.id), notices.mapTo(HashSet()) { it.recipient })
        assertTrue(notices.all { it.state == DeliveryState.CANCELLED.name })
        assertNull(mia.secrets.pending)
    }

    @Test
    fun `a rotation of somebody who has only circle members to tell still tells them`() {
        // Mia never paired with Petr; the admin, her only contact, is removed from her contacts before she rotates.
        val t = Trio()
        val (mia, petr) = t.mia to t.petr
        mia.db.contacts().delete(t.admin.id)

        val progress = mia.identity.startRotation(now + 10).getOrThrow()
        assertEquals(0 to 1, progress.contacts.size to progress.circleMembers)
        assertTrue(progress.complete, "no contact has to answer")
        // During the time to cancel nothing may be thrown away; here there is none, so the notice goes out first.
        assertIs<Outcome.Applied>(deliver(mia, petr, now + 11).single())
        assertNotNull(petr.passedOn()[progress.newId])
    }

    // ------------------------------------------------------------------ a move to a new phone (review G-01)

    private fun Phone.moveTo(next: Phone, at: Long) {
        assertEquals(HandoverCheck.OK, transfer.handoverCheck())
        transfer.freeze(at)
        val blob = backups(at).export(BACKUP_PASS.copyOf(), IdentityExport.MOVE)
        val summary = next.backups(at + 1).restore(ByteArrayInputStream(blob), BACKUP_PASS.copyOf(), IdentityTakeover.MOVED)
        assertEquals(id, summary.identityTakenOver)
        assertTrue(next.restart(at + 2))
        assertEquals(id, next.id)
    }

    @Test
    fun `an admin moved to a new phone still proves its circle and signs for it`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val carol = Phone("Carol", 3)
        adults(alice, bob, carol)
        alice.knows(bob); bob.knows(alice)
        val run = alice.share.newCircle("Run", setOf(bob.id))
        alice.share.saveAndBroadcastGroup(run)
        settle(now + 1, alice, bob)

        val next = Phone("Alice new phone", 21)
        adults(next)
        alice.moveTo(next, now + 10)

        assertTrue(next.share.charters.verified(next.share.groups().getValue(run.id)), "the signed history came with the identity")
        next.knows(carol); carol.db.contacts().upsert(alice.contact())
        next.share.addMemberToGroup(run.id, carol.id).getOrThrow()
        settle(now + 20, next, bob, carol)
        assertEquals(emptyList(), carol.share.circleInvitations(), "a new member can still check who invites it")
        assertTrue(carol.share.charters.verified(carol.share.groups().getValue(run.id)))
        next.share.promoteCircleAdmin(run.id, bob.id).getOrThrow()
        settle(now + 30, next, bob, carol)
        assertTrue(CircleAdmissions.proves(run.id, bob.id, carol.share.charters.charter(run.id), CharterSignatures()), "and the moved admin signs on")
    }

    @Test
    fun `a member moved to a new phone still reaches the members it never paired with`() {
        val t = Trio()
        val (admin, mia, petr) = Triple(t.admin, t.mia, t.petr)
        // What belongs to the old phone only: its notifications, open dialogs, pairing code and what it knows of other apps.
        val deviceBound = mapOf(
            IncomingRequestNotifier.KEY_SHOWN to """["circle:x"]""", CircleDrafts.KEY to """{"d":"c"}""",
            ContactPairingService.KEY to "[]", ContactPairingService.KEY_INVITE to """{"t":"old"}""",
            PeerCapabilityExchange.KEY to """{"peers":{"${admin.id}":{"wire":1,"kinds":["x"],"version":5}},"ownVersion":7}""",
        )
        deviceBound.forEach { (key, value) -> mia.settings.put(key, value) }
        // A message Petr's app did not understand yet waits for his update.
        val waiting = MessageBuilder(mia.id).build(petr.id, "future.kind", "obj", "o1", 1, "{}", now + 4)
        mia.outbox.enqueue(OutboxItem(waiting.envelope.eventId, petr.id, "future.kind", "obj", "o1", 1, null, Wire.encode(waiting), now + 4))
        mia.outbox.onAck(petr.id, Ack(waiting.envelope.eventId, Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name))
        assertEquals(listOf(waiting.envelope.eventId), mia.db.outbox().awaitingPeerUpgrade().map { it.eventId }, "precondition: it waits")

        val next = Phone("Mia new phone", 22)
        adults(next)
        mia.moveTo(next, now + 10)

        assertEquals(emptyList(), next.share.unpairedRecipients(t.circleId), "the key the admin passed on came with the identity")
        assertEquals(admin.id, next.passedOn().getValue(petr.id).vouchedBy)
        deviceBound.keys.forEach { key -> assertTrue(next.settings.getRaw(key).isNullOrBlank(), "$key stays on the phone that wrote it") }
        assertEquals(listOf(waiting.envelope.eventId), next.db.outbox().awaitingPeerUpgrade().map { it.eventId }, "the waiting message moved too")
        assertEquals(1, next.outbox.requeueRejectedByPeer(petr.id, setOf("future.kind"), now + 13))

        val nextDay = today.minusDays(1)
        next.slept(t.firstDay); next.slept(nextDay)
        next.share.planAndEnqueue(now + 14)
        val toPetr = next.outbox.due(now + 15).filter { it.recipient == petr.id && it.kind == Kinds.PROJECTION_UPSERT }
        assertEquals(listOf(nextDay.toString()), toPetr.map { it.objectId }, "only the new day: the ledger of what Petr holds moved as well")
        toPetr.forEach { assertIs<Outcome.Applied>(petr.receiver.receive(next.id, it.wire, now + 16)) }
        assertEquals(listOf(t.firstDay.toString(), nextDay.toString()), petr.dailyFrom(mia.id))
    }
}
