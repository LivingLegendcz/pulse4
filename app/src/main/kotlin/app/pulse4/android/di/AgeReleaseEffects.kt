package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeProfilePolicy
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianAgeRelease
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.MajorityClaim
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire

/**
 * What an age release changes besides the age itself (review B-02). The release used to flip only the child's age:
 * the links stayed guardian links on both phones, so the former guardian kept every "revoke" action and removing
 * the obsolete link ran the minor's clean-up on an adult's phone (all sharing revoked, own circles dissolved).
 *
 * Now the released device turns its guardian links into plain links between adults, drops what still waited for a
 * guardian (its own guardian links that were not verified yet included, audit 2026-12 (6)), and tells every former
 * guardian with [Kinds.GUARDIAN_AGE_RELEASED]. The notice carries the signed release itself, so a guardian believes
 * it only when a guardian of that child really signed it.
 */
internal class AgeReleaseEffects(
    private val c: GuardianConsentService,
) {
    private val json = Wire.json

    private fun guardianLinks(childId: String, parentId: String? = null): List<FamilyLink> = c.links().filter {
        it.childId == childId && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR &&
            (parentId == null || it.parentId == parentId)
    }

    /** Child side, right after [release] was applied and this device became ADULT. */
    fun afterRelease(self: String, release: GuardianAgeRelease, nowMs: Long) {
        // Audit 9 (24): guardians need not be each other's contacts, so the signer's key goes along. It only lets
        // the receiver check the signature; whether the signer is a guardian the receiver decides by itself.
        val notice = release.copy(signerKeyB64 = c.coGuardians.keyToPassOn(release.guardianId))
        val payload = json.encodeToString(GuardianAgeRelease.serializer(), notice)
        released(self, nowMs) { guardian ->
            c.emit(self, guardian, Kinds.GUARDIAN_AGE_RELEASED, "age_release", release.nonce, nowMs, payload, nowMs)
        }
    }

    /**
     * Child side: a guardian's release arrives when this phone is an adult already, because another guardian released
     * it first or the birth date did. That guardian's phone was told so with the release of the other guardian, which
     * it cannot always check (audit 9, finding 24: two guardians who never paired with each other), and nothing came
     * back for its own release: its supervision stayed for good. So the guardian gets its own release back as the
     * notice. Its phone knows its own signature, and nobody else's word is involved.
     */
    fun alreadyReleased(self: String, guardian: String, release: GuardianAgeRelease, nowMs: Long) {
        if (release.guardianId != guardian || release.childId != self) return
        val formerGuardian = c.links().any {
            it.childId == self && it.parentId == guardian && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.ADULT
        }
        if (!formerGuardian) return
        val payload = json.encodeToString(GuardianAgeRelease.serializer(), release)
        c.emit(self, guardian, Kinds.GUARDIAN_AGE_RELEASED, "age_release", release.nonce, nowMs, payload, nowMs)
    }

    /**
     * Review B-05: child side, after the phone ended the supervision by the stored birth date
     * ([app.pulse4.sharing.MinorityEndPolicy]). The former guardians get the RELEASED claim instead of a signed
     * release; everything else is [released], the same as after a guardian's release.
     */
    fun afterMajority(self: String, released: MajorityClaim, nowMs: Long) {
        val payload = json.encodeToString(MajorityClaim.serializer(), released)
        // Messages of one moment leave the queue by their version. With the version a guardian's release gives its
        // notice (the time of the release) this one leaves after everything [released] queues before it. With the
        // older "claim + 1" it left first, and the former guardian's phone, no guardian's phone any more by then,
        // refused the word that its approval of a further guardian is void.
        val version = maxOf(released.claimedAtMs + 1, nowMs)
        released(self, nowMs) { guardian ->
            c.emit(self, guardian, Kinds.GUARDIAN_AGE_MAJORITY, "age_majority", self, version, payload, nowMs)
        }
    }

    /**
     * THE one path of "this phone became ADULT by a release", whoever released it: a guardian's signature
     * ([afterRelease]) or the birth date ([afterMajority]). Everything a release has to do besides the age record
     * belongs here and nowhere else, so that both kinds of release always do the same. `AgeReleaseParityTest` releases
     * two identical families, one each way, and fails when either release leaves something behind that the other
     * clears. That includes the sixth security audit's finding 1, the adult's own open requests for a guardian: they
     * are withdrawn here for both (the release by the birth date used to do it on its own, after the links had
     * become links between adults, when no guardian could be told any more).
     */
    private fun released(self: String, nowMs: Long, tell: (guardian: String) -> Unit) {
        // Audit 2026-12 (6): no link still on its way may verify later and put the adult back under a guardian. First,
        // while the guardians are still guardians and can be told about the approvals that end with those links.
        c.withdrawOwnPendingGuardianLinks(self, nowMs)
        endSupervision(self, nowMs).forEach(tell)
    }

    /** The links become links between adults and nothing waits for a guardian any more; returns the former guardians. */
    private fun endSupervision(self: String, nowMs: Long): List<String> {
        val links = guardianLinks(self)
        links.forEach { c.putLink(it.copy(childAgeProfile = AgeProfile.ADULT)) }
        // Nothing waits for a guardian any more: an adult decides alone.
        c.items(ConsentRole.CHILD_OUT).filter { it.status == ConsentStatus.PENDING }
            .forEach { c.setStatus(it.requestId, ConsentStatus.SUPERSEDED) }
        c.circles.releaseParked(self, nowMs)
        return links.map { it.parentId }.distinct()
    }

    /** Review B-05: guardian side of [afterMajority]; [MajorityClaim] was checked by the caller. */
    fun onMajorityRelease(self: String, childId: String): Boolean {
        val links = guardianLinks(childId, self)
        if (links.isEmpty()) return false
        endGuardianSide(childId, links)
        return true
    }

    private fun endGuardianSide(childId: String, links: List<FamilyLink>) {
        links.forEach { c.putLink(it.copy(childAgeProfile = AgeProfile.ADULT)) }
        c.items(ConsentRole.GUARDIAN_IN)
            .filter { it.request.childId == childId && it.status == ConsentStatus.PENDING }
            .forEach { c.setStatus(it.requestId, ConsentStatus.SUPERSEDED) }
    }

    /**
     * Guardian side: the child [author] says it was released. The supervision ends here too: the link becomes a link
     * between adults (either side may end it, nothing is revoked by that) and open requests of the child are void.
     */
    fun onReleasedNotice(self: String, author: String, payload: String, nowMs: Long = System.currentTimeMillis()): HandlerResult {
        val release = runCatchingCancellable { json.decodeFromString(GuardianAgeRelease.serializer(), payload) }.getOrNull()
            ?.takeIf { it.childId == author }
            ?: return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val links = guardianLinks(author, self)
        return when {
            links.isEmpty() -> HandlerResult.Stale
            // A key that came with a refused notice is not kept ([CoGuardianRecords.allOrNothing]).
            else -> c.coGuardians.allOrNothing(kept = { it == HandlerResult.Applied }) {
                if (forCurrentLinks(self, release, links) && signedByGuardian(self, release, nowMs)) {
                    endGuardianSide(author, links)
                    HandlerResult.Applied
                } else {
                    HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                }
            }
        }
    }

    /**
     * A signed release stays valid as bytes, so an old one must not end a supervision that began after it: the child
     * could keep the notice of an earlier release and send it again once it is under this guardian anew. This
     * phone's own release names the link it released, which must be one of its current links; a co-guardian's release
     * counts only when it was issued after this phone's current link to the child came into force.
     */
    private fun forCurrentLinks(self: String, release: GuardianAgeRelease, links: List<FamilyLink>): Boolean {
        if (release.guardianId == self) return links.any { it.id == release.linkId }
        val since = links.maxOfOrNull { it.verifiedAtMs ?: it.createdAtMs } ?: return false
        return release.issuedAtMs >= since
    }

    /** The checks of [app.pulse4.sharing.AgeProfilePolicy.applyRelease] that do not depend on when the notice arrives. */
    private fun wellFormed(release: GuardianAgeRelease, nowMs: Long): Boolean =
        release.schema == GuardianConsentPolicy.SCHEMA &&
            release.linkId.isNotBlank() &&
            RELEASE_NONCE.matches(release.nonce) &&
            release.issuedAtMs <= release.expiresAtMs &&
            release.expiresAtMs - release.issuedAtMs <= AgeProfilePolicy.MAX_RELEASE_TTL_MS &&
            release.issuedAtMs <= nowMs + MAX_CLOCK_SKEW_MS

    /**
     * Audit 2026-12-22 (9, findings 2 and 24): a release ends the supervision on this phone only when a guardian of
     * the child that this phone knows by its own records signed it ([app.pulse4.sharing.CoGuardianTrust]): this
     * phone, somebody whose addition this phone or a guardian it knows approved, or a contact paired in person who
     * verifiably approved the addition of this phone. A contact that never acted as the child's guardian is not
     * among them, and neither is somebody of whom only the child's phone says that it decided something.
     *
     * The signer need not be a contact: the key of a guardian whose addition names exactly that key may come from
     * the child's phone, with the notice ([GuardianAgeRelease.signerKeyB64]) or with an earlier consent sync.
     */
    private fun signedByGuardian(self: String, release: GuardianAgeRelease, nowMs: Long): Boolean {
        if (!wellFormed(release, nowMs)) return false
        release.signerKeyB64?.let { c.coGuardians.takeKeys(release.childId, mapOf(release.guardianId to it)) }
        val trust = c.coGuardians.trust(self, release.childId)
        return trust.knows(release.guardianId) &&
            trust.signed(release.guardianId, ConsentCanonical.ageRelease(release), release.signatureHex) == true
    }

    private companion object {
        val RELEASE_NONCE = Regex("^[0-9a-f]{32}$")
        /** A release issued further ahead of this phone's clock than this was not made by a guardian's phone. */
        const val MAX_CLOCK_SKEW_MS: Long = 24L * 3600 * 1000
    }
}
