package app.pulse4.android.di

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
}
