package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianAgeRelease
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianConsentSync
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 9, findings 2 and 24: whose signed release ends the supervision on a guardian's phone. A guardian's phone
 * believes "the child was released" only from a guardian that it knows by its own records, and that has to keep
 * working for the families the app supports: two parents who never paired with each other, a parent who was added
 * later, and a parent whose lost phone was replaced by a new one (review B-05).
 */
internal class AgeReleaseKnownGuardiansAudit9Test : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    private fun wait(phone: Phone, from: Long, days: Int): Long {
        phone.realtimeMs += days * day
        return from + days * day
    }

    private fun profileOn(guardian: Phone, child: Phone): AgeProfile =
        guardian.share.familyLinks().single { it.childId == child.id && it.parentId == guardian.id }.childAgeProfile

    /** [signer] releases the child; returns what [onPhoneOf] made of the child's notice. */
    private fun releaseSeenBy(child: Phone, signer: Phone, onPhoneOf: Phone, at: Long): List<Outcome> {
        assertTrue(signer.share.releaseAge(child.id, at).isSuccess)
        deliver(signer, child, at + 1)
        assertEquals(AgeState.ADULT, child.share.ageState(), "the child's phone took the release")
        return deliver(child, onPhoneOf, at + 2)
    }

    private fun assertEnded(outcomes: List<Outcome>, guardian: Phone, child: Phone) {
        assertTrue(outcomes.isNotEmpty() && outcomes.none { it is Outcome.Rejected }, "$outcomes")
        assertEquals(AgeProfile.ADULT, profileOn(guardian, child), "the supervision ended on ${guardian.name}'s phone too")
        assertTrue(guardian.share.pendingGuardianInboxNow().isEmpty())
    }

    /** Mom founded the family, Dad was added with her approval. The parents are no contacts of each other. */
    private inner class TwoParents {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)

        init {
            link(child, mom, now)
            addGuardian(child, dad, approver = mom, at = now + 10)
            deliver(child, dad, now + 20); deliver(child, mom, now + 20)
            assertEquals(setOf(mom.id, dad.id), child.share.verifiedGuardianIds())
            assertNull(mom.db.contacts().get(dad.id)); assertNull(dad.db.contacts().get(mom.id))
        }
    }

    /** Mom's phone is lost; her new phone takes her place next to Dad, with Dad's approval (review B-05). */
    private inner class AfterSuccession {
        val family = TwoParents()
        val child = family.child
        val dad = family.dad
        val momNew = Phone("Mom new phone", 6)
        val at: Long

        init {
            child.knows(momNew); momNew.knows(child)
            val s = child.family.startSuccession(family.mom.id, momNew.id, now + 200).getOrThrow()
            deliver(child, momNew, now + 201)
            assertNotNull(momNew.share.respondFamilyLink(s.newLinkId, true, now + 202))
            deliver(momNew, child, now + 203)
            // Dad's phone shows the notice: the veto period runs from that confirmation.
            deliver(child, dad, now + 204)
            // Next to a guardian who can answer, the new phone needs that guardian's ordinary approval.
            approveAll(child, dad, now + 205)
            child.family.maintenance(child.id, now + 210)
            // Audit 10 (4): the week is over and Dad's phone, which confirmed the notice, is heard from once more.
            val t = heardAfterPeriod(child, dad, wait(child, now + 300, 7))
            child.family.maintenance(child.id, t)
            assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
            assertEquals(setOf(dad.id, momNew.id), child.share.verifiedGuardianIds())
            deliver(child, momNew, t + 5); deliver(child, dad, t + 5)
            at = t + 10
        }
    }

    // ------------------------------------------------------------------ a parent added later

    @Test
    fun `a release by the parent who was added later ends the supervision on the founder's phone`() {
        val f = TwoParents()
        // Mom approved the addition of Dad herself. She has no contact of him; his key comes with the notice.
        assertEnded(releaseSeenBy(f.child, signer = f.dad, onPhoneOf = f.mom, at = now + 30), f.mom, f.child)
    }

    @Test
    fun `a release by the founder ends the supervision on the later parent's phone once the two paired in person`() {
        val f = TwoParents()
        f.dad.knows(f.mom)
        // Mom signed the addition of Dad, and Dad met her phone: she is a guardian that his phone knows.
        assertEnded(releaseSeenBy(f.child, signer = f.mom, onPhoneOf = f.dad, at = now + 30), f.dad, f.child)
    }

    @Test
    fun `without pairing the later parent's phone cannot tell the founder's release from a forgery`() {
        val f = TwoParents()
        val outcomes = releaseSeenBy(f.child, signer = f.mom, onPhoneOf = f.dad, at = now + 30)
        // Everything Dad's phone has about Mom came through the child's phone. The release is real and the child is
        // released on its own phone; Dad's phone keeps the supervision until the link is ended or the parents pair.
        assertTrue(outcomes.any { it is Outcome.Rejected }, "$outcomes")
        assertEquals(AgeProfile.MINOR, profileOn(f.dad, f.child))
    }

    @Test
    fun `a guardian whose phone could not check the other one's release ends the supervision with its own`() {
        val f = TwoParents()
        releaseSeenBy(f.child, signer = f.mom, onPhoneOf = f.dad, at = now + 30)
        assertEquals(AgeProfile.MINOR, profileOn(f.dad, f.child))
        // Dad releases the child himself. The child is an adult already and nothing changes on its phone, but Dad's
        // phone gets his own release back and believes that one.
        assertTrue(f.dad.share.releaseAge(f.child.id, now + 40).isSuccess)
        assertTrue(deliver(f.dad, f.child, now + 41).all { it is Outcome.Stale })
        assertEquals(AgeState.ADULT, f.child.share.ageState())
        assertEnded(deliver(f.child, f.dad, now + 42), f.dad, f.child)
        // The link stays, as a link between adults.
        assertEquals(1, f.dad.share.familyLinks().count { it.childId == f.child.id && it.status == FamilyLinkStatus.VERIFIED })
    }

    @Test
    fun `a guardian's own release comes back and ends the supervision on its phone`() {
        val f = TwoParents()
        assertEnded(releaseSeenBy(f.child, signer = f.dad, onPhoneOf = f.dad, at = now + 30), f.dad, f.child)
    }

    // ------------------------------------------------------------------ a successor

    @Test
    fun `a release by the successor ends the supervision on the other guardian's phone`() {
        val f = AfterSuccession()
        assertNull(f.dad.db.contacts().get(f.momNew.id), "Dad approved the new phone and never paired with it")
        assertEnded(releaseSeenBy(f.child, signer = f.momNew, onPhoneOf = f.dad, at = f.at), f.dad, f.child)
    }

    @Test
    fun `a release by the other guardian ends the supervision on the successor's phone`() {
        val f = AfterSuccession()
        // Dad signed the addition of the new phone; the two met, as they did before the old phone was lost.
        f.momNew.knows(f.dad)
        assertEnded(releaseSeenBy(f.child, signer = f.dad, onPhoneOf = f.momNew, at = f.at), f.momNew, f.child)
    }

    @Test
    fun `without pairing the successor's phone cannot tell the other guardian's release from a forgery either`() {
        val f = AfterSuccession()
        assertNull(f.momNew.db.contacts().get(f.dad.id))
        val outcomes = releaseSeenBy(f.child, signer = f.dad, onPhoneOf = f.momNew, at = f.at)
        // Dad's approval of the new phone, and Dad's key, reached the new phone only through the child's phone.
        assertTrue(outcomes.any { it is Outcome.Rejected }, "$outcomes")
        assertEquals(AgeProfile.MINOR, profileOn(f.momNew, f.child))
        // The way out is the one a parent who was added later has: the new phone's own release.
        assertTrue(f.momNew.share.releaseAge(f.child.id, f.at + 10).isSuccess)
        assertTrue(deliver(f.momNew, f.child, f.at + 11).all { it is Outcome.Stale })
        assertEnded(deliver(f.child, f.momNew, f.at + 12), f.momNew, f.child)
    }

    @Test
    fun `the new phone of the only guardian releases the child and sees it done`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val momNew = Phone("Mom new phone", 3)
        link(child, mom, now)
        child.knows(momNew); momNew.knows(child)
        val s = child.family.startSuccession(mom.id, momNew.id, now + 100).getOrThrow()
        deliver(child, momNew, now + 101)
        assertNotNull(momNew.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(momNew, child, now + 103)
        // The lost phone confirms nothing, so the child's phone waits four weeks.
        var t = now + 200
        for (days in listOf(3, 4, 20, 1)) {
            t = wait(child, t, days)
            child.family.maintenance(child.id, t)
        }
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(momNew.id), child.share.verifiedGuardianIds())
        deliver(child, momNew, t + 2)

        assertEnded(releaseSeenBy(child, signer = momNew, onPhoneOf = momNew, at = t + 10), momNew, child)
    }

    // ------------------------------------------------------------------ who is no guardian

    private fun decision(signer: Phone, guardianId: String, req: GuardianConsentRequest, at: Long): GuardianDecision {
        val unsigned = GuardianDecision(
            verdict = ConsentVerdict.APPROVED, requestId = req.requestId, guardianId = guardianId, childId = req.childId,
            requestDigest = ConsentCanonical.requestDigestHex(req), decidedAtMs = at, signatureHex = "",
        )
        return unsigned.copy(signatureHex = bytesToHex(signer.keys.sign(ConsentCanonical.decision(unsigned))))
    }

    /** What a changed app on the child's phone sends as its own, straight to the guardian's receiver. */
    private fun fromChild(child: Phone, to: Phone, kind: String, objectId: String, payload: String, at: Long): Outcome =
        to.receiver.receive(child.id, Wire.encode(MessageBuilder(child.id).build(to.id, kind, "forged", objectId, at, payload, at)), at)

    private fun releaseNotice(child: Phone, to: Phone, signer: Phone, linkId: String, at: Long): Outcome {
        val unsigned = GuardianAgeRelease(
            guardianId = signer.id, childId = child.id, linkId = linkId, nonce = "0a".repeat(16), issuedAtMs = at,
            expiresAtMs = at + 60_000, signatureHex = "",
        )
        val signed = unsigned.copy(
            signatureHex = bytesToHex(signer.keys.sign(ConsentCanonical.ageRelease(unsigned))), signerKeyB64 = signer.keys.publicKeyB64,
        )
        return fromChild(child, to, Kinds.GUARDIAN_AGE_RELEASED, signed.nonce, Wire.json.encodeToString(GuardianAgeRelease.serializer(), signed), at)
    }

    private fun sync(child: Phone, to: Phone, at: Long, record: ConsentRecord, keys: Map<String, String> = emptyMap()): Outcome = fromChild(
        child, to, Kinds.GUARDIAN_CONSENT_SYNC, "sync-$at",
        Wire.json.encodeToString(GuardianConsentSync.serializer(), GuardianConsentSync(childId = child.id, records = listOf(record), sentAtMs = at, guardianKeys = keys)),
        at,
    )

    @Test
    fun `a contact whom only the child's phone presents as somebody who decided cannot release the child`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val friend = Phone("Friend", 3)
        val l = link(child, mom, now)
        mom.knows(friend)
        // The child's phone reports a request Mom never saw, addressed to Mom and to her contact, approved by the
        // contact with a real signature. Until this fix that made the contact "a guardian whose decision this phone holds".
        val made = GuardianConsentPolicy.newRequest("vymyslena", "ab".repeat(16), setOf(mom.id, friend.id), grant(child, "g-x", setOf(friend.id)), 1L, null, now + 5)
        sync(child, mom, now + 10, ConsentRecord(made, ConsentStatus.APPROVED, decision(friend, friend.id, made, now + 6)))

        val out = releaseNotice(child, mom, signer = friend, linkId = l.id, at = now + 20)
        assertTrue(out is Outcome.Rejected, "$out")
        assertEquals(AgeProfile.MINOR, profileOn(mom, child))
    }

    @Test
    fun `a guardian that the child's phone made up cannot release the child even with its key at hand`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        val ghost = Phone("Ghost", 9)
        val l = link(child, mom, now)
        addGuardian(child, dad, approver = mom, at = now + 10)
        deliver(child, mom, now + 20)
        // "Dad approved a third guardian": the request names the made-up identity with its real key digest, the
        // approval under Dad's name is signed with the made-up key. Mom's phone has no key of Dad to refute it with.
        val digest = ConsentCanonical.sha256Hex(Base64.getDecoder().decode(ghost.keys.publicKeyB64))
        val add = GuardianConsentPolicy.newGuardianAddRequest("vymysleny-rodic", "cd".repeat(16), setOf(mom.id, dad.id), child.id, ghost.id, "Ghost", digest, 1L, now + 25)
        sync(child, mom, now + 30, ConsentRecord(add, ConsentStatus.APPROVED, decision(ghost, dad.id, add, now + 26)), keys = mapOf(ghost.id to ghost.keys.publicKeyB64))
        assertEquals(ConsentStatus.APPROVED, mom.share.consent.item(add.requestId)?.status, "stored as the child's phone says it")

        val out = releaseNotice(child, mom, signer = ghost, linkId = l.id, at = now + 40)
        assertTrue(out is Outcome.Rejected, "$out")
        assertEquals(AgeProfile.MINOR, profileOn(mom, child))
    }
}
