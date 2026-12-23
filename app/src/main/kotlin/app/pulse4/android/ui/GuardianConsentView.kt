package app.pulse4.android.ui

import app.pulse4.android.di.ConsentItem
import app.pulse4.android.di.ConsentRole
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.DecisionProof

/*
 * Audit 9 (24): what a guardian's screen makes of the consent rows, kept free of Compose so that tests can hold it to
 * the rule. Nothing is shown as another guardian's decision on the word of the child's phone alone, and nothing this
 * guardian approved or still has to decide disappears on that word.
 *
 * The rows have to come with their proof (`ShareService.consentItems`, `GuardianConsentService.withCoGuardianProof`).
 * A row without one counts as unverified.
 */

private const val RECENT_WINDOW_MS = 7L * 24 * 3600 * 1000
private const val RECENT_LIMIT = 5

/** The decision stored with the row was signed by this phone, or by a guardian it knows and with a checked signature. */
internal val ConsentItem.decisionProven: Boolean get() = proof == DecisionProof.OWN || proof == DecisionProof.VERIFIED

private fun ConsentItem.decidedWithin(nowMs: Long): Boolean =
    (nowMs - (decidedAtMs ?: decision?.decidedAtMs ?: Long.MIN_VALUE)) in 0..RECENT_WINDOW_MS

private fun List<ConsentItem>.newestDecidedFirst(): List<ConsentItem> =
    sortedByDescending { it.decidedAtMs ?: it.decision?.decidedAtMs ?: it.createdAtMs }.take(RECENT_LIMIT)

/**
 * What the child's phone reported about another guardian in the last days and this phone cannot verify: requests
 * this guardian first heard of with a decision already attached. Shown apart, as the child's phone's word.
 */
internal fun recentUnverifiedReports(items: List<ConsentItem>, nowMs: Long): List<ConsentItem> = items
    .filter {
        it.role == ConsentRole.GUARDIAN_IN && (it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.REJECTED) &&
            it.decision != null && !it.decisionProven && it.decidedWithin(nowMs)
    }
    .newestDecidedFirst()

/**
 * Requests this guardian had in its list and that, by the child's phone, no longer apply (review B-11: the child
 * withdrew them). They can no longer be decided; they stay listed for a few days so that a request never just
 * disappears. A request that a newer one for the same thing replaced is not repeated here: the guardian has the
 * newer one in front of it.
 */
internal fun recentlyVoidedRequests(items: List<ConsentItem>, nowMs: Long): List<ConsentItem> {
    val rows = items.filter { it.role == ConsentRole.GUARDIAN_IN }
    return rows
        .filter { voided ->
            (voided.status == ConsentStatus.SUPERSEDED || voided.status == ConsentStatus.EXPIRED) &&
                voided.decision == null && voided.decidedAtMs != null && voided.decidedWithin(nowMs) &&
                rows.none {
                    it.request.childId == voided.request.childId && it.subject == voided.subject &&
                        it.subjectId == voided.subjectId && it.permissionVersion > voided.permissionVersion
                }
        }
        .newestDecidedFirst()
}

/** One line of "what is approved for this child" on a guardian's phone. */
internal data class GuardianApproval(
    val item: ConsentItem,
    /** Who approved and how this phone knows: itself, a guardian it knows, or only the child's phone says so. */
    val proof: DecisionProof,
    /** Who approved, by the row or by the child's phone. */
    val approverId: String?,
    /**
     * This guardian approved it, and the child's phone has reported since that it no longer applies. The phone
     * cannot check that, so the approval stays listed and can still be revoked.
     */
    val reportedVoid: Boolean = false,
    /** This guardian refused the request; the child's phone says that somebody else approved it. */
    val afterOwnRefusal: Boolean = false,
)

/**
 * What is approved for [childId], one or two lines for each sharing, circle and added guardian:
 *
 * - the newest version that this guardian or a guardian it knows approved; this guardian's own approval stays here
 *   also after the child's phone reported it void ([GuardianApproval.reportedVoid]);
 * - above it, a newer version of which only the child's phone says that somebody approved it
 *   ([DecisionProof.UNVERIFIED]), also when this guardian refused that version itself. It never takes the place of
 *   the first line, and it can be revoked like any other.
 *
 * Nothing at or below a revoked version is listed: a revocation ends the permission.
 */
internal fun guardianApprovals(items: List<ConsentItem>, childId: String): List<GuardianApproval> = items
    .filter { it.role == ConsentRole.GUARDIAN_IN && it.request.childId == childId }
    .groupBy { it.subject to it.subjectId }.values
    .flatMap { rows ->
        val revokedUpTo = rows.filter { it.status == ConsentStatus.REVOKED }.maxOfOrNull { it.permissionVersion } ?: Long.MIN_VALUE
        val live = rows.filter { it.permissionVersion > revokedUpTo }
        val approvals = live.filter { it.decision?.verdict == ConsentVerdict.APPROVED }
        val inForce = approvals.filter { it.status == ConsentStatus.APPROVED }
        val ownReportedVoid = approvals.filter {
            it.proof == DecisionProof.OWN && (it.status == ConsentStatus.SUPERSEDED || it.status == ConsentStatus.EXPIRED)
        }
        val known = (inForce.filter { it.decisionProven } + ownReportedVoid).maxByOrNull { it.permissionVersion }
        val refusedButClaimed = live.filter { it.status == ConsentStatus.REJECTED && it.unverifiedClaim?.verdict == ConsentVerdict.APPROVED }
        val claimed = (inForce.filter { !it.decisionProven } + refusedButClaimed)
            .filter { it.permissionVersion > (known?.permissionVersion ?: Long.MIN_VALUE) }
            .maxByOrNull { it.permissionVersion }
        listOfNotNull(
            known?.let {
                GuardianApproval(it, it.proof ?: DecisionProof.UNVERIFIED, it.decision?.guardianId, reportedVoid = it.status != ConsentStatus.APPROVED)
            },
            claimed?.let {
                val afterRefusal = it.status == ConsentStatus.REJECTED
                val approver = if (afterRefusal) it.unverifiedClaim?.guardianId else it.decision?.guardianId
                GuardianApproval(it, DecisionProof.UNVERIFIED, approver, afterOwnRefusal = afterRefusal)
            },
        )
    }
    .sortedBy { it.item.createdAtMs }
