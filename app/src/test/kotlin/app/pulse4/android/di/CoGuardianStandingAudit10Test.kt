package app.pulse4.android.di

import app.pulse4.android.data.IdentityAliasStore
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.DecisionProof
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianConsentSync
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.IdentityAlias
import app.pulse4.sharing.IdentityChangeKind
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Audit 10, findings 8, 10 and 24: whose word counts as a guardian's on a guardian's phone. Every forged message
 * here goes straight to the guardian's receiver in the child's name, as a changed app on the child's phone would
 * send it.
 */
internal class CoGuardianStandingAudit10Test : IdentityWorld() {

    private fun keyDigest(publicKeyB64: String) = ConsentCanonical.sha256Hex(Base64.getDecoder().decode(publicKeyB64))

    private fun decision(signer: IdentityKeys, req: GuardianConsentRequest, at: Long, verdict: ConsentVerdict = ConsentVerdict.APPROVED): GuardianDecision {
        val unsigned = GuardianDecision(
            verdict = verdict, requestId = req.requestId, guardianId = signer.id, childId = req.childId,
            requestDigest = ConsentCanonical.requestDigestHex(req), decidedAtMs = at, signatureHex = "",
        )
        return unsigned.copy(signatureHex = bytesToHex(signer.sign(ConsentCanonical.decision(unsigned))))
    }

    /** A consent sync as a changed app on the child's phone would send it. */
    private fun forgedSync(child: Phone, to: Phone, at: Long, vararg records: ConsentRecord, keys: Map<String, String> = emptyMap()): Outcome {
        val payload = Wire.json.encodeToString(
            GuardianConsentSync.serializer(),
            GuardianConsentSync(childId = child.id, records = records.toList(), sentAtMs = at, guardianKeys = keys),
        )
        val msg = MessageBuilder(child.id).build(to.id, Kinds.GUARDIAN_CONSENT_SYNC, "consent_sync", "forged-$at", 1, payload, at)
        return to.receiver.receive(child.id, Wire.encode(msg), at)
    }

    /** The guardian's rows as its screens get them: with how each decision is known. */
    private fun shown(guardian: Phone): List<ConsentItem> =
        guardian.share.consent.withCoGuardianProof(guardian.share.consent.items(ConsentRole.GUARDIAN_IN))

    private fun known(guardian: Phone, child: Phone): Set<String> = guardian.share.consent.coGuardians.trust(guardian.id, child.id).knownGuardians

    private fun nonce(n: Int) = "%032x".format(n)

    // ------------------------------------------------------------------ finding 8

    @Test
    fun `a child that changed its key before the supervision cannot make itself a guardian with the old key`() {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        assertTrue(mom.share.declareAge(AgeState.ADULT, now))
        kid.knows(mom); mom.knows(kid)
        // The child changes its key while nobody supervises it; mom's phone follows the signed change.
        val before = kid.keys
        kid.identity.startRotation(now + 1).getOrThrow()
        assertTrue(deliver(kid, mom, now + 2).any { it is Outcome.Applied })
        assertTrue(kid.identity.requestSwitch(force = false))
        assertTrue(kid.restart(now + 3))
        assertEquals(kid.id, mom.identity.aliases().current(before.id))
        link(kid, mom, now + 10)

        // The changed app kept the former key. Under the id it has now, it names the former id as the guardian who
        // "adds" mom, and signs with the former key; then the same hand "approves" a sharing.
        val add = GuardianConsentPolicy.newGuardianAddRequest(
            "forged-add", nonce(1), setOf(before.id), kid.id, mom.id, "Mom", keyDigest(mom.keys.publicKeyB64), 1L, now + 20,
        )
        forgedSync(kid, mom, now + 22, ConsentRecord(add, ConsentStatus.APPROVED, decision(before, add, now + 21)))
        val share = GuardianConsentPolicy.newRequest(
            "forged-share", nonce(2), setOf(mom.id, before.id), grant(kid, "g-x", setOf("somebody")), 1L, null, now + 30,
        )
        forgedSync(kid, mom, now + 32, ConsentRecord(share, ConsentStatus.APPROVED, decision(before, share, now + 31)))

        assertEquals(setOf(mom.id), known(mom, kid), "the child is no guardian of itself")
        val row = shown(mom).singleOrNull { it.requestId == "forged-share" }
        assertTrue(row == null || row.proof == DecisionProof.UNVERIFIED, "the child's own signature is shown as a guardian's decision")
    }

    // ------------------------------------------------------------------ finding 10

    @Test
    fun `a co-guardian approved under an earlier supervision has no standing under a new one`() {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val former = Phone("Former guardian", 3)
        link(kid, mom, now)
        addGuardian(kid, former, approver = mom, at = now + 10)
        assertEquals(setOf(mom.id, former.id), known(mom, kid), "while that supervision lasts, mom's phone knows whom she added")

        // Both supervisions end, and later mom alone becomes the child's guardian again.
        assertTrue(mom.share.revokeFamilyLink(mom.share.familyLinks().single { it.childId == kid.id }.id, now + 20).isSuccess)
        deliver(mom, kid, now + 21)
        assertTrue(former.share.revokeFamilyLink(former.share.familyLinks().single { it.childId == kid.id }.id, now + 22).isSuccess)
        deliver(former, kid, now + 23)
        assertTrue(kid.share.verifiedGuardianIds().isEmpty())
        link(kid, mom, now + 100)
        assertEquals(setOf(mom.id), kid.share.verifiedGuardianIds())

        // Mom's old approval of the addition is still on her phone, but it belongs to the supervision that ended.
        assertEquals(setOf(mom.id), known(mom, kid), "standing comes from the supervision as it is now")
        // The former guardian works with the child: a new sharing "approved" by it is the child's word, no more.
        val share = GuardianConsentPolicy.newRequest(
            "after-relink", nonce(3), setOf(mom.id, former.id), grant(kid, "g-y", setOf("somebody")), 1L, null, now + 110,
        )
        forgedSync(
            kid, mom, now + 112, ConsentRecord(share, ConsentStatus.APPROVED, decision(former.keys, share, now + 111)),
            keys = mapOf(former.id to former.keys.publicKeyB64),
        )
        val row = shown(mom).singleOrNull { it.requestId == "after-relink" }
        assertTrue(row == null || row.proof == DecisionProof.UNVERIFIED, "a former guardian's signature is shown as a guardian's decision")
        // And its release does not end mom's new supervision on her phone.
        assertTrue(former.share.releaseAge(kid.id, now + 120).isFailure || deliver(former, kid, now + 121).none { it is Outcome.Applied })
        assertEquals(AgeState.MINOR, kid.share.ageState())
    }

    // ------------------------------------------------------------------ finding 24

    /** Mom and dad are guardians, and mom paired with dad in person; the child asks both to approve a sharing. */
    private inner class Parents {
        val kid = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        val coach = Phone("Coach", 4)

        init {
            link(kid, mom, now)
            addGuardian(kid, dad, approver = mom, at = now + 10)
            deliver(kid, dad, now + 20); deliver(kid, mom, now + 20)
            mom.knows(dad); dad.knows(mom)
            kid.knows(coach)
            assertEquals(setOf(mom.id, dad.id), known(mom, kid))
        }

        /** The child asks for a sharing; both parents' phones get the request. Returns the request. */
        fun ask(grantId: String, at: Long): GuardianConsentRequest {
            val req = kid.share.consent.requestGuardianConsent(grant(kid, grantId, setOf(coach.id)), at).getOrThrow()
            deliver(kid, mom, at + 1); deliver(kid, dad, at + 1)
            return req
        }
    }

    @Test
    fun `a key that was replaced by a signed change vouches only for what this phone already held`() {
        val f = Parents()
        // Dad approves the first sharing with the key he has; mom's phone learns it from the child's phone and checks it.
        val first = f.ask("g-1", now + 30)
        assertTrue(f.dad.share.decideConsent(first.requestId, true, now + 32).isSuccess)
        deliver(f.dad, f.kid, now + 33)
        deliver(f.kid, f.mom, now + 34)
        assertEquals(DecisionProof.VERIFIED, shown(f.mom).single { it.requestId == first.requestId }.proof)
        val second = f.ask("g-2", now + 40)

        // Dad changes his key; mom's phone follows the signed change. The old key is retired.
        val old = f.dad.keys
        f.dad.identity.startRotation(now + 50).getOrThrow()
        assertTrue(deliver(f.dad, f.mom, now + 51).any { it is Outcome.Applied })
        assertEquals(old.id, f.mom.identity.aliases().aliasOf(old.id)?.oldId)
        assertEquals(DecisionProof.VERIFIED, shown(f.mom).single { it.requestId == first.requestId }.proof, "what it signed in its time stays checked")

        // Whoever holds the retired key now signs an approval of the second sharing with it; the child's phone passes it on.
        forgedSync(f.kid, f.mom, now + 61, ConsentRecord(second, ConsentStatus.APPROVED, decision(old, second, now + 60)))
        val row = shown(f.mom).single { it.requestId == second.requestId }
        assertEquals(ConsentStatus.PENDING, row.status, "mom is still asked")
        assertTrue(row.proof != DecisionProof.VERIFIED && row.proof != DecisionProof.OWN)
        assertEquals(DecisionProof.VERIFIED, shown(f.mom).single { it.requestId == first.requestId }.proof)
    }

    @Test
    fun `a key that was replaced in person vouches for nothing and lends the new identity no standing`() {
        val f = Parents()
        val first = f.ask("g-1", now + 30)
        assertTrue(f.dad.share.decideConsent(first.requestId, true, now + 32).isSuccess)
        deliver(f.dad, f.kid, now + 33)
        deliver(f.kid, f.mom, now + 34)
        val second = f.ask("g-2", now + 40)

        // Dad's phone is lost or stolen. Mom pairs with his new phone and confirms in person that it replaces the old one.
        val old = f.dad.keys
        val dadNew = Phone("Dad new phone", 5)
        f.mom.knows(dadNew)
        f.mom.identity.confirmNewIdentity(old.id, dadNew.id, now + 50).getOrThrow()
        assertEquals(setOf(f.mom.id), known(f.mom, f.kid) - old.id, "the new identity is no guardian until it is added as one")
        assertTrue(dadNew.id !in known(f.mom, f.kid))

        // The lost key signs an approval of the second sharing; the child's phone passes it on, with the key.
        forgedSync(
            f.kid, f.mom, now + 61, ConsentRecord(second, ConsentStatus.APPROVED, decision(old, second, now + 60)),
            keys = mapOf(old.id to old.publicKeyB64),
        )
        val row = shown(f.mom).single { it.requestId == second.requestId }
        assertEquals(ConsentStatus.PENDING, row.status, "mom is still asked")
        assertTrue(row.proof != DecisionProof.VERIFIED && row.proof != DecisionProof.OWN)
        // Nothing that key ever signed is shown as a checked decision of a guardian any more.
        assertTrue(shown(f.mom).none { it.decision?.guardianId == old.id && it.proof == DecisionProof.VERIFIED })
    }

    // ------------------------------------------------------------------ finding 24 meets finding 22

    /**
     * Many contacts changed their key once each: [count] entries in the record of key changes of [phone], written
     * from [firstAt] on, as the phone itself would have written them (audit 10, finding 22).
     */
    private fun otherKeyChanges(phone: Phone, count: Int, firstAt: Long) {
        val entries = phone.identity.aliases().entries + (0 until count).map { i ->
            IdentityAlias("contact-$i-old", "contact-$i-new", "key-$i", IdentityChangeKind.SIGNED_ROTATION, firstAt + i)
        }
        phone.settings.put(IdentityAliasStore.KEY, IdentityAliasStore.encode(entries))
    }

    /** One more contact of [phone] changes its key, and the phone follows the signed change. */
    private fun contactChangesKey(phone: Phone, name: String, seed: Int, at: Long) {
        val contact = Phone(name, seed)
        phone.knows(contact); contact.knows(phone)
        contact.identity.startRotation(at).getOrThrow()
        assertTrue(deliver(contact, phone, at + 1).any { it is Outcome.Applied }, "precondition: $name's change is followed")
    }

    @Test
    fun `a full record of key changes does not give a key that was replaced in person its word back`() {
        val f = Parents()
        val second = f.ask("g-2", now + 40)
        val old = f.dad.keys
        val dadNew = Phone("Dad new phone", 5)
        f.mom.knows(dadNew)
        f.mom.identity.confirmNewIdentity(old.id, dadNew.id, now + 50).getOrThrow()

        // The record of key changes on mom's phone fills up (many contacts, one change each), and two more follow.
        otherKeyChanges(f.mom, IdentityAliasStore.MAX_ENTRIES - 1, now + 100)
        contactChangesKey(f.mom, "Aunt", 6, now + 10_000)
        contactChangesKey(f.mom, "Uncle", 7, now + 20_000)
        assertEquals(IdentityAliasStore.MAX_ENTRIES, f.mom.identity.aliases().entries.size, "precondition: the record is full and lost entries")

        // The lost key signs an approval; the child's phone passes it on, with the key.
        forgedSync(
            f.kid, f.mom, now + 30_000, ConsentRecord(second, ConsentStatus.APPROVED, decision(old, second, now + 29_000)),
            keys = mapOf(old.id to old.publicKeyB64),
        )
        val row = shown(f.mom).single { it.requestId == second.requestId }
        assertEquals(ConsentStatus.PENDING, row.status, "mom is still asked")
        assertTrue(row.proof != DecisionProof.VERIFIED && row.proof != DecisionProof.OWN)
        assertTrue(shown(f.mom).none { it.decision?.guardianId == old.id && it.proof == DecisionProof.VERIFIED })
    }

    @Test
    fun `a full record of key changes does not give a key that was replaced by a signed change more than it had`() {
        val f = Parents()
        val first = f.ask("g-1", now + 30)
        assertTrue(f.dad.share.decideConsent(first.requestId, true, now + 32).isSuccess)
        deliver(f.dad, f.kid, now + 33)
        deliver(f.kid, f.mom, now + 34)
        val second = f.ask("g-2", now + 40)
        val old = f.dad.keys
        f.dad.identity.startRotation(now + 50).getOrThrow()
        assertTrue(deliver(f.dad, f.mom, now + 51).any { it is Outcome.Applied })

        otherKeyChanges(f.mom, IdentityAliasStore.MAX_ENTRIES - 1, now + 100)
        contactChangesKey(f.mom, "Aunt", 6, now + 10_000)
        contactChangesKey(f.mom, "Uncle", 7, now + 20_000)
        assertEquals(IdentityAliasStore.MAX_ENTRIES, f.mom.identity.aliases().entries.size, "precondition: the record is full and lost entries")

        // Whoever holds the retired key signs an approval of the second sharing; the child's phone passes it on, with the key.
        forgedSync(
            f.kid, f.mom, now + 30_000, ConsentRecord(second, ConsentStatus.APPROVED, decision(old, second, now + 29_000)),
            keys = mapOf(old.id to old.publicKeyB64),
        )
        val row = shown(f.mom).single { it.requestId == second.requestId }
        assertEquals(ConsentStatus.PENDING, row.status, "mom is still asked")
        assertTrue(row.proof != DecisionProof.VERIFIED && row.proof != DecisionProof.OWN)
        assertEquals(DecisionProof.VERIFIED, shown(f.mom).single { it.requestId == first.requestId }.proof, "what it signed in its time stays checked")
    }
}
