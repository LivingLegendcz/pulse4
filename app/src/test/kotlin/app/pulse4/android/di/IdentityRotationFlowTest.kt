package app.pulse4.android.di

import app.pulse4.android.data.SentRow
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sharing.IdentityChangeKind
import app.pulse4.sharing.IdentityRotationCanonical
import app.pulse4.sharing.IdentityRotationNotice
import app.pulse4.sharing.IdentityRotationPolicy
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review I-01: a person moves to a new key without losing contacts, sharing, circles or guardianship. */
internal class IdentityRotationFlowTest : IdentityWorld() {

    private fun adults(vararg phones: Phone) = phones.forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    @Test
    fun `a contact follows a signed key rotation and both phones keep sharing under the new identity`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob); bob.knows(alice)
        bob.share.saveGrantWithPolicy(grant(bob, "g-bob", setOf(alice.id))).getOrThrow()
        val circle = Group("c1", "Run", bob.id, bob.id, setOf(bob.id, alice.id), 1L, admins = setOf(bob.id))
        bob.share.saveAndBroadcastGroup(circle)
        assertTrue(deliver(bob, alice, now + 1).all { it is Outcome.Applied })
        val oldAlice = alice.id
        val oldKey = alice.keys.publicKeyB64

        val progress = alice.identity.startRotation(now + 10).getOrThrow()
        assertEquals(1, progress.waiting)
        assertNotNull(alice.secrets.pending, "the new key is kept before anything names it")
        assertTrue(deliver(alice, bob, now + 11).single() is Outcome.Applied)

        val newAlice = progress.newId
        assertNull(bob.db.contacts().get(oldAlice))
        assertEquals("Alice", bob.db.contacts().get(newAlice)?.displayName)
        assertEquals(setOf(newAlice), bob.share.grants().single().recipients)
        assertEquals(setOf(bob.id, newAlice), bob.share.groups().getValue("c1").members)
        val alias = assertNotNull(bob.identity.aliases().aliasOf(oldAlice))
        assertEquals(IdentityChangeKind.SIGNED_ROTATION to oldKey, alias.kind to alias.oldPublicKeyB64)
        // Bob administers the circle: its members learn the change from him, with a higher version.
        val update = bob.outbox.due(now + 12).filter { it.kind == Kinds.MEMBERSHIP_UPDATE && it.recipient == newAlice }
        assertEquals(2L, update.maxOf { it.objectVersion })

        val answered = assertNotNull(alice.identity.rotationProgress())
        assertTrue(answered.complete)
        assertFalse(alice.identity.cancelRotation(), "a contact took the change: there is no way back")
        assertTrue(alice.identity.requestSwitch(force = false))
        assertEquals(oldAlice, alice.id, "the switch waits for the next start of the app")
        assertTrue(alice.restart(now + 20))
        assertEquals(newAlice, alice.id)
        assertNull(alice.secrets.pending)
        assertEquals(IdentityChangeKind.OWN_ROTATION, alice.identity.aliases().aliasOf(oldAlice)?.kind)

        // What Bob had queued for the old identity now reaches the new one.
        assertTrue(deliver(bob, alice, now + 21).any { it is Outcome.Applied })
        assertEquals(setOf(bob.id, newAlice), alice.share.groups().getValue("c1").members)
        // The new identity's own messages are accepted by Bob.
        alice.share.planAndEnqueue(now + 22)
        alice.share.saveAndBroadcastGroup(Group("c2", "Swim", newAlice, newAlice, setOf(newAlice, bob.id), 1L, admins = setOf(newAlice)))
        assertTrue(deliver(alice, bob, now + 23).any { it is Outcome.Applied })
        assertEquals(newAlice, bob.share.groups().getValue("c2").adminId)
        assertEquals(OwnRotationPhase.SWITCHED, alice.identity.ownRotation()?.phase)
        assertEquals(true, alice.identity.ownRotation()?.followUpDone)
    }

    @Test
    fun `a child keeps its rotated second guardian and what the old key approved`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        val coach = Phone("Coach", 4)
        link(child, mom, now)
        addGuardian(child, dad, approver = mom, at = now + 10)
        assertEquals(setOf(mom.id, dad.id), child.share.verifiedGuardianIds())
        child.knows(coach)
        assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-coach", setOf(coach.id))).isFailure)
        deliver(child, dad, now + 20)
        dad.share.pendingGuardianInboxNow().forEach { assertTrue(dad.share.decideConsent(it.requestId, true, now + 21).isSuccess) }
        deliver(dad, child, now + 22)
        assertEquals(listOf("g-coach"), child.share.effectiveGrants(now + 23).map { it.id })
        // A second request still waits for an answer when the father changes his key.
        assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-coach-2", setOf(coach.id))).isFailure)

        val oldDad = dad.id
        val p = dad.identity.startRotation(now + 30).getOrThrow()
        assertTrue(p.contacts.single { it.id == child.id }.ward)
        assertTrue(deliver(dad, child, now + 31).any { it is Outcome.Applied })

        assertEquals(setOf(mom.id, p.newId), child.share.verifiedGuardianIds(), "the founder rule is unchanged and the carry-over qualifies the new id")
        assertEquals(listOf("g-coach"), child.share.effectiveGrants(now + 32).map { it.id }, "approvals the old key signed stay in force")
        assertEquals(p.newId, child.share.familyLinks().single { it.parentId != mom.id }.parentId)
        val reissued = child.outbox.due(now + 33).filter { it.kind == Kinds.GUARDIAN_CONSENT_REQUEST && it.recipient == p.newId }
        assertTrue(reissued.isNotEmpty(), "a request the old identity can no longer answer is asked again")

        assertTrue(dad.identity.requestSwitch(force = false))
        assertTrue(dad.restart(now + 40))
        assertEquals(p.newId, dad.id)
        assertTrue(dad.share.consent.items(ConsentRole.GUARDIAN_IN).none { it.status == app.pulse4.sharing.ConsentStatus.PENDING && oldDad in it.request.guardianIds })
        deliver(child, dad, now + 41)
        val inbox = dad.share.pendingGuardianInboxNow()
        assertTrue(inbox.isNotEmpty())
        inbox.forEach { assertTrue(dad.share.decideConsent(it.requestId, true, now + 42).isSuccess) }
        deliver(dad, child, now + 43)
        assertEquals(setOf("g-coach", "g-coach-2"), child.share.effectiveGrants(now + 44).map { it.id }.toSet())
    }

    @Test
    fun `a rotation the old key did not sign is refused and nothing moves`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val mallory = Phone("Mallory", 3)
        adults(alice, bob)
        bob.knows(alice)
        val next = IdentityKeys.of(ByteArray(IdentityKeys.SEED_BYTES) { 42 })
        val unsigned = IdentityRotationPolicy.unsigned(alice.id, alice.keys.publicKeyB64, next.id, next.publicKeyB64, now)
        val bytes = IdentityRotationCanonical.bytes(unsigned)
        val forged = unsigned.copy(oldSignatureHex = bytesToHex(mallory.keys.sign(bytes)), newSignatureHex = bytesToHex(next.sign(bytes)))
        val payload = Wire.json.encodeToString(IdentityRotationNotice.serializer(), IdentityRotationNotice(rotation = forged))
        val msg = MessageBuilder(alice.id).build(bob.id, Kinds.IDENTITY_ROTATE, "identity", alice.id, now, payload, now)

        assertIs<Outcome.Rejected>(bob.receiver.receive(alice.id, Wire.encode(msg), now))
        assertNotNull(bob.db.contacts().get(alice.id))
        assertNull(bob.db.contacts().get(next.id))
        assertNull(bob.identity.aliases().aliasOf(alice.id))
    }

    @Test
    fun `a supervised child cannot rotate and its guardian refuses a record from it`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        assertEquals(RotationBlock.SUPERVISED_CHILD, child.identity.rotationBlock())
        assertTrue(child.identity.startRotation(now + 1).isFailure)
        assertNull(child.secrets.pending)

        // A record an older or modified app would send anyway: valid signatures, but the guardian keeps the link.
        val next = IdentityKeys.of(ByteArray(IdentityKeys.SEED_BYTES) { 9 })
        val unsigned = IdentityRotationPolicy.unsigned(child.id, child.keys.publicKeyB64, next.id, next.publicKeyB64, now)
        val bytes = IdentityRotationCanonical.bytes(unsigned)
        val signed = unsigned.copy(oldSignatureHex = bytesToHex(child.keys.sign(bytes)), newSignatureHex = bytesToHex(next.sign(bytes)))
        val payload = Wire.json.encodeToString(IdentityRotationNotice.serializer(), IdentityRotationNotice(rotation = signed))
        val msg = MessageBuilder(child.id).build(mom.id, Kinds.IDENTITY_ROTATE, "identity", child.id, now, payload, now + 2)
        assertIs<Outcome.Rejected>(mom.receiver.receive(child.id, Wire.encode(msg), now + 2))
        assertEquals(child.id, mom.share.familyLinks().single().childId)
    }

    @Test
    fun `the new identity of a contact confirmed in person takes over sharing and the circles of this phone`() {
        val bob = Phone("Bob", 2)
        val anna = Phone("Anna", 5)
        val annaNew = Phone("Anna-new", 6)
        adults(bob, anna)
        bob.knows(anna, annaNew)
        bob.share.saveGrantWithPolicy(grant(bob, "g-anna", setOf(anna.id))).getOrThrow()
        bob.share.saveGroup(Group("mine", "Mine", bob.id, bob.id, setOf(bob.id, anna.id), 3L, admins = setOf(bob.id)))
        bob.share.saveGroup(Group("hers", "Hers", anna.id, anna.id, setOf(bob.id, anna.id), 5L, admins = setOf(anna.id)))
        bob.db.inbox().putSent(SentRow(anna.id, "daily/2026-01-01", 3L, "h3"))

        assertEquals(InPersonOutcome.MERGED, bob.identity.confirmNewIdentity(anna.id, annaNew.id, now).getOrThrow())

        assertNull(bob.db.contacts().get(anna.id))
        assertEquals("Anna", bob.db.contacts().get(annaNew.id)?.displayName, "the name the user knows stays")
        assertEquals(setOf(annaNew.id), bob.share.grants().single().recipients)
        val mine = bob.share.groups().getValue("mine")
        assertEquals(setOf(bob.id, annaNew.id) to 4L, mine.members to mine.version)
        assertEquals(anna.id, bob.share.groups().getValue("hers").adminId, "a circle of someone else changes only through its admin")
        assertTrue(bob.outbox.due(now + 1).any { it.kind == Kinds.MEMBERSHIP_UPDATE && it.recipient == annaNew.id })
        assertEquals(SentMarkers.RESET, bob.db.inbox().sent(annaNew.id, "daily/2026-01-01")?.contentHash, "a new phone gets everything again")
        assertEquals(IdentityChangeKind.IN_PERSON, bob.identity.aliases().aliasOf(anna.id)?.kind)
        assertEquals(listOf(anna.id), bob.droppedKeys)
    }

    @Test
    fun `a guardian confirming a child's new identity ends the old link and a child's guardian needs a succession`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val childNew = Phone("Kid-new", 7)
        val stranger = Phone("Other", 8)
        link(child, mom, now)
        mom.knows(childNew)
        assertEquals(InPersonOutcome.MERGED_CHILD_LINK_ENDED, mom.identity.confirmNewIdentity(child.id, childNew.id, now + 5).getOrThrow())
        assertEquals(FamilyLinkStatus.REVOKED, mom.share.familyLinks().single().status)

        child.knows(stranger)
        assertIs<GuardianSuccessionRequiredException>(child.identity.confirmNewIdentity(mom.id, stranger.id, now + 6).exceptionOrNull())
        assertEquals(FamilyLinkStatus.VERIFIED, child.share.familyLinks().single().status)
    }

    @Test
    fun `a crash between the database switch and the secret switch is finished at the next start`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob); bob.knows(alice)
        val p = alice.identity.startRotation(now).getOrThrow()
        deliver(alice, bob, now + 1)
        assertTrue(alice.identity.requestSwitch(force = false))
        alice.secrets.failReplaceOnce = true

        assertFailsWith<IllegalStateException> { alice.restart(now + 2) }
        assertEquals(OwnRotationPhase.SWITCHED, alice.identity.ownRotation()?.phase)
        assertNotNull(alice.secrets.pending, "the new key is deleted only after it became the identity")

        assertTrue(alice.restart(now + 3))
        assertEquals(p.newId, alice.id)
        assertNull(alice.secrets.pending)
        assertEquals(1, alice.secrets.replaced)
        assertEquals(1, alice.identity.aliases().entries.size)
    }

    @Test
    fun `a rotation nobody took can be cancelled and contacts paired meanwhile get the notice`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val carol = Phone("Carol", 3)
        adults(alice, bob, carol)
        alice.knows(bob)
        alice.identity.startRotation(now).getOrThrow()
        alice.knows(carol)
        alice.share.planAndEnqueue(now + 1)
        assertTrue(alice.outbox.due(now + 2).any { it.kind == Kinds.IDENTITY_ROTATE && it.recipient == carol.id })
        assertEquals(2, alice.identity.rotationProgress()?.waiting)
        assertFalse(alice.identity.requestSwitch(force = false), "nobody took it yet")

        assertTrue(alice.identity.cancelRotation())
        assertNull(alice.identity.ownRotation())
        assertNull(alice.secrets.pending)
        assertTrue(alice.db.outbox().all().filter { it.kind == Kinds.IDENTITY_ROTATE }.all { it.state == DeliveryState.CANCELLED.name })
        assertEquals(RotationBlock.NONE, alice.identity.rotationBlock())
    }
}
