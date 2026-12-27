package app.pulse4.android.di

import app.pulse4.android.data.ObservationRow
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Group
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review G-01: an identity leaves its phone only inside an encrypted backup, and two live phones never speak for it.
 * The old phone stops when it writes a moving backup; a recovery backup needs the user to confirm the old phone is
 * gone; the new phone takes the identity over only when it has none of its own and switches at its next start.
 */
internal class IdentityTakeoverFlowTest : IdentityWorld() {

    private fun adults(vararg phones: Phone) = phones.forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun Phone.export(at: Long, identity: IdentityExport): ByteArray = backups(at).export(BACKUP_PASS.copyOf(), identity)

    private fun Phone.restore(blob: ByteArray, at: Long, takeover: IdentityTakeover) =
        backups(at).restore(ByteArrayInputStream(blob), BACKUP_PASS.copyOf(), takeover)

    /** Moving the identity as the backup card does it: the old phone stops first, then the backup is written. */
    private fun Phone.moveOut(at: Long): ByteArray {
        assertEquals(HandoverCheck.OK, transfer.handoverCheck())
        transfer.freeze(at)
        return export(at, IdentityExport.MOVE)
    }

    private fun weight(id: String) = ObservationRow(
        id = id, provider = "WITHINGS_API", accountId = "1", externalId = null, type = "WEIGHT", startUtcMs = now, endUtcMs = null,
        value = 71.5, zoneId = "Europe/Prague", localDate = today.toString(), quality = "OK", sourceVersion = 1, deleted = false,
    )

    @Test
    fun `an identity moved by a backup keeps talking to its contacts from the new phone only`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        adults(ana, bob)
        ana.knows(bob); bob.knows(ana)
        ana.share.saveGrantWithPolicy(grant(ana, "g-ana", setOf(bob.id))).getOrThrow()
        bob.share.saveAndBroadcastGroup(Group("c1", "Run", bob.id, bob.id, setOf(bob.id, ana.id), 1L, admins = setOf(bob.id)))
        val earlier = bob.outbox.due(now + 1).first { it.recipient == ana.id }
        assertTrue(deliver(bob, ana, now + 1).all { it is Outcome.Applied })
        joinInvited(ana, bob, now + 2)
        assertEquals(0, ana.share.planAndEnqueue(now + 2), "nothing to share yet; the planner knows Bob from now on")

        val blob = ana.moveOut(now + 10)
        assertTrue(IdentityTransfer.suspended(ana.settings::getRaw), "the old phone stops the moment the backup is written")
        assertEquals(0, ana.share.planAndEnqueue(now + 11))
        assertEquals(RotationBlock.HANDED_OVER, ana.identity.rotationBlock())

        val next = Phone("Ana new phone", 21)
        adults(next)
        val summary = next.restore(blob, now + 20, IdentityTakeover.MOVED)
        assertEquals(ana.id, summary.identityTakenOver)
        assertTrue(IdentityTransfer.suspended(next.settings::getRaw), "nothing runs until the next start puts the identity in use")
        assertEquals(0, next.share.planAndEnqueue(now + 21))
        assertTrue(next.restart(now + 22))
        assertEquals(ana.id, next.id)
        assertNull(next.secrets.takeover, "the kept key is gone once it is in use")
        assertFalse(IdentityTransfer.suspended(next.settings::getRaw))
        assertEquals(TakeoverPhase.DONE, next.transfer.takeover()?.phase)
        assertEquals(false, next.transfer.takeover()?.recovered)

        assertEquals("Bob", next.db.contacts().get(bob.id)?.displayName)
        next.share.planAndEnqueue(now + 23)
        assertTrue(next.outbox.due(now + 23).none { it.kind == Kinds.SNAPSHOT_REQUEST }, "a moved identity has nothing to catch up on")
        assertEquals(setOf(bob.id), next.share.grants().single { it.id == "g-ana" }.recipients)
        assertEquals(setOf(bob.id, ana.id), next.share.groups().getValue("c1").members)
        assertEquals(AgeState.ADULT, next.share.ageState())
        // What the old phone already applied is not applied twice.
        assertIs<Outcome.Duplicate>(next.receiver.receive(bob.id, earlier.wire, now + 23))
        // Bob's next change reaches the new phone, and the new phone speaks as Ana.
        val run = bob.share.groups().getValue("c1")
        bob.share.saveAndBroadcastGroup(run.copy(name = "Run+", version = run.version + 1))
        assertTrue(deliver(bob, next, now + 24, recipient = ana.id).all { it is Outcome.Applied })
        assertEquals("Run+", next.share.groups().getValue("c1").name)
        // A circle founded from the new phone is bound to the moved identity and signed with its key.
        val swim = next.share.newCircle("Swim", setOf(bob.id))
        next.share.saveAndBroadcastGroup(swim)
        assertTrue(deliver(next, bob, now + 25).all { it is Outcome.Applied })
        assertEquals(ana.id, bob.share.groups().getValue(swim.id).adminId)
        assertEquals(emptyList(), bob.share.circleInvitations())
    }

    @Test
    fun `a minor moved to a new phone stays supervised and keeps what the guardian approved`() {
        val kid = Phone("Kid", 1)
        val mum = Phone("Mum", 2)
        val coach = Phone("Coach", 3)
        link(kid, mum, now)
        kid.knows(coach)
        assertTrue(kid.share.saveGrantWithPolicy(grant(kid, "g-coach", setOf(coach.id))).isFailure)
        approveAll(kid, mum, now + 10)
        assertEquals(listOf("g-coach"), kid.share.effectiveGrants(now + 20).map { it.id })
        val blob = kid.moveOut(now + 30)

        // The new phone was started as an adult with an adult birth date before the backup was restored.
        val next = Phone("Kid new phone", 22)
        adults(next)
        next.settings.put(BIRTH_DATE_KEY, "2000-01-01")
        next.restore(blob, now + 40, IdentityTakeover.MOVED)
        assertTrue(next.restart(now + 41))

        assertEquals(kid.id, next.id)
        assertEquals(AgeState.MINOR, next.share.ageState(), "the age the identity had moves with it")
        assertNull(next.settings.getRaw(BIRTH_DATE_KEY), "a birth date the guardian never saw cannot end the minority")
        assertEquals(setOf(mum.id), next.share.verifiedGuardianIds())
        assertEquals(listOf("g-coach"), next.share.effectiveGrants(now + 42).map { it.id }, "approvals signed for the identity stay in force")
        next.family.maintenance(next.id, now + 43)
        assertNull(next.family.majority())

        // A new request goes to the guardian from the new phone and her answer comes back to it.
        assertTrue(next.share.saveGrantWithPolicy(grant(next, "g-coach-2", setOf(coach.id))).isFailure)
        approveAll(next, mum, now + 50)
        assertEquals(setOf("g-coach", "g-coach-2"), next.share.effectiveGrants(now + 60).map { it.id }.toSet())
    }

    @Test
    fun `a recovery backup needs the old phone confirmed gone and advises a key change`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        adults(ana, bob)
        ana.knows(bob); bob.knows(ana)
        ana.share.saveGrantWithPolicy(grant(ana, "g-ana", setOf(bob.id))).getOrThrow()
        val blob = ana.export(now + 10, IdentityExport.RECOVERY)
        assertFalse(IdentityTransfer.suspended(ana.settings::getRaw), "a recovery backup leaves the phone in use")

        val next = Phone("Ana new phone", 21)
        val refused = assertFailsWith<IdentityTakeoverRefused> { next.restore(blob, now + 20, IdentityTakeover.MOVED) }
        assertEquals(TakeoverCheck.OLD_PHONE_NOT_CONFIRMED, refused.check)
        assertNull(next.db.contacts().get(bob.id), "nothing is written when the takeover is refused")
        assertNull(next.secrets.takeover)
        assertNull(next.transfer.takeover())

        next.restore(blob, now + 21, IdentityTakeover.OLD_PHONE_GONE)
        assertEquals(true, next.transfer.takeover()?.recovered)
        assertTrue(next.restart(now + 22))
        assertEquals(ana.id, next.id)
        assertEquals(RotationBlock.NONE, next.identity.rotationBlock(), "the key the old phone may still hold can be changed at once")

        // The backup may hold sharing that was ended after it was written: nothing shared leaves the phone until the
        // user has seen whom it shares with and confirmed it.
        assertTrue(IdentityTransfer.sharingHeld(next.settings::getRaw))
        val names = IdentityTransfer.restoredSharingNames(next.id, next.share.grants(), next.share.groups(), mapOf(bob.id to "Bob"))
        assertEquals(listOf("Bob"), names)
        assertEquals(0, next.share.planAndEnqueue(now + 23))
        assertTrue(next.outbox.due(now + 24).none { it.recipient == bob.id })

        // The backup is older than what the lost phone received since: every contact is asked to send it all again.
        next.transfer.confirmRestoredSharing()
        assertFalse(IdentityTransfer.sharingHeld(next.settings::getRaw))
        next.share.planAndEnqueue(now + 25)
        assertTrue(next.outbox.due(now + 26).any { it.recipient == bob.id && it.kind == Kinds.SNAPSHOT_REQUEST })
    }

    @Test
    fun `an identity moved from a phone that stopped shares on without a confirmation`() {
        val state = TakeoverState(identityId = "a", backupCreatedAtMs = 1, restoredAtMs = 2, phase = TakeoverPhase.DONE)
        val raw = Wire.json.encodeToString(TakeoverState.serializer(), state)
        assertFalse(IdentityTransfer.sharingHeld { raw })
        assertFalse(IdentityTransfer.sharingHeld { raw.replace("}", ",\"recovered\":true}") }, "a record from before the confirmation existed")
        assertTrue(IdentityTransfer.sharingHeld { Wire.json.encodeToString(TakeoverState.serializer(), state.copy(recovered = true, sharingConfirmed = false)) })
    }

    @Test
    fun `only a clean phone takes an identity over`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        adults(ana, bob)
        ana.knows(bob)
        val dataOnly = ana.export(now + 5, IdentityExport.NONE)
        val busy = Phone("Busy phone", 23)
        busy.knows(bob)
        val blob = ana.moveOut(now + 10)

        assertEquals(TakeoverCheck.NOT_CLEAN, assertFailsWith<IdentityTakeoverRefused> { busy.restore(blob, now + 20, IdentityTakeover.MOVED) }.check)
        assertNull(busy.secrets.takeover)
        assertEquals(TakeoverCheck.HANDED_OVER, assertFailsWith<IdentityTakeoverRefused> { ana.restore(blob, now + 21, IdentityTakeover.MOVED) }.check)
        val clean = Phone("Clean phone", 24)
        assertNull(assertFailsWith<IdentityTakeoverRefused> { clean.restore(dataOnly, now + 22, IdentityTakeover.OLD_PHONE_GONE) }.check)
        assertNull(clean.transfer.takeover())
        assertEquals(HandoverCheck.ALREADY_HANDED_OVER, ana.transfer.handoverCheck())
    }

    @Test
    fun `a data only restore leaves the identity of the backup alone`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        adults(ana, bob)
        ana.knows(bob)
        ana.db.observations().upsert(listOf(weight("w1")))
        val blob = ana.moveOut(now + 10)

        val other = Phone("Other phone", 25)
        val own = other.id
        val summary = other.restore(blob, now + 20, IdentityTakeover.NONE)
        assertNull(summary.identityTakenOver)
        assertEquals(1, other.db.backup().observationCount())
        assertNull(other.db.contacts().get(bob.id))
        assertNull(other.transfer.takeover())
        assertFalse(other.restart(now + 21))
        assertEquals(own, other.id)
    }

    @Test
    fun `messages of the new phone's own identity are dropped and a crash before the switch is finished later`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        adults(ana, bob)
        ana.knows(bob); bob.knows(ana)
        val run = ana.share.newCircle("Run", setOf(bob.id))
        ana.share.saveAndBroadcastGroup(run)
        val queued = ana.outbox.due(now + 1).single { it.recipient == bob.id }
        val blob = ana.moveOut(now + 10)

        val next = Phone("Ana new phone", 21)
        next.restore(blob, now + 20, IdentityTakeover.MOVED)
        val own = MessageBuilder(next.id).build(bob.id, Kinds.MEMBERSHIP_UPDATE, "group", "x", 1L, "{}", now + 21)
        next.outbox.enqueue(
            OutboxItem(own.envelope.eventId, bob.id, own.envelope.kind, "group", "x", 1L, null, Wire.encode(own), now + 21),
        )
        next.secrets.failReplaceOnce = true
        assertFailsWith<IllegalStateException> { next.restart(now + 22) }
        assertEquals(TakeoverPhase.PENDING, next.transfer.takeover()?.phase)
        assertNotNull(next.secrets.takeover, "the key stays aside until it is in use")

        assertTrue(next.restart(now + 23))
        assertEquals(ana.id, next.id)
        assertEquals(DeliveryState.CANCELLED.name, next.db.outbox().find(own.envelope.eventId)?.state)
        assertEquals(DeliveryState.QUEUED.name, next.db.outbox().find(queued.eventId)?.state, "the moved identity's queue goes out from here")
        assertTrue(deliver(next, bob, now + 24).all { it is Outcome.Applied })
        assertEquals(ana.id, bob.share.groups().getValue(run.id).adminId)

        val orphan = Phone("Orphan", 26)
        orphan.secrets.putTakeoverSeed(ByteArray(IdentityKeys.SEED_BYTES) { 5 })
        assertFalse(orphan.restart(now + 30))
        assertNull(orphan.secrets.takeover, "a key kept by a restore that never committed is dropped")
    }

    @Test
    fun `a takeover whose kept key was lost runs again from a backup of the same identity only`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        val eve = Phone("Eve", 3)
        adults(ana, bob, eve)
        ana.knows(bob); bob.knows(ana)
        eve.knows(ana)
        val blob = ana.moveOut(now + 10)
        val someoneElse = eve.export(now + 11, IdentityExport.RECOVERY)

        val next = Phone("Ana new phone", 21)
        next.restore(blob, now + 20, IdentityTakeover.MOVED)
        next.secrets.deleteTakeoverSeed()
        assertFalse(next.restart(now + 21), "the kept key is gone: the takeover cannot finish")
        assertEquals(TakeoverPhase.FAILED, next.transfer.takeover()?.phase)
        assertTrue(IdentityTransfer.suspended(next.settings::getRaw), "a failed takeover never runs under the phone's own key")

        val refused = assertFailsWith<IdentityTakeoverRefused> { next.restore(someoneElse, now + 22, IdentityTakeover.OLD_PHONE_GONE) }
        assertEquals(TakeoverCheck.NOT_CLEAN, refused.check, "another identity never lands on top of the failed one")
        assertNull(next.db.contacts().get(ana.id), "nothing of the refused backup is written")
        assertEquals(ana.id, next.transfer.takeover()?.identityId)

        assertEquals(ana.id, next.restore(blob, now + 23, IdentityTakeover.MOVED).identityTakenOver)
        assertTrue(next.restart(now + 24))
        assertEquals(ana.id, next.id)
        assertEquals(TakeoverPhase.DONE, next.transfer.takeover()?.phase)
        assertEquals("Bob", next.db.contacts().get(bob.id)?.displayName)
        assertFalse(IdentityTransfer.suspended(next.settings::getRaw))
    }

    @Test
    fun `the identity cannot be packed while its key is being changed`() {
        val ana = Phone("Ana", 1)
        val bob = Phone("Bob", 2)
        adults(ana, bob)
        ana.knows(bob); bob.knows(ana)
        ana.identity.startRotation(now + 1).getOrThrow()
        assertEquals(HandoverCheck.ROTATION_IN_PROGRESS, ana.transfer.handoverCheck())
        val next = Phone("Ana new phone", 21)
        next.identity.startRotation(now + 2).getOrThrow()
        assertEquals(TakeoverCheck.ROTATION_IN_PROGRESS, IdentityTransfer.takeoverCheck(next.db, next.settings::getRaw))
    }

    private companion object {
        const val BIRTH_DATE_KEY = "age.birthDate"
    }
}
