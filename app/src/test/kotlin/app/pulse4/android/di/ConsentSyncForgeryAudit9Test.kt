package app.pulse4.android.di

import app.pulse4.android.ui.guardianApprovals
import app.pulse4.android.ui.ownApprovedTerms
import app.pulse4.android.ui.recentCoGuardianDecisions
import app.pulse4.android.ui.recentUnverifiedReports
import app.pulse4.android.ui.recentlyVoidedRequests
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianConsentSync
import app.pulse4.sharing.DecisionProof
import app.pulse4.sharing.Field
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.GuardianRevocation
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Audit 9, finding 24: what a child's phone that runs a changed app can make a guardian's phone believe with a
 * consent sync. Every test here sends the forged message straight to the guardian's receiver, as the child's
 * identity, and then looks at what the guardian's phone holds and can still do.
 *
 * The family: mom is the founding guardian, dad was added with her approval. The two parents never paired with
 * each other, which the app allows.
 */
class ConsentSyncForgeryAudit9Test : ConsentWorld() {

    private inner class Family {
        val child = Party("dite", 1)
        val mom = Party("mama", 2)
        val dad = Party("tata", 3)

        init {
            link(child, mom)
            child.knows(dad); dad.knows(child)
            val second = child.share.sendChildFamilyLinkRequest(dad.contact(), now + 100).getOrThrow()
            deliver(child, dad, now + 100); deliver(child, mom, now + 100)
            assertNotNull(dad.share.respondFamilyLink(second.id, true, now + 101))
            deliver(dad, child, now + 101)
            deliver(child, mom, now + 150)
            val add = mom.share.pendingGuardianInboxNow().single { it.subject == ConsentSubject.GUARDIAN_ADD }
            assertTrue(mom.share.decideConsent(add.requestId, true, now + 300).isSuccess)
            deliver(mom, child, now + 301)
            assertEquals(setOf(mom.id, dad.id), child.share.verifiedGuardianIds())
            settle(now + 310, child, mom, dad)
        }

        /** The child asks for a sharing ([change]d, when it asks again); the request reaches both parents and waits there. */
        fun ask(grantId: String, at: Long, change: (ShareGrant) -> ShareGrant = { it }): GuardianConsentRequest {
            val r = child.share.saveGrantWithPolicy(change(grant(child, grantId)))
            val req = (r.exceptionOrNull() as ConsentPendingException).request
            deliver(child, mom, at); deliver(child, dad, at)
            return req
        }

        /** Mom approves [req] and the child's phone takes the approval. */
        fun momApproves(req: GuardianConsentRequest, at: Long) {
            assertTrue(mom.share.decideConsent(req.requestId, true, at).isSuccess)
            deliver(mom, child, at + 1)
            assertEquals(ConsentStatus.APPROVED, child.share.consent.item(req.requestId)?.status)
        }
    }

    private fun decision(signer: ByteArray, guardianId: String, req: GuardianConsentRequest, verdict: ConsentVerdict, at: Long): GuardianDecision {
        val unsigned = GuardianDecision(
            verdict = verdict, requestId = req.requestId, guardianId = guardianId, childId = req.childId,
            requestDigest = ConsentCanonical.requestDigestHex(req), decidedAtMs = at, signatureHex = "",
        )
        return unsigned.copy(signatureHex = bytesToHex(E2eeCrypto.signDetached(signer, ConsentCanonical.decision(unsigned))))
    }

    private fun revocation(signer: Party, req: GuardianConsentRequest, at: Long): GuardianRevocation {
        val unsigned = GuardianRevocation(
            requestId = req.requestId, guardianId = signer.id, childId = req.childId, permissionId = req.permissionId, revokedAtMs = at, signatureHex = "",
        )
        return unsigned.copy(signatureHex = bytesToHex(E2eeCrypto.signDetached(signer.priv, ConsentCanonical.revocation(unsigned))))
    }

    private val wider: (ShareGrant) -> ShareGrant = { it.copy(fields = it.fields + Field.WEIGHT) }
    private val day = 24L * 3600 * 1000

    /** The guardian's rows as its screens get them: with how each decision is known. */
    private fun shown(guardian: Party): List<ConsentItem> =
        guardian.share.consent.withCoGuardianProof(guardian.share.consent.items(ConsentRole.GUARDIAN_IN))

    private fun shown(guardian: Party, req: GuardianConsentRequest): ConsentItem = shown(guardian).single { it.requestId == req.requestId }

    /** A consent sync as a changed app on the child's phone would send it. */
    private fun forgedSync(child: Party, to: Party, at: Long, vararg records: ConsentRecord, keys: Map<String, String> = emptyMap()): Outcome {
        val payload = Wire.json.encodeToString(
            GuardianConsentSync.serializer(),
            GuardianConsentSync(childId = child.id, records = records.toList(), sentAtMs = at, guardianKeys = keys),
        )
        val msg = MessageBuilder(child.id).build(to.id, Kinds.GUARDIAN_CONSENT_SYNC, "consent_sync", "forged-$at", 1, payload, at)
        return to.receiver.receive(child.id, Wire.encode(msg), at)
    }

    @Test
    fun `a decision under the other parent's name that nobody can check does not settle a waiting request`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        // The child's phone makes the key itself and signs "approved" under dad's id.
        val madeUpKey = ByteArray(32) { 77 }
        forgedSync(f.child, f.mom, now + 410, ConsentRecord(req, ConsentStatus.APPROVED, decision(madeUpKey, f.dad.id, req, ConsentVerdict.APPROVED, now + 405)))

        val row = assertNotNull(f.mom.share.consent.item(req.requestId))
        assertEquals(ConsentStatus.PENDING, row.status, "mom's request still waits for a decision")
        assertNull(row.decision, "nothing is stored as a decision on the child's word")
        val listed = f.mom.share.pendingGuardianInboxNow().single { it.requestId == req.requestId }
        assertEquals(f.dad.id to ConsentVerdict.APPROVED, listed.unverifiedClaim?.let { it.guardianId to it.verdict }, "the claim is shown as a claim")
        assertEquals(emptyList(), recentCoGuardianDecisions(shown(f.mom), f.mom.id, now + 415), "never as the other parent's decision")
        assertTrue(f.mom.share.decideConsent(req.requestId, false, now + 420).isSuccess, "so she can still refuse it")
    }

    @Test
    fun `a forged signature is refused outright once the phone has the signer's key`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        val forged = ConsentRecord(req, ConsentStatus.APPROVED, decision(ByteArray(32) { 77 }, f.dad.id, req, ConsentVerdict.APPROVED, now + 405))
        // Dad's real key comes along: mom approved the addition of exactly this key, so her phone keeps it and checks.
        val out = forgedSync(f.child, f.mom, now + 410, forged, keys = mapOf(f.dad.id to f.dad.pubB64))
        assertTrue(out is Outcome.Rejected && out.reason == RejectReason.NOT_PERMITTED, "$out")
        val row = shown(f.mom, req)
        assertEquals(ConsentStatus.PENDING, row.status)
        assertNull(row.unverifiedClaim, "a refuted signature is not even a claim")
    }

    @Test
    fun `a refused message leaves nothing behind, not even what its first records said`() {
        val f = Family()
        val a = f.ask("g-1", now + 400)
        val b = f.ask("g-2", now + 401) { it.copy(fields = setOf(Field.HRV_DAILY)) }
        // Alone, the first record would be kept as a claim. The second one carries a decision under dad's own name
        // that his phone never signed, so the whole message is refused.
        val claim = ConsentRecord(a, ConsentStatus.APPROVED, decision(f.mom.priv, f.mom.id, a, ConsentVerdict.APPROVED, now + 405))
        val forged = ConsentRecord(b, ConsentStatus.APPROVED, decision(ByteArray(32) { 77 }, f.dad.id, b, ConsentVerdict.APPROVED, now + 406))
        val out = forgedSync(f.child, f.dad, now + 410, claim, forged, keys = mapOf(f.dad.id to f.dad.pubB64))

        assertTrue(out is Outcome.Rejected && out.reason == RejectReason.NOT_PERMITTED, "$out")
        assertEquals(CoGuardianEvidence(), f.dad.share.consent.coGuardians.evidence(), "neither the claim nor the key stayed")
        assertNull(shown(f.dad, a).unverifiedClaim)
        assertEquals(ConsentStatus.PENDING, f.dad.share.consent.item(b.requestId)?.status)
        // The claim on its own is kept, as a claim.
        assertTrue(forgedSync(f.child, f.dad, now + 411, claim) is Outcome.Applied)
        assertEquals(setOf(a.requestId), f.dad.share.consent.coGuardians.evidence().claims.keys)
    }

    @Test
    fun `a key the child's phone passes on is kept only for a guardian the phone was asked to add, with that very key`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        val ghost = Party("vymysleny", 9)
        val other = Party("jiny", 10)
        forgedSync(
            f.child, f.mom, now + 410, ConsentRecord(req, ConsentStatus.SUPERSEDED),
            keys = mapOf(ghost.id to ghost.pubB64, f.dad.id to other.pubB64, f.child.id to f.child.pubB64),
        )
        assertEquals(emptyMap(), f.mom.share.consent.coGuardians.evidence().keys)
        forgedSync(f.child, f.mom, now + 411, ConsentRecord(req, ConsentStatus.EXPIRED), keys = mapOf(f.dad.id to f.dad.pubB64))
        assertEquals(mapOf(f.dad.id to f.dad.pubB64), f.mom.share.consent.coGuardians.evidence().keys)
    }

    @Test
    fun `the keys one child's phone passes on are bounded and the newest stay`() {
        val f = Family()
        // One addition after another, each approved by dad and each with the key of the new guardian.
        val added = (0 until CoGuardianRecords.MAX_KEYS_PER_CHILD + 3).map { i ->
            val priv = ByteArray(32) { (it + 100 + i).toByte() }
            val ed = Ed25519PrivateKeyParameters(priv, 0).generatePublicKey()
            val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(priv), 0).generatePublicKey()
            val pub = Base64.getEncoder().encodeToString(x.encoded + ed.encoded)
            val id = ServiceMigrations.deriveDeliveryHashes(pub).first
            val add = GuardianConsentPolicy.newGuardianAddRequest(
                "pridani-$i", "%032x".format(i + 1), setOf(f.mom.id, f.dad.id), f.child.id, id, "Dalsi", ConsentCanonical.sha256Hex(Base64.getDecoder().decode(pub)), 1L, now + 400 + i,
            )
            val out = forgedSync(
                f.child, f.mom, now + 500 + i, ConsentRecord(add, ConsentStatus.APPROVED, decision(f.dad.priv, f.dad.id, add, ConsentVerdict.APPROVED, now + 401 + i)),
                keys = mapOf(f.dad.id to f.dad.pubB64, id to pub),
            )
            assertTrue(out is Outcome.Applied, "$out")
            id
        }
        val kept = f.mom.share.consent.coGuardians.evidence().keys.keys
        assertEquals(CoGuardianRecords.MAX_KEYS_PER_CHILD, kept.size)
        assertTrue(kept.containsAll(added.takeLast(CoGuardianRecords.MAX_KEYS_PER_CHILD - 1)), "the newest keys stay")
    }

    @Test
    fun `a sync cannot swap the request a guardian holds for another one with a guardian the child made up`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        val ghost = Party("vymysleny", 9)
        val swapped = req.copy(guardianIds = req.guardianIds + ghost.id)
        forgedSync(f.child, f.mom, now + 410, ConsentRecord(swapped, ConsentStatus.APPROVED, decision(ghost.priv, ghost.id, swapped, ConsentVerdict.APPROVED, now + 405)))

        val row = assertNotNull(f.mom.share.consent.item(req.requestId))
        assertEquals(req.guardianIds, row.request.guardianIds, "the request mom was asked about stays as she got it")
        assertEquals(ConsentStatus.PENDING, row.status)
        assertNull(row.decision)
        assertNull(shown(f.mom, req).unverifiedClaim, "a decision about other content says nothing about her request, not even as a claim")
    }

    @Test
    fun `a report that an approval was revoked needs the revocation and leaves the guardian able to revoke`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        val own = assertNotNull(f.mom.share.consent.item(req.requestId)?.decision)

        // No revocation exists; the child's phone only says so and keeps sharing.
        forgedSync(f.child, f.mom, now + 420, ConsentRecord(req, ConsentStatus.REVOKED, own))

        val row = assertNotNull(f.mom.share.consent.item(req.requestId))
        assertTrue(row.status != ConsentStatus.REVOKED, "nobody revoked it: ${row.status}")
        assertEquals(own, row.decision, "mom's own approval is still on her phone")
        assertTrue(f.mom.share.revokeConsent(f.child.id, req.permissionId, now + 430).isSuccess, "and she can still take it back")
        deliver(f.mom, f.child, now + 431)
        assertEquals(ConsentStatus.REVOKED, f.child.share.consent.item(req.requestId)?.status, "which ends it on the child's phone")
    }

    @Test
    fun `a report that an approved request no longer applies does not take away the guardian's revocation`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        val own = assertNotNull(f.mom.share.consent.item(req.requestId)?.decision)

        forgedSync(f.child, f.mom, now + 420, ConsentRecord(req, ConsentStatus.SUPERSEDED))

        assertEquals(own, f.mom.share.consent.item(req.requestId)?.decision)
        val line = guardianApprovals(shown(f.mom), f.child.id).single { it.item.requestId == req.requestId }
        assertEquals(DecisionProof.OWN, line.proof)
        assertTrue(line.reportedVoid, "her approval stays listed, with the note that the child's phone reports it void")
        assertTrue(f.mom.share.revokeConsent(f.child.id, req.permissionId, now + 430).isSuccess, "mom can still take her approval back")
        deliver(f.mom, f.child, now + 431)
        assertEquals(ConsentStatus.REVOKED, f.child.share.consent.item(req.requestId)?.status, "which ends it on the child's phone")
    }

    @Test
    fun `a decision under another name never replaces the guardian's own approval`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        val own = assertNotNull(f.mom.share.consent.item(req.requestId)?.decision)

        forgedSync(f.child, f.mom, now + 420, ConsentRecord(req, ConsentStatus.REJECTED, decision(ByteArray(32) { 77 }, f.dad.id, req, ConsentVerdict.REJECTED, now + 415)))

        val row = assertNotNull(f.mom.share.consent.item(req.requestId))
        assertEquals(ConsentStatus.APPROVED, row.status)
        assertEquals(own, row.decision)
    }

    @Test
    fun `the other parent's real refusal does not hide the guardian's own approval either`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        val own = assertNotNull(f.mom.share.consent.item(req.requestId)?.decision)

        // Dad refused the same request a moment too late: the child's phone had mom's approval and kept sharing.
        // It holds dad's signed refusal all the same, and shows it to mom's phone together with his key.
        val refusal = decision(f.dad.priv, f.dad.id, req, ConsentVerdict.REJECTED, now + 411)
        forgedSync(f.child, f.mom, now + 420, ConsentRecord(req, ConsentStatus.REJECTED, refusal), keys = mapOf(f.dad.id to f.dad.pubB64))

        val row = shown(f.mom, req)
        assertEquals(ConsentStatus.APPROVED to own, row.status to row.decision)
        assertEquals(DecisionProof.OWN, row.proof)
        assertEquals(listOf(DecisionProof.OWN), guardianApprovals(shown(f.mom), f.child.id).filter { it.item.requestId == req.requestId }.map { it.proof })
        assertTrue(f.mom.share.revokeConsent(f.child.id, req.permissionId, now + 430).isSuccess)
    }

    @Test
    fun `the other parent's checked approval of a request the guardian refused is shown as what it is`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        // Mom refuses; dad approves, and his answer reaches the child's phone first.
        assertTrue(f.mom.share.decideConsent(req.requestId, false, now + 410).isSuccess)
        assertTrue(f.dad.share.decideConsent(req.requestId, true, now + 411).isSuccess)
        assertTrue(deliver(f.dad, f.child, now + 412).all { it is Outcome.Applied })
        deliver(f.mom, f.child, now + 413)
        assertEquals(ConsentStatus.APPROVED, f.child.share.consent.item(req.requestId)?.status)

        assertTrue(deliver(f.child, f.mom, now + 414).all { it is Outcome.Applied })

        // Mom approved the addition of dad's key herself, so her phone checks his approval and shows it.
        val row = shown(f.mom, req)
        assertEquals(ConsentStatus.APPROVED to f.dad.id, row.status to row.decision?.guardianId)
        assertEquals(DecisionProof.VERIFIED, row.proof)
        assertEquals(listOf(DecisionProof.VERIFIED), guardianApprovals(shown(f.mom), f.child.id).filter { it.item.requestId == req.requestId }.map { it.proof })
        // She did not want it, and she can end it.
        assertTrue(f.mom.share.revokeConsent(f.child.id, req.permissionId, now + 420).isSuccess)
        assertTrue(deliver(f.mom, f.child, now + 421).all { it is Outcome.Applied })
        assertEquals(ConsentStatus.REVOKED, f.child.share.consent.item(req.requestId)?.status)
    }

    @Test
    fun `a made up newer approval does not retire what the guardian approved`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        val newer = req.copy(requestId = "vymyslena-zadost", nonce = "ab".repeat(16), permissionVersion = req.permissionVersion + 1)
        assertTrue(newer.wellFormed)

        forgedSync(f.child, f.mom, now + 420, ConsentRecord(newer, ConsentStatus.APPROVED, decision(ByteArray(32) { 77 }, f.dad.id, newer, ConsentVerdict.APPROVED, now + 415)))

        assertEquals(ConsentStatus.APPROVED, f.mom.share.consent.item(req.requestId)?.status, "mom's approval is in force and stays listed as such")
    }

    @Test
    fun `the founder's phone checks the added parent's decision with the key the child's phone passes on`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        assertTrue(f.dad.share.decideConsent(req.requestId, true, now + 410).isSuccess)
        assertTrue(deliver(f.dad, f.child, now + 411).all { it is Outcome.Applied })
        assertTrue(deliver(f.child, f.mom, now + 412).all { it is Outcome.Applied })

        assertNull(f.mom.db.contacts().get(f.dad.id), "the two parents never paired")
        val row = shown(f.mom, req)
        assertEquals(ConsentStatus.APPROVED to f.dad.id, row.status to row.decision?.guardianId)
        assertEquals(DecisionProof.VERIFIED, row.proof, "mom approved the addition of dad's key herself")
        assertTrue(f.mom.share.pendingGuardianInboxNow().none { it.requestId == req.requestId })
        assertEquals(listOf(req.requestId), recentCoGuardianDecisions(shown(f.mom), f.mom.id, now + 413).map { it.requestId })
        assertEquals(listOf(DecisionProof.VERIFIED), guardianApprovals(shown(f.mom), f.child.id).filter { it.item.requestId == req.requestId }.map { it.proof })
    }

    @Test
    fun `the parent who came later cannot check the founder's decision and can still refuse and revoke`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        assertTrue(deliver(f.child, f.dad, now + 412).all { it is Outcome.Applied })

        // Dad never met mom's phone: that she is a guardian, and that she approved, is the child's word to him.
        val waiting = f.dad.share.pendingGuardianInboxNow().single { it.requestId == req.requestId }
        assertEquals(f.mom.id to ConsentVerdict.APPROVED, waiting.unverifiedClaim?.let { it.guardianId to it.verdict })
        assertEquals(emptyList(), recentCoGuardianDecisions(shown(f.dad), f.dad.id, now + 413))

        // He refuses. The child's phone already has mom's approval, so his refusal changes nothing there.
        assertTrue(f.dad.share.decideConsent(req.requestId, false, now + 420).isSuccess)
        deliver(f.dad, f.child, now + 421)
        assertEquals(ConsentStatus.APPROVED, f.child.share.consent.item(req.requestId)?.status)
        // His phone says so, as far as it can: he refused, the child's phone says mom approved, and he can revoke.
        val line = guardianApprovals(shown(f.dad), f.child.id).single { it.item.requestId == req.requestId }
        assertEquals(DecisionProof.UNVERIFIED to f.mom.id, line.proof to line.approverId)
        assertTrue(line.afterOwnRefusal)
        assertTrue(f.dad.share.revokeConsent(f.child.id, req.permissionId, now + 430).isSuccess)
        assertTrue(deliver(f.dad, f.child, now + 431).all { it is Outcome.Applied })
        assertEquals(ConsentStatus.REVOKED, f.child.share.consent.item(req.requestId)?.status)
        assertTrue(f.child.share.effectiveGrants(now + 432).isEmpty())
        // Mom is told with dad's revocation itself, and her phone can check it.
        assertTrue(deliver(f.child, f.mom, now + 433).all { it is Outcome.Applied })
        assertEquals(ConsentStatus.REVOKED, f.mom.share.consent.item(req.requestId)?.status)
        assertEquals(emptyList(), guardianApprovals(shown(f.mom), f.child.id).filter { it.item.subjectId == "g-1" })
    }

    @Test
    fun `once the two parents pair the claim becomes a checked decision`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        deliver(f.child, f.dad, now + 412)
        assertEquals(ConsentStatus.PENDING, f.dad.share.consent.item(req.requestId)?.status)

        f.dad.knows(f.mom)
        f.dad.share.expireStaleConsents(now + 420)

        val row = shown(f.dad, req)
        assertEquals(ConsentStatus.APPROVED to f.mom.id, row.status to row.decision?.guardianId)
        assertEquals(DecisionProof.VERIFIED, row.proof)
        assertNull(row.unverifiedClaim)
        assertEquals(emptyMap(), f.dad.share.consent.coGuardians.evidence().claims)
    }

    @Test
    fun `pairing with somebody who never signed an addition proves nothing`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        val coach = Party("trener", 9)
        f.mom.knows(coach)
        // The child names mom's contact among the guardians of a request mom has never seen, and the contact signs.
        val made = req.copy(requestId = "vymyslena-zadost", nonce = "cd".repeat(16), guardianIds = setOf(f.mom.id, coach.id), permissionVersion = req.permissionVersion + 1)
        forgedSync(f.child, f.mom, now + 410, ConsentRecord(made, ConsentStatus.APPROVED, decision(coach.priv, coach.id, made, ConsentVerdict.APPROVED, now + 405)))

        val row = shown(f.mom, made)
        assertEquals(DecisionProof.UNVERIFIED, row.proof, "a valid signature of somebody who is no guardian")
        assertEquals(emptyList(), recentCoGuardianDecisions(shown(f.mom), f.mom.id, now + 411))
        assertEquals(listOf(made.requestId), recentUnverifiedReports(shown(f.mom), now + 411).map { it.requestId })
        assertEquals(listOf(DecisionProof.UNVERIFIED), guardianApprovals(shown(f.mom), f.child.id).filter { it.item.subjectId == "g-1" }.map { it.proof })
        assertEquals(ConsentStatus.PENDING, f.mom.share.consent.item(req.requestId)?.status, "and it retires nothing that waits")
    }

    @Test
    fun `a revocation in a sync is checked like a decision`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        fun revocation(signer: ByteArray): GuardianRevocation {
            val unsigned = GuardianRevocation(requestId = req.requestId, guardianId = f.dad.id, childId = f.child.id, permissionId = req.permissionId, revokedAtMs = now + 415, signatureHex = "")
            return unsigned.copy(signatureHex = bytesToHex(E2eeCrypto.signDetached(signer, ConsentCanonical.revocation(unsigned))))
        }
        val dadKey = mapOf(f.dad.id to f.dad.pubB64)
        // Forged under dad's name: refused.
        val forged = forgedSync(f.child, f.mom, now + 420, ConsentRecord(req, ConsentStatus.REVOKED, revocation = revocation(ByteArray(32) { 77 })), keys = dadKey)
        assertTrue(forged is Outcome.Rejected && forged.reason == RejectReason.NOT_PERMITTED, "$forged")
        assertEquals(ConsentStatus.APPROVED, f.mom.share.consent.item(req.requestId)?.status)
        // Signed by dad: taken.
        val real = forgedSync(f.child, f.mom, now + 421, ConsentRecord(req, ConsentStatus.REVOKED, revocation = revocation(f.dad.priv)), keys = dadKey)
        assertTrue(real is Outcome.Applied, "$real")
        assertEquals(ConsentStatus.REVOKED, f.mom.share.consent.item(req.requestId)?.status)
    }

    @Test
    fun `a row that an older version stored on the child's word is shown as the child's word`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        // What the app before this fix wrote when the child's phone said "dad approved": the row itself was changed.
        val madeUp = decision(ByteArray(32) { 77 }, f.dad.id, req, ConsentVerdict.APPROVED, now + 405)
        val stored = requireNotNull(f.mom.db.guardianConsents().get(req.requestId))
        f.mom.db.guardianConsents().upsert(
            stored.copy(status = ConsentStatus.APPROVED.name, decisionJson = Wire.json.encodeToString(GuardianDecision.serializer(), madeUp), decidedAtMs = now + 405),
        )

        assertEquals(DecisionProof.UNVERIFIED, shown(f.mom, req).proof)
        assertEquals(emptyList(), recentCoGuardianDecisions(shown(f.mom), f.mom.id, now + 410))
        assertEquals(listOf(req.requestId), recentUnverifiedReports(shown(f.mom), now + 410).map { it.requestId })
        assertEquals(DecisionProof.UNVERIFIED, guardianApprovals(shown(f.mom), f.child.id).single { it.item.requestId == req.requestId }.proof)
        assertTrue(f.mom.share.revokeConsent(f.child.id, req.permissionId, now + 420).isSuccess, "and it can be revoked all the same")
    }

    @Test
    fun `a request the child withdrew leaves the list and is still shown for a few days`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        forgedSync(f.child, f.mom, now + 410, ConsentRecord(req, ConsentStatus.SUPERSEDED))

        assertTrue(f.mom.share.pendingGuardianInboxNow().none { it.requestId == req.requestId })
        assertTrue(f.mom.share.decideConsent(req.requestId, true, now + 411).isFailure, "review B-11: it can no longer be decided")
        assertEquals(listOf(req.requestId), recentlyVoidedRequests(shown(f.mom), now + 412).map { it.requestId })
        assertEquals(emptyList(), recentlyVoidedRequests(shown(f.mom), now + 412 + 8 * day))
        // Once a newer request for the same sharing is in the list, the old one is not repeated next to it.
        val again = f.ask("g-1", now + 420, wider)
        assertEquals(listOf(again.requestId), f.mom.share.pendingGuardianInboxNow().map { it.requestId })
        assertEquals(emptyList(), recentlyVoidedRequests(shown(f.mom), now + 421))
    }

    @Test
    fun `an old revocation shown again does not hide what the guardian approved since`() {
        val f = Family()
        val v1 = f.ask("g-1", now + 400)
        f.momApproves(v1, now + 410)
        val v2 = f.ask("g-1", now + 420, wider)
        f.momApproves(v2, now + 430)
        val own = assertNotNull(f.mom.share.consent.item(v2.requestId)?.decision)
        val dadKey = mapOf(f.dad.id to f.dad.pubB64)

        // Dad's revocation of version 1, signed by him weeks ago. The child's phone kept it and shows it against
        // version 2, which mom approved long after.
        val old = revocation(f.dad, v1, at = now - 20 * day)
        forgedSync(f.child, f.mom, now + 440, ConsentRecord(v2, ConsentStatus.REVOKED, own, revocation = old), keys = dadKey)

        val row = assertNotNull(f.mom.share.consent.item(v2.requestId))
        assertTrue(row.status != ConsentStatus.REVOKED, "nobody revoked version 2: ${row.status}")
        assertEquals(own, row.decision)
        val line = guardianApprovals(shown(f.mom), f.child.id).single { it.item.subjectId == "g-1" }
        assertEquals(v2.requestId to DecisionProof.OWN, line.item.requestId to line.proof)
        assertTrue(line.reportedVoid, "her approval stays listed; the report is the word of the child's phone")

        // Review B-04 stays: a revocation of version 1 that was signed while version 2 was being approved ends it.
        val meanwhile = revocation(f.dad, v1, at = now + 425)
        val out = forgedSync(f.child, f.mom, now + 441, ConsentRecord(v2, ConsentStatus.REVOKED, own, revocation = meanwhile), keys = dadKey)
        assertTrue(out is Outcome.Applied, "$out")
        assertEquals(ConsentStatus.REVOKED, f.mom.share.consent.item(v2.requestId)?.status)
    }

    @Test
    fun `a request that ran out while the child's phone called it approved stays listed as that and can be revoked`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        deliver(f.child, f.dad, now + 412)
        // Dad does not answer. His phone cannot check mom's approval, and the request runs out on it.
        val waiting = assertNotNull(f.dad.share.consent.item(req.requestId))
        assertEquals(ConsentStatus.PENDING, waiting.status)
        val later = waiting.expiresAtMs + 1
        f.dad.share.expireStaleConsents(later)

        val row = shown(f.dad, req)
        assertEquals(ConsentStatus.APPROVED to f.mom.id, row.status to row.decision?.guardianId)
        assertEquals(DecisionProof.UNVERIFIED, row.proof, "still only the word of the child's phone")
        assertEquals(emptyMap(), f.dad.share.consent.coGuardians.evidence().claims)
        assertEquals(emptyList(), recentCoGuardianDecisions(shown(f.dad), f.dad.id, later))
        val line = guardianApprovals(shown(f.dad), f.child.id).single { it.item.requestId == req.requestId }
        assertEquals(DecisionProof.UNVERIFIED to f.mom.id, line.proof to line.approverId)
        // The sharing is in force on the child's phone, and dad can end it.
        assertTrue(f.dad.share.revokeConsent(f.child.id, req.permissionId, later + 1).isSuccess)
        assertTrue(deliver(f.dad, f.child, later + 2).all { it is Outcome.Applied })
        assertEquals(ConsentStatus.REVOKED, f.child.share.consent.item(req.requestId)?.status)
    }

    @Test
    fun `a request that ran out with only a reported refusal just runs out`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        assertTrue(f.mom.share.decideConsent(req.requestId, false, now + 410).isSuccess)
        deliver(f.mom, f.child, now + 411); deliver(f.child, f.dad, now + 412)
        val waiting = f.dad.share.pendingGuardianInboxNow().single { it.requestId == req.requestId }
        assertEquals(ConsentVerdict.REJECTED, waiting.unverifiedClaim?.verdict)

        f.dad.share.expireStaleConsents(waiting.expiresAtMs + 1)

        val row = shown(f.dad, req)
        assertEquals(ConsentStatus.EXPIRED, row.status)
        assertNull(row.decision)
        assertEquals(emptyMap(), f.dad.share.consent.coGuardians.evidence().claims)
    }

    @Test
    fun `a report that arrives after the request ran out here is kept as the child's word`() {
        val f = Family()
        val req = f.ask("g-1", now + 400)
        f.momApproves(req, now + 410)
        // The child's message about mom's approval is late; dad's phone has let the request run out meanwhile.
        val expiry = assertNotNull(f.dad.share.consent.item(req.requestId)).expiresAtMs
        f.dad.share.expireStaleConsents(expiry + 1)
        assertEquals(ConsentStatus.EXPIRED, f.dad.share.consent.item(req.requestId)?.status)

        assertTrue(deliver(f.child, f.dad, expiry + 2).all { it is Outcome.Applied })

        val row = shown(f.dad, req)
        assertEquals(ConsentStatus.APPROVED to f.mom.id, row.status to row.decision?.guardianId)
        assertEquals(DecisionProof.UNVERIFIED, row.proof)
        assertEquals(listOf(DecisionProof.UNVERIFIED), guardianApprovals(shown(f.dad), f.child.id).filter { it.item.requestId == req.requestId }.map { it.proof })
    }

    @Test
    fun `a newer request does not push an approval the child's phone reported out of sight`() {
        val f = Family()
        val v1 = f.ask("g-1", now + 400)
        f.momApproves(v1, now + 410)
        deliver(f.child, f.dad, now + 412)
        assertEquals(ConsentStatus.PENDING, f.dad.share.consent.item(v1.requestId)?.status)

        // The child widens the sharing. Version 1 stays in force on its phone until somebody approves version 2.
        val v2 = f.ask("g-1", now + 420, wider)

        assertEquals(listOf(v2.requestId), f.dad.share.pendingGuardianInboxNow().map { it.requestId })
        val older = shown(f.dad, v1)
        assertEquals(ConsentStatus.APPROVED to DecisionProof.UNVERIFIED, older.status to older.proof)
        fun listed() = guardianApprovals(shown(f.dad), f.child.id).filter { it.item.subjectId == "g-1" }.map { it.item.requestId to it.proof }
        assertEquals(listOf(v1.requestId to DecisionProof.UNVERIFIED), listed())
        // Dad approves version 2 himself: that is what his list shows from then on.
        assertTrue(f.dad.share.decideConsent(v2.requestId, true, now + 430).isSuccess)
        assertEquals(listOf(v2.requestId to DecisionProof.OWN), listed())
    }

    @Test
    fun `an approval that only carries the guardian's own name is no baseline for the next request`() {
        val f = Family()
        val v1 = f.ask("g-1", now + 400)
        // What a release before the eighth audit took from the child's phone: "you approved it yourself".
        val madeUp = decision(ByteArray(32) { 77 }, f.mom.id, v1, ConsentVerdict.APPROVED, now + 405)
        val stored = requireNotNull(f.mom.db.guardianConsents().get(v1.requestId))
        f.mom.db.guardianConsents().upsert(
            stored.copy(status = ConsentStatus.APPROVED.name, decisionJson = Wire.json.encodeToString(GuardianDecision.serializer(), madeUp), decidedAtMs = now + 405),
        )
        val v2 = f.ask("g-1", now + 420, wider)

        val items = shown(f.mom)
        assertEquals(DecisionProof.UNVERIFIED, items.single { it.requestId == v1.requestId }.proof, "mom's phone never signed it")
        assertNull(ownApprovedTerms(items, items.single { it.requestId == v2.requestId }, f.mom.id), "so the new request is shown whole, not as a change")
        // Her real approval is a baseline.
        f.momApproves(v2, now + 430)
        val v3 = f.ask("g-1", now + 440) { it.copy(fields = it.fields + Field.WEIGHT + Field.SLEEP_SCORE) }
        val after = shown(f.mom)
        assertEquals(v2.terms, ownApprovedTerms(after, after.single { it.requestId == v3.requestId }, f.mom.id))
    }
}
