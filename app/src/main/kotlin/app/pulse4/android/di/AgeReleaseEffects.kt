package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianAgeRelease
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
 * guardian, and tells every former guardian with [Kinds.GUARDIAN_AGE_RELEASED]. The notice carries the signed
 * release itself, so a guardian believes it only when a guardian of that child really signed it.
 */
internal class AgeReleaseEffects(
    private val c: GuardianConsentService,
    private val sign: (ByteArray) -> ByteArray,
) {
    private val json = Wire.json

    private fun guardianLinks(childId: String, parentId: String? = null): List<FamilyLink> = c.links().filter {
        it.childId == childId && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR &&
            (parentId == null || it.parentId == parentId)
    }

    /** Child side, right after [release] was applied and this device became ADULT. */
    fun afterRelease(self: String, release: GuardianAgeRelease, nowMs: Long) {
        val payload = json.encodeToString(GuardianAgeRelease.serializer(), release)
        endSupervision(self, nowMs).forEach { guardian ->
            c.emit(self, guardian, Kinds.GUARDIAN_AGE_RELEASED, "age_release", release.nonce, nowMs, payload, nowMs)
        }
    }

    /**
     * Review B-05: child side, after the phone ended the supervision by the stored birth date
     * ([app.pulse4.sharing.MinorityEndPolicy]). The same effects as a guardian's release; the former guardians get
     * the RELEASED claim instead of a signed release.
     */
    fun afterMajority(self: String, released: MajorityClaim, nowMs: Long) {
        val payload = json.encodeToString(MajorityClaim.serializer(), released)
        endSupervision(self, nowMs).forEach { guardian ->
            c.emit(self, guardian, Kinds.GUARDIAN_AGE_MAJORITY, "age_majority", self, released.claimedAtMs + 1, payload, nowMs)
        }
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
    fun onReleasedNotice(self: String, author: String, payload: String): HandlerResult {
        val release = runCatchingCancellable { json.decodeFromString(GuardianAgeRelease.serializer(), payload) }.getOrNull()
            ?.takeIf { it.childId == author }
            ?: return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val links = guardianLinks(author, self)
        return when {
            links.isEmpty() -> HandlerResult.Stale
            !signedByGuardian(self, release) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            else -> {
                endGuardianSide(author, links)
                HandlerResult.Applied
            }
        }
    }

    private fun signedByGuardian(self: String, release: GuardianAgeRelease): Boolean {
        val bytes = ConsentCanonical.ageRelease(release.copy(signatureHex = ""))
        // Ed25519 signatures are deterministic: this device's own release is recognised by signing it again.
        if (release.guardianId == self) return bytesToHex(sign(bytes)) == release.signatureHex
        return c.verifierFor(release.guardianId)?.invoke(bytes, release.signatureHex) ?: false
    }
}
