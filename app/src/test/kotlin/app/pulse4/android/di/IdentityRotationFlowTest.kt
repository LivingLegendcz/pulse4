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
        joinInvited(alice, bob, now + 2)
        val versionBefore = bob.share.groups().getValue("c1").version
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
        assertEquals(versionBefore + 1, update.maxOf { it.objectVersion })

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
        // A circle the new identity founds is bound to it and signed with the new key: Bob takes it without a question.
        val swim = alice.share.newCircle("Swim", setOf(bob.id))
        alice.share.saveAndBroadcastGroup(swim)
        assertTrue(deliver(alice, bob, now + 23).any { it is Outcome.Applied })
        assertEquals(newAlice, bob.share.groups().getValue(swim.id).adminId)
        assertEquals(emptyList(), bob.share.circleInvitations())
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
    fun `a rotation can be cancelled only before its notices leave the phone`() {
        rotationCancelWindowMs = IdentityService.CANCEL_WINDOW_MS
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val carol = Phone("Carol", 3)
        adults(alice, bob, carol)
        alice.knows(bob)
        val started = alice.identity.startRotation(now).getOrThrow()
        assertEquals(now + IdentityService.CANCEL_WINDOW_MS, started.cancellableUntilMs)
        // A contact paired meanwhile gets the notice too, and it waits like the others.
        alice.knows(carol)
        alice.share.planAndEnqueue(now + 1)
        assertEquals(2, alice.identity.rotationProgress(now + 2)?.waiting)
        assertTrue(alice.outbox.due(now + 2).none { it.kind == Kinds.IDENTITY_ROTATE }, "nothing about the rotation leaves during the time to cancel")
        assertFalse(alice.identity.requestSwitch(force = true, nowMs = now + 2), "a switch now would throw the notices away unsent")

        assertTrue(alice.identity.cancelRotation(now + 3))
        assertNull(alice.identity.ownRotation())
        assertNull(alice.secrets.pending)
        assertTrue(alice.db.outbox().all().filter { it.kind == Kinds.IDENTITY_ROTATE }.all { it.state == DeliveryState.CANCELLED.name })
        assertTrue(alice.outbox.due(now + 10 * IdentityService.CANCEL_WINDOW_MS).none { it.kind == Kinds.IDENTITY_ROTATE })
        assertEquals(RotationBlock.NONE, alice.identity.rotationBlock())
    }

    @Test
    fun `a rotation whose notice may have left cannot be cancelled even when nobody answered`() {
        // A notice handed to the network cannot be called back: the contact may take it days later from a propagation
        // node. Cancelling then threw the new key away and the contact followed a key that no longer existed.
        rotationCancelWindowMs = IdentityService.CANCEL_WINDOW_MS
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob); bob.knows(alice)
        val started = alice.identity.startRotation(now).getOrThrow()
        val due = now + IdentityService.CANCEL_WINDOW_MS

        // The time to cancel is over: the notice is due and may be on its way, although the outbox row looks untouched.
        assertTrue(alice.outbox.due(due).any { it.kind == Kinds.IDENTITY_ROTATE && it.recipient == bob.id })
        assertEquals(false, alice.identity.rotationProgress(due)?.cancellable)
        assertFalse(alice.identity.cancelRotation(due))
        assertNotNull(alice.secrets.pending, "the new key stays: a contact may already follow it")

        // Bob takes it; the answer has not come back yet, and Alice's phone still must not cancel.
        val notice = alice.outbox.due(due).single { it.kind == Kinds.IDENTITY_ROTATE }
        assertIs<Outcome.Applied>(bob.receiver.receive(alice.id, notice.wire, due + 1))
        assertEquals(0, alice.identity.rotationProgress(due + 2)?.applied)
        assertFalse(alice.identity.cancelRotation(due + 2))
        assertNotNull(bob.db.contacts().get(started.newId))
        assertEquals(started.newId, IdentityKeys.of(assertNotNull(alice.secrets.pending)).id)
    }

    @Test
    fun `a manual sync during the time to cancel ends it`() {
        rotationCancelWindowMs = IdentityService.CANCEL_WINDOW_MS
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob)
        alice.identity.startRotation(now).getOrThrow()
        assertEquals(true, alice.identity.rotationProgress(now + 1)?.cancellable)

        // "Synchronise now" makes every waiting message due at once, the notice included.
        alice.outbox.resetBackoffForManualSync(now + 2)
        assertTrue(alice.outbox.due(now + 3).any { it.kind == Kinds.IDENTITY_ROTATE })

        assertEquals(false, alice.identity.rotationProgress(now + 3)?.cancellable)
        assertFalse(alice.identity.cancelRotation(now + 3))
        assertNotNull(alice.secrets.pending)
    }

    @Test
    fun `a rotation to an identity somebody gave up is refused`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val carol = Phone("Carol", 3)
        adults(alice, bob, carol)
        alice.knows(bob); bob.knows(alice, carol)
        val oldAlice = alice.id
        val oldAliceKeys = alice.keys
        alice.identity.startRotation(now).getOrThrow()
        assertIs<Outcome.Applied>(deliver(alice, bob, now + 1).single())
        assertNotNull(bob.identity.aliases().aliasOf(oldAlice))

        // Whoever still holds Alice's old key (an old backup, a stolen phone) signs it in as Carol's "new" key.
        val unsigned = IdentityRotationPolicy.unsigned(carol.id, carol.keys.publicKeyB64, oldAlice, oldAliceKeys.publicKeyB64, now + 2)
        val bytes = IdentityRotationCanonical.bytes(unsigned)
        val record = unsigned.copy(oldSignatureHex = bytesToHex(carol.keys.sign(bytes)), newSignatureHex = bytesToHex(oldAliceKeys.sign(bytes)))
        val payload = Wire.json.encodeToString(IdentityRotationNotice.serializer(), IdentityRotationNotice(rotation = record))
        val msg = MessageBuilder(carol.id).build(bob.id, Kinds.IDENTITY_ROTATE, "identity", carol.id, now + 2, payload, now + 2)

        assertIs<Outcome.Rejected>(bob.receiver.receive(carol.id, Wire.encode(msg), now + 3))
        assertNotNull(bob.db.contacts().get(carol.id), "Carol stays who she was")
        assertNull(bob.db.contacts().get(oldAlice), "the retired identity does not come back")
        assertNull(bob.identity.aliases().aliasOf(carol.id))
    }

    @Test
    fun `the own switch supersedes the requests that ask the old identity and no others`() {
        val dad = Phone("Dad", 1)
        val bob = Phone("Bob", 2)
        adults(dad, bob)
        dad.knows(bob); bob.knows(dad)
        val oldDad = dad.id
        fun pending(id: String, asked: String, name: String) {
            val request = app.pulse4.sharing.GuardianConsentPolicy.newGuardianAddRequest(
                requestId = id, nonce = "n-$id", existingGuardianIds = setOf(asked), childId = "kid", newGuardianId = "aunt",
                newGuardianName = name, newGuardianKeyDigest = "d", permissionVersion = 1L, nowMs = now,
            )
            dad.db.guardianConsents().upsert(
                app.pulse4.android.data.GuardianConsentRow(
                    id, ConsentRole.GUARDIAN_IN.name, "kid", request.subject.name, request.subjectId, null, 1L,
                    app.pulse4.sharing.ConsentStatus.PENDING.name, now, request.expiresAtMs, null,
                    Wire.json.encodeToString(app.pulse4.sharing.GuardianConsentRequest.serializer(), request), null, null,
                ),
            )
        }
        pending("asks-me", asked = oldDad, name = "Aunt")
        // The old id is only part of a name here; the request asks somebody else.
        pending("asks-another", asked = "another-guardian", name = "Aunt of $oldDad")

        dad.identity.startRotation(now).getOrThrow()
        deliver(dad, bob, now + 1)
        assertTrue(dad.identity.requestSwitch(force = false))
        assertTrue(dad.restart(now + 2))

        val status = dad.db.guardianConsents().byRole(ConsentRole.GUARDIAN_IN.name).associate { it.requestId to it.status }
        assertEquals(app.pulse4.sharing.ConsentStatus.SUPERSEDED.name, status["asks-me"], "the old key can no longer sign an answer")
        assertEquals(app.pulse4.sharing.ConsentStatus.PENDING.name, status["asks-another"])
    }

    @Test
    fun `an alias left behind by a change that never happened does not answer for it`() {
        // A receive that is rolled back after the handler ran leaves the alias in the settings cache while the contact
        // is still there under its old id. The notice then got "already applied" for an answer and nothing moved.
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob); bob.knows(alice)
        val oldAlice = alice.id
        val started = alice.identity.startRotation(now).getOrThrow()
        app.pulse4.android.data.IdentityAliasStore.add(
            bob.settings::getRaw, bob.settings::put,
            app.pulse4.sharing.IdentityAlias(oldAlice, started.newId, alice.keys.publicKeyB64, IdentityChangeKind.SIGNED_ROTATION, now),
        )

        assertIs<Outcome.Applied>(deliver(alice, bob, now + 1).single())
        assertNull(bob.db.contacts().get(oldAlice))
        assertNotNull(bob.db.contacts().get(started.newId))
        // The same notice once more is the ordinary "already applied".
        val again = alice.db.outbox().all().single { it.kind == Kinds.IDENTITY_ROTATE }
        assertIs<Outcome.Duplicate>(bob.receiver.receive(oldAlice, again.wire, now + 2))
    }

    @Test
    fun `a notice repeated after its answer was lost is answered again`() {
        // The answer to a notice goes out once. When it got lost, the repeated notice came from an identity that was no
        // longer a contact and was dropped without a word: the contact had followed and this phone never learned it.
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob); bob.knows(alice)
        val oldAlice = alice.id
        alice.identity.startRotation(now).getOrThrow()
        val notice = alice.db.outbox().all().single { it.kind == Kinds.IDENTITY_ROTATE }

        assertIs<Outcome.Applied>(bob.receiver.receive(oldAlice, notice.wire, now + 1))
        assertEquals(RotationContactState.WAITING, assertNotNull(alice.identity.rotationProgress(now + 2)).contacts.single().state)

        val again = assertIs<Outcome.Duplicate>(bob.receiver.receive(oldAlice, notice.wire, now + 3))
        alice.outbox.onAck(bob.id, Wire.json.decodeFromString(app.pulse4.sync.Ack.serializer(), assertNotNull(again.ack).payload))
        assertTrue(assertNotNull(alice.identity.rotationProgress(now + 4)).complete, "Alice learns that Bob followed")
    }

    @Test
    fun `the phone that follows a contact's new key reports it once, and a broken notifier undoes nothing`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        adults(alice, bob)
        alice.knows(bob); bob.knows(alice)
        val oldAlice = alice.id
        val started = alice.identity.startRotation(now).getOrThrow()
        val notice = alice.db.outbox().all().single { it.kind == Kinds.IDENTITY_ROTATE }
        bob.noticeFailure = IllegalStateException("the notifier is broken")

        assertIs<Outcome.Applied>(bob.receiver.receive(oldAlice, notice.wire, now + 1))
        assertIs<Outcome.Duplicate>(bob.receiver.receive(oldAlice, notice.wire, now + 2))

        assertEquals(listOf(started.newId), bob.rotatedContacts, "told once, with the id the contact has now")
        assertNotNull(bob.db.contacts().get(started.newId), "and the change stays although the notifier failed")
        assertNull(bob.db.contacts().get(oldAlice))
    }

    @Test
    fun `an identity somebody gave up gets nothing but the answer to its own change`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        val carol = Phone("Carol", 3)
        adults(alice, bob, carol)
        alice.knows(bob); bob.knows(alice, carol)
        val oldAlice = alice.id
        val started = alice.identity.startRotation(now).getOrThrow()
        val state = assertNotNull(alice.identity.ownRotation())
        assertIs<Outcome.Applied>(deliver(alice, bob, now + 1).single())
        fun rotate(from: String, payload: IdentityRotationNotice, at: Long) = bob.receiver.receive(
            from,
            Wire.encode(
                MessageBuilder(from).build(
                    recipient = bob.id, kind = Kinds.IDENTITY_ROTATE, objectType = "identity", objectId = payload.rotation.oldId,
                    objectVersion = at, payload = Wire.json.encodeToString(IdentityRotationNotice.serializer(), payload), nowMs = at,
                ),
            ),
            at,
        )

        val receipts = bob.db.inbox().lastReceiptMark(oldAlice)
        // The same change in a new message, and a record that does not hold: no answer and nothing kept. Only the
        // very message that was applied is answered again (the test above).
        assertNull(assertIs<Outcome.Rejected>(rotate(oldAlice, IdentityRotationNotice(rotation = state.rotation), now + 2)).ack)
        val forged = state.rotation.copy(newSignatureHex = state.rotation.oldSignatureHex)
        assertNull(assertIs<Outcome.Rejected>(rotate(oldAlice, IdentityRotationNotice(rotation = forged), now + 3)).ack)
        assertEquals(receipts, bob.db.inbox().lastReceiptMark(oldAlice), "a retired identity writes nothing")
        // Another kind of message from the old identity: an unknown sender, as before.
        val other = MessageBuilder(oldAlice).build(
            recipient = bob.id, kind = Kinds.MEMBERSHIP_UPDATE, objectType = "group", objectId = "c1", objectVersion = 1, payload = "{}", nowMs = now + 4,
        )
        val refused = assertIs<Outcome.Rejected>(bob.receiver.receive(oldAlice, Wire.encode(other), now + 4))
        assertEquals(app.pulse4.sync.RejectReason.UNKNOWN_CONTACT to null, refused.reason to refused.ack)
        // A contact that names somebody else's change learns nothing from the answer: it is the same refusal whether
        // this phone knows that change or not.
        val known = assertIs<Outcome.Rejected>(rotate(carol.id, IdentityRotationNotice(rotation = state.rotation), now + 5))
        val unknown = assertIs<Outcome.Rejected>(
            rotate(carol.id, IdentityRotationNotice(rotation = state.rotation.copy(oldId = "nobody", newId = "nobody-new")), now + 6),
        )
        assertEquals(app.pulse4.sync.RejectReason.NOT_PERMITTED, known.reason)
        assertEquals(known.reason, unknown.reason)
        assertNotNull(bob.db.contacts().get(started.newId), "and nothing moved")
    }

    @Test
    fun `a change of identity that is rolled back leaves no alias behind`() {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val next = Phone("Mom new phone", 3)
        kid.knows(mom, next)

        assertFailsWith<IllegalStateException> {
            kid.identity.applyGuardianSuccession(
                kid.id, mom.id, mom.keys.publicKeyB64, next.contact(), now,
                before = {}, retire = {}, after = { error("the end of the change failed") },
            )
        }

        assertNotNull(kid.db.contacts().get(mom.id), "the database rolled the change back")
        assertNull(kid.identity.aliases().aliasOf(mom.id), "and the settings cache must not keep answering for it")
    }
}
