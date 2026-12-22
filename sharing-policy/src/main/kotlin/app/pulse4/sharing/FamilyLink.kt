package app.pulse4.sharing

import kotlinx.serialization.Serializable

@Serializable
enum class FamilyLinkStatus { PENDING, VERIFIED, REJECTED, REVOKED }

@Serializable
enum class AgeProfile { ADULT, MINOR }

@Serializable
data class FamilyLink(
    val id: String,
    val parentId: String,
    val childId: String,
    val status: FamilyLinkStatus,
    val childAgeProfile: AgeProfile = AgeProfile.ADULT,
    val guardianConsentAtMs: Long? = null,
    val createdAtMs: Long,
    val verifiedAtMs: Long? = null,
    val version: Long = 1L,
    /**
     * Who sent the link request (parent or child). `null` on legacy rows == parent-initiated. A link becomes
     * VERIFIED only when the counterparty (the party that did NOT initiate) accepts.
     */
    val initiatorId: String? = null,
) {
    val initiator: String get() = initiatorId ?: parentId
    val counterparty: String get() = if (initiator == parentId) childId else parentId
}

/** H2-12: stav žádosti rodiče o propojení se stejným dítětem nebo členem rodiny. */
enum class ParentRequestState {
    /** Žádná vazba: žádost se pošle. */
    NEW,

    /** Moje žádost čeká na druhou stranu: „Odeslat žádost“ ji pošle znovu, novou vazbu nezakládá. */
    WAITING_FOR_THEM,

    /** Druhá strana mi už žádost poslala: potvrzuje se v „Čekajících žádostech“. */
    WAITING_FOR_ME,

    /** Propojení už platí. */
    LINKED,
}

/**
 * Politika rodinných vazeb: potvrzení rodinné vazby nikdy nevytváří `ShareGrant` a u nezletilých
 * vyžaduje aktivace sdílení ověřený podepsaný souhlas zákonného zástupce ([GuardianConsentPolicy]).
 * Zákonný zástupce je jen `parentId` VERIFIED vazby s `childAgeProfile == MINOR`.
 */
object FamilyLinkPolicy {
    fun createRequest(
        id: String,
        parentId: String,
        childId: String,
        childAgeProfile: AgeProfile = AgeProfile.ADULT,
        nowMs: Long,
    ): FamilyLink {
        require(parentId != childId) { "parentId and childId must differ" }
        return FamilyLink(
            id = id,
            parentId = parentId,
            childId = childId,
            status = FamilyLinkStatus.PENDING,
            childAgeProfile = childAgeProfile,
            createdAtMs = nowMs,
        )
    }

    /**
     * Child-initiated request (child -> parent). The child declares itself MINOR (never ADULT) and can only
     * name itself as the child; the parent's device must accept before the link is VERIFIED.
     */
    fun createChildRequest(id: String, parentId: String, childId: String, nowMs: Long): FamilyLink {
        require(parentId != childId) { "parentId and childId must differ" }
        return FamilyLink(
            id = id,
            parentId = parentId,
            childId = childId,
            status = FamilyLinkStatus.PENDING,
            childAgeProfile = AgeProfile.MINOR,
            createdAtMs = nowMs,
            initiatorId = childId,
        )
    }

    /**
     * H2-12: vazba mezi [parentId] a [childId], která už platí nebo čeká (žádost poslal kterýkoli z nich), nebo `null`.
     * Rodič, který znovu klepne na „Odeslat žádost“, nezakládá další vazbu se stejným dítětem.
     */
    fun openLinkBetween(links: Collection<FamilyLink>, parentId: String, childId: String): FamilyLink? =
        links.filter { it.parentId == parentId && it.childId == childId && it.status in OPEN_STATES }
            .maxWithOrNull(compareBy<FamilyLink> { it.status == FamilyLinkStatus.VERIFIED }.thenBy { it.createdAtMs })

    /** H2-12: co znamená „Odeslat žádost“ rodiče [parentId] vůči [childId], když už mezi nimi nějaká vazba je. */
    fun parentRequestState(links: Collection<FamilyLink>, parentId: String, childId: String): ParentRequestState {
        val open = openLinkBetween(links, parentId, childId)
        return when {
            open == null -> ParentRequestState.NEW
            open.status == FamilyLinkStatus.VERIFIED -> ParentRequestState.LINKED
            open.initiator == parentId -> ParentRequestState.WAITING_FOR_THEM
            else -> ParentRequestState.WAITING_FOR_ME
        }
    }

    private val OPEN_STATES = setOf(FamilyLinkStatus.PENDING, FamilyLinkStatus.VERIFIED)

    /**
     * Receiver side of a family link request: normalizes the wire [payload] using the authenticated
     * [envelopeAuthor] as initiator (never a payload claim). Returns `null` when invalid: self must be the other
     * party, the author must be parent or child, and a child-initiated link must declare the child MINOR.
     */
    fun acceptIncomingRequest(payload: FamilyLink, selfId: String, envelopeAuthor: String): FamilyLink? {
        if (payload.parentId == payload.childId) return null
        val parties = setOf(payload.parentId, payload.childId)
        if (selfId !in parties || envelopeAuthor !in parties || selfId == envelopeAuthor) return null
        if (envelopeAuthor == payload.childId && payload.childAgeProfile != AgeProfile.MINOR) return null
        return payload.copy(
            status = FamilyLinkStatus.PENDING,
            verifiedAtMs = null,
            guardianConsentAtMs = null,
            initiatorId = envelopeAuthor,
        )
    }

    /** An inbound response is valid only from the counterparty of the initiator. */
    fun isValidRemoteResponse(link: FamilyLink, envelopeAuthor: String): Boolean =
        link.status == FamilyLinkStatus.PENDING && envelopeAuthor == link.counterparty

    /**
     * "Onboarding complete": an ADULT always; a MINOR as soon as ONE verified guardian exists (further guardians
     * are optional); UNKNOWN never (the age choice is still outstanding). [records] are the child's consent
     * records (needed to qualify guardians beyond the first one).
     */
    fun isOnboardingComplete(
        ageState: AgeState,
        selfId: String,
        links: List<FamilyLink>,
        records: List<ConsentRecord> = emptyList(),
    ): Boolean = when (ageState) {
        AgeState.ADULT -> true
        AgeState.UNKNOWN -> false
        AgeState.MINOR -> GuardianConsentPolicy.verifiedGuardians(selfId, links, records).isNotEmpty()
    }

    fun respond(
        link: FamilyLink,
        responderId: String,
        accept: Boolean,
        nowMs: Long,
    ): FamilyLink {
        require(responderId == link.counterparty) { "Only the counterparty of the initiator can respond to a family link request" }
        require(link.status == FamilyLinkStatus.PENDING) { "Family link must be PENDING" }
        return link.copy(
            status = if (accept) FamilyLinkStatus.VERIFIED else FamilyLinkStatus.REJECTED,
            verifiedAtMs = if (accept) nowMs else null,
            version = link.version + 1,
        )
    }

    fun revoke(link: FamilyLink, actorId: String): FamilyLink {
        require(actorId == link.parentId || actorId == link.childId) { "Only parent or child can revoke" }
        return link.copy(
            status = FamilyLinkStatus.REVOKED,
            version = link.version + 1,
        )
    }

    /**
     * Approvals-aware activation check: may [grant] flow data for [ownerId] in the given [ageState]?
     * Delegates to [GuardianConsentPolicy.isEffective]; a legacy checkbox timestamp is never evidence.
     */
    fun canActivateGrant(
        ownerId: String,
        ageState: AgeState,
        grant: ShareGrant,
        links: List<FamilyLink>,
        approvals: List<ConsentRecord>,
        grandfatheredIds: Set<String>,
        now: Long,
    ): Boolean =
        grant.ownerId == ownerId &&
            GuardianConsentPolicy.isEffective(grant, ageState, links, approvals, grandfatheredIds, now)

    /**
     * Link removal. Allowed ONLY for the two parties of that link, and only as follows: a VERIFIED guardian link
     * (MINOR profile) can be removed solely by its parent (a child can never drop a verified guardian, otherwise it
     * could shed the stricter of two parents); a VERIFIED link between adults can be ended by either of them; a
     * PENDING link can be cancelled by its initiator or rejected by the counterparty.
     * A guardian can never remove another guardian's link. [links] / [records] are kept for source compatibility
     * and are not used. Idempotent for an already REVOKED link; REJECTED links cannot be removed.
     */
    fun removeLink(
        link: FamilyLink,
        actorId: String,
        links: List<FamilyLink> = emptyList(),
        records: List<ConsentRecord> = emptyList(),
    ): FamilyLink {
        require(mayRemove(link, actorId, links, records)) { "Actor may not remove this link" }
        if (link.status == FamilyLinkStatus.REVOKED) return link
        require(link.status == FamilyLinkStatus.VERIFIED || link.status == FamilyLinkStatus.PENDING) {
            "Only a PENDING or VERIFIED link can be removed"
        }
        return link.copy(status = FamilyLinkStatus.REVOKED, version = link.version + 1)
    }

    /** Whether [actorId] may remove [link] in its current status (see [removeLink]). */
    fun canRemove(link: FamilyLink, actorId: String): Boolean = mayRemove(link, actorId, emptyList(), emptyList())

    @Suppress("UNUSED_PARAMETER")
    private fun mayRemove(link: FamilyLink, actorId: String, links: List<FamilyLink>, records: List<ConsentRecord>): Boolean {
        if (actorId != link.parentId && actorId != link.childId) return false
        // A verified guardian link (child profile MINOR) belongs to the parent: only the parent removes it. A verified
        // link with an ADULT child profile binds no guardian, so either party may remove it (review B-V08, audit
        // 2026-12 (8)). PENDING: either party (initiator cancels, counterparty rejects). REVOKED/REJECTED: parties
        // only, the status checks live in removeLink.
        return if (link.status == FamilyLinkStatus.VERIFIED && link.childAgeProfile == AgeProfile.MINOR) {
            actorId == link.parentId
        } else {
            true
        }
    }

    /**
     * An inbound `family.link.revoke` is valid only from the other party of the link ([selfId] is a party) and
     * only if that author may remove the link in its current status (a child's revoke of a VERIFIED link is not).
     */
    fun isValidRemoteRevoke(link: FamilyLink, envelopeAuthor: String, selfId: String): Boolean =
        ((link.parentId == selfId && link.childId == envelopeAuthor) ||
            (link.childId == selfId && link.parentId == envelopeAuthor)) &&
            mayRemove(link, envelopeAuthor, emptyList(), emptyList())

    /**
     * Child side of an inbound `family.link.revoke`: valid only from one of the two parties of [link] who may
     * remove it in its current status; another guardian's removal and a child's removal of a VERIFIED link are
     * rejected ([links] / [records] are unused, kept for source compatibility).
     */
    fun isValidLinkRemoval(
        link: FamilyLink,
        envelopeAuthor: String,
        links: List<FamilyLink>,
        records: List<ConsentRecord>,
    ): Boolean = mayRemove(link, envelopeAuthor, links, records)

    /**
     * Consent rows to mark withdrawn after [removed] was removed ([linksAfter] already contains it as REVOKED):
     * the removed guardian's `GUARDIAN_ADD` rows (so it cannot come back qualified), and, only when no verified
     * guardian is left, every PENDING/APPROVED row of the child. While another guardian remains, other approvals
     * stay valid.
     */
    fun consentsAffectedByLinkRemoval(
        removed: FamilyLink,
        linksAfter: List<FamilyLink>,
        records: List<ConsentRecord>,
    ): List<ConsentRecord> {
        val child = removed.childId
        val noGuardianLeft = GuardianConsentPolicy.verifiedGuardians(child, linksAfter, records).isEmpty()
        return records.filter {
            it.request.childId == child &&
                (it.status == ConsentStatus.PENDING || it.status == ConsentStatus.APPROVED) &&
                (
                    noGuardianLeft ||
                        (it.request.subject == ConsentSubject.GUARDIAN_ADD && it.request.subjectId == removed.parentId)
                    )
        }
    }

    /**
     * Legacy checkbox-based check, kept only so existing callers compile until they are rewired to
     * [canActivateGrant]. A co-consent timestamp is NOT evidence of guardian approval.
     */
    fun canActivateShareGrant(
        ownerId: String,
        ownerAgeProfile: AgeProfile,
        grant: ShareGrant,
        verifiedLinks: List<FamilyLink>,
        guardianCoConsentAtMs: Long?,
        coConsentGuardianId: String? = null,
    ): Boolean {
        if (!grant.active || grant.ownerId != ownerId) return false
        if (ownerAgeProfile == AgeProfile.ADULT) return true
        val consentTs = guardianCoConsentAtMs ?: return false
        if (consentTs <= 0L) return false
        val hasVerifiedLink = verifiedLinks.any {
            it.status == FamilyLinkStatus.VERIFIED &&
                it.childId == ownerId &&
                (coConsentGuardianId == null || it.parentId == coConsentGuardianId)
        }
        return hasVerifiedLink
    }
}
