package app.pulse4.sharing

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.Provider
import java.security.MessageDigest
import java.time.LocalDate
import kotlinx.serialization.Serializable

/**
 * Verified guardian consent for minors (pure JVM logic, no crypto dependency).
 *
 * Trust anchor: a guardian is the `parentId` of a VERIFIED [FamilyLink] with `childAgeProfile == MINOR` and
 * `childId == self`, and which is "qualified": it is the founding (earliest verified) guardian link or a
 * `GUARDIAN_ADD` approval from an existing guardian exists for it ([GuardianConsentPolicy.verifiedGuardians]).
 * A child can have several guardians; any single verified guardian can decide a request (first valid decision
 * wins), revoke any approval or remove any guardian link. Signatures are checked through an injected
 * [SignatureVerifier]; the caller resolves the signer's Ed25519 key from the contact and must only return a
 * verifier when the contact's key derives to the claimed identity id.
 */

/** Verifies a detached signature (lowercase hex) over the given bytes with an already resolved key. */
typealias SignatureVerifier = (bytes: ByteArray, signatureHex: String) -> Boolean

/** Resolves the verifier for an identity id; `null` when the contact is unknown or its key does not match the id. */
typealias SignatureVerifierResolver = (identityId: String) -> SignatureVerifier?

@Serializable
enum class ConsentStatus { PENDING, APPROVED, REJECTED, EXPIRED, REVOKED, SUPERSEDED }

@Serializable
enum class ConsentVerdict { APPROVED, REJECTED }

/** What a consent request is about. Each subject type has its own canonical shape (domain separation). */
@Serializable
enum class ConsentSubject { SHARE_GRANT, CIRCLE_MEMBERSHIP, GUARDIAN_ADD }

@Serializable
enum class MembershipAction { JOIN, CREATE }

/** The sharing terms a guardian approves; everything that widens what a recipient can see is in here. */
@Serializable
data class GrantTerms(
    val recipients: Set<String>,
    val fields: Set<Field>,
    val planRights: Map<String, PlanRight> = emptyMap(),
    val scope: TimeScope,
    /** `null` means all sources. */
    val sources: Set<Provider>? = null,
)

fun ShareGrant.terms(): GrantTerms = GrantTerms(recipients, fields, planRights, scope, sources)

/**
 * Child -> ALL verified guardians: asks for approval of one subject at [permissionVersion]. The request bytes
 * are identical for every guardian, so there is a single digest; the signer is bound in the decision.
 *
 * - [ConsentSubject.SHARE_GRANT]: [subjectId] is the grant id, [terms] (and optional [groupId], [baseline]) are set.
 * - [ConsentSubject.CIRCLE_MEMBERSHIP]: [subjectId] is the circle id; [subjectName] (circle name),
 *   [circleAdminId] and [action] are set.
 * - [ConsentSubject.GUARDIAN_ADD]: [subjectId] is the id of the proposed new guardian (derived from its public
 *   key), [subjectName] its display name and [subjectKeyDigest] the SHA-256 hex of its public key material.
 */
@Serializable
data class GuardianConsentRequest(
    val schema: Int = 1,
    val subject: ConsentSubject = ConsentSubject.SHARE_GRANT,
    val requestId: String,
    /** 16 random bytes, 32 lowercase hex characters. */
    val nonce: String,
    /** The verified guardians this request was addressed to (at issue time). */
    val guardianIds: Set<String>,
    val childId: String,
    /** Grant id, circle id or new guardian id, depending on [subject]. */
    val subjectId: String,
    val permissionVersion: Long,
    val groupId: String? = null,
    val terms: GrantTerms? = null,
    /** Currently approved terms (what the guardian already agreed to), `null` when nothing was approved yet. */
    val baseline: GrantTerms? = null,
    val subjectName: String? = null,
    val circleAdminId: String? = null,
    val action: MembershipAction? = null,
    val subjectKeyDigest: String? = null,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    /** Nepovinné čitelné názvy identit z pohledu dítěte (příjemci, správce kruhu, druhý rodič); mimo kanonický podpis. */
    val displayNames: Map<String, String> = emptyMap(),
    /**
     * CIRCLE_MEMBERSHIP: every other admin of the circle besides [circleAdminId] at request time. Signed (when
     * non-empty), shown to the guardian, and the stored circle may never have an admin outside
     * [approvedCircleAdmins] (audit 2026-12: co-admins used to gain power over a minor's circle unseen).
     */
    val circleCoAdminIds: Set<String> = emptySet(),
    /** CIRCLE_MEMBERSHIP JOIN: the authenticated author of the invitation; signed when present. */
    val inviterId: String? = null,
    /**
     * CIRCLE_MEMBERSHIP: the members of the circle as the child's device listed them at request time (review B-08:
     * the guardian sees who is in the circle). Information only and, like [displayNames], outside the canonical
     * signature, so that guardians on an older release still compute the same digest; the approval stays bound to
     * the name and the admins.
     */
    val circleMemberIds: Set<String> = emptySet(),
    /**
     * CIRCLE_MEMBERSHIP, a change of a circle the child is already in (review B-01): the admins the approval in
     * force covers, so the guardian sees who is new. Empty for a first request. Information only, not signed.
     */
    val circlePreviousAdminIds: Set<String> = emptySet(),
) {
    /** The admins a CIRCLE_MEMBERSHIP approval covers. */
    val approvedCircleAdmins: Set<String> get() = setOfNotNull(circleAdminId) + circleCoAdminIds

    /** Permission id = `subjectId#permissionVersion`. */
    val permissionId: String get() = "$subjectId#$permissionVersion"

    companion object {
        /** Upper bound of [circleMemberIds]; a larger circle lists its first members only. */
        const val MAX_LISTED_MEMBERS = 256
    }

    /** Each subject type carries exactly its own fields. */
    val wellFormed: Boolean
        get() = guardianIds.isNotEmpty() && childId !in guardianIds && displayNames.size <= 64 &&
            circleMemberIds.size <= MAX_LISTED_MEMBERS && circlePreviousAdminIds.size <= MAX_LISTED_MEMBERS &&
            subjectFieldsWellFormed

    private val subjectFieldsWellFormed: Boolean
        get() = when (subject) {
            ConsentSubject.SHARE_GRANT ->
                terms != null && subjectName == null && circleAdminId == null && action == null && subjectKeyDigest == null &&
                    circleCoAdminIds.isEmpty() && inviterId == null
            ConsentSubject.CIRCLE_MEMBERSHIP ->
                terms == null && baseline == null && groupId == null &&
                    subjectName != null && circleAdminId != null && action != null && subjectKeyDigest == null &&
                    circleCoAdminIds.size <= 64 && circleAdminId !in circleCoAdminIds && childId !in circleCoAdminIds &&
                    inviterId != childId
            ConsentSubject.GUARDIAN_ADD ->
                terms == null && baseline == null && groupId == null && circleAdminId == null && action == null &&
                    subjectName != null && subjectKeyDigest != null && subjectId !in guardianIds && subjectId != childId &&
                    circleCoAdminIds.isEmpty() && inviterId == null
        }
}

/** Guardian -> child: signed decision over the digest of the child's canonical request. */
@Serializable
data class GuardianDecision(
    val schema: Int = 1,
    val verdict: ConsentVerdict,
    val requestId: String,
    /** The signer (any verified guardian the request was addressed to). */
    val guardianId: String,
    val childId: String,
    /** Lowercase hex SHA-256 of [ConsentCanonical.request]. */
    val requestDigest: String,
    val decidedAtMs: Long,
    val signatureHex: String,
)

/** Guardian -> child: withdraws a previously approved permission (any verified guardian may do so). */
@Serializable
data class GuardianRevocation(
    val schema: Int = 1,
    val requestId: String,
    /** The signer. */
    val guardianId: String,
    val childId: String,
    val permissionId: String,
    val revokedAtMs: Long,
    val signatureHex: String,
)

/** Guardian -> child: one-time release of the age lock (MINOR -> ADULT); any verified guardian may sign. */
@Serializable
data class GuardianAgeRelease(
    val schema: Int = 1,
    /** The signer. */
    val guardianId: String,
    val childId: String,
    /** The signer's own family link. */
    val linkId: String,
    val nonce: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val signatureHex: String,
    /**
     * Audit 9 (24): only on the notice that the child's phone sends to the other guardians, the signer's public key
     * (64 B, base64). Not signed and never trusted by itself: a guardian's phone uses it only when the signer is a
     * guardian that it knows and the id derives from the key. Missing from older senders, ignored by older receivers.
     */
    val signerKeyB64: String? = null,
)

/** A stored consent row as seen by the policy (child-side outgoing request or guardian-side incoming one). */
@Serializable
data class ConsentRecord(
    val request: GuardianConsentRequest,
    val status: ConsentStatus,
    val decision: GuardianDecision? = null,
    /**
     * Audit 9 (24): in a consent sync, the guardian's revocation that made the request [ConsentStatus.REVOKED].
     * Without it a guardian's phone takes the state only as the child's report that the request is void. Missing
     * from older senders, ignored by older receivers.
     */
    val revocation: GuardianRevocation? = null,
)

/**
 * Child -> verified guardian(s): synchronizes already-decided consent records so that:
 * 1) a newly added 2nd guardian receives the child's prior approved consents and can manage/revoke them (Audit H-4),
 * 2) co-guardians are notified when another guardian already approved, rejected or revoked a request.
 */
@Serializable
data class GuardianConsentSync(
    val schema: Int = 1,
    val childId: String,
    val records: List<ConsentRecord>,
    /** Čitelné názvy identit z pohledu dítěte (příjemci, správce kruhu, rozhodující rodič). */
    val displayNames: Map<String, String> = emptyMap(),
    val sentAtMs: Long,
    /**
     * Audit 9 (24): public keys (64 B, base64) of the guardians whose decisions and revocations the records carry,
     * by identity, as the child's phone holds them. Guardians need not be each other's contacts, so this is how the
     * key of a guardian that the receiver approved itself reaches it. A key shows only that an identity signed,
     * never that it is a guardian ([CoGuardianTrust]). Missing from older senders, ignored by older receivers.
     */
    val guardianKeys: Map<String, String> = emptyMap(),
)

/** Result of a verification; `OK` is the only success value. */
enum class ConsentCheck {
    OK,
    UNSUPPORTED_SCHEMA,
    MALFORMED,
    AUTHOR_MISMATCH,
    UNKNOWN_REQUEST,
    ID_MISMATCH,
    NOT_A_GUARDIAN,
    NOT_PENDING,
    NOT_APPROVED,
    EXPIRED,
    INVALID_VALIDITY,
    LINK_INVALID,
    DIGEST_MISMATCH,
    PROPOSAL_MISMATCH,
    OLDER_PERMISSION_VERSION,
    DUPLICATE_REQUEST,
    BAD_NONCE,
    GUARDIAN_ADD_MISSING,
    TOO_MANY_GUARDIANS,
    NO_GUARDIAN_KEY,
    BAD_SIGNATURE,
    /** The subject of this approval cannot be revoked by a guardian (GUARDIAN_ADD: guardians are equal). */
    REVOCATION_NOT_ALLOWED,

    /** Consent sync: the signer of a decision is nobody this phone knows as a guardian of the child ([CoGuardianTrust]). */
    UNKNOWN_GUARDIAN,

    /** Consent sync: `REVOKED` without a revocation that this phone can check. */
    UNPROVEN_REVOCATION,
    ;

    val ok: Boolean get() = this == OK

    /**
     * Audit 9 (24), for a record of a consent sync: it is well formed, but only the child's phone says so. The
     * guardian's phone keeps such a record apart as unverified and changes nothing of its own because of it.
     */
    val unproven: Boolean get() = this == UNKNOWN_GUARDIAN || this == NO_GUARDIAN_KEY || this == UNPROVEN_REVOCATION
}

/**
 * Deterministic canonical bytes that are signed / hashed. NOT JSON: a domain header line followed by
 * `key=value\n` lines in a fixed order, `subject=` first. Sets are sorted, plan rights are sorted by plan id,
 * `*` stands for "all/none" (`null` sources, `null` group, `null` scope bound). String values are
 * percent-escaped (`% \n \r , | : * =`) so values can never inject lines or separators.
 */
object ConsentCanonical {
    const val REQUEST_HEADER = "P4-GC-v1"
    const val DECISION_HEADER = "P4-GD-v1"
    const val REVOCATION_HEADER = "P4-GR-v1"
    const val AGE_RELEASE_HEADER = "P4-GA-v1"

    fun request(r: GuardianConsentRequest): ByteArray = build(REQUEST_HEADER) {
        line("subject", r.subject.name)
        line("schema", r.schema.toString())
        line("requestId", esc(r.requestId))
        line("nonce", esc(r.nonce))
        line("guardianIds", r.guardianIds.sorted().joinToString(",", transform = ::esc))
        line("childId", esc(r.childId))
        when (r.subject) {
            ConsentSubject.SHARE_GRANT -> {
                line("grantId", esc(r.subjectId))
                line("permissionVersion", r.permissionVersion.toString())
                line("groupId", r.groupId?.let(::esc) ?: STAR)
                terms("", requireNotNull(r.terms) { "share request without terms" })
                val b = r.baseline
                if (b == null) {
                    line("baseline", "none")
                } else {
                    line("baseline", "present")
                    terms("baseline.", b)
                }
            }
            ConsentSubject.CIRCLE_MEMBERSHIP -> {
                line("circleId", esc(r.subjectId))
                line("permissionVersion", r.permissionVersion.toString())
                line("circleName", esc(requireNotNull(r.subjectName) { "membership request without name" }))
                line("circleAdminId", esc(requireNotNull(r.circleAdminId) { "membership request without admin" }))
                // Optional lines only when set, so requests signed before they existed keep their digest.
                if (r.circleCoAdminIds.isNotEmpty()) line("circleCoAdminIds", r.circleCoAdminIds.sorted().joinToString(",", transform = ::esc))
                r.inviterId?.let { line("inviterId", esc(it)) }
                line("action", requireNotNull(r.action) { "membership request without action" }.name)
            }
            ConsentSubject.GUARDIAN_ADD -> {
                line("newGuardianId", esc(r.subjectId))
                line("permissionVersion", r.permissionVersion.toString())
                line("newGuardianName", esc(requireNotNull(r.subjectName) { "guardian add without name" }))
                line("newGuardianKeyDigest", esc(requireNotNull(r.subjectKeyDigest) { "guardian add without key digest" }))
            }
        }
        line("issuedAtMs", r.issuedAtMs.toString())
        line("expiresAtMs", r.expiresAtMs.toString())
    }

    fun requestDigestHex(r: GuardianConsentRequest): String = sha256Hex(request(r))

    fun decision(d: GuardianDecision): ByteArray = build(DECISION_HEADER) {
        line("decision", d.verdict.name)
        line("requestDigest", esc(d.requestDigest))
        line("requestId", esc(d.requestId))
        line("guardianId", esc(d.guardianId))
        line("childId", esc(d.childId))
        line("decidedAtMs", d.decidedAtMs.toString())
    }

    fun revocation(r: GuardianRevocation): ByteArray = build(REVOCATION_HEADER) {
        line("requestId", esc(r.requestId))
        line("guardianId", esc(r.guardianId))
        line("childId", esc(r.childId))
        line("permissionId", esc(r.permissionId))
        line("revokedAtMs", r.revokedAtMs.toString())
    }

    fun ageRelease(a: GuardianAgeRelease): ByteArray = build(AGE_RELEASE_HEADER) {
        line("guardianId", esc(a.guardianId))
        line("childId", esc(a.childId))
        line("linkId", esc(a.linkId))
        line("nonce", esc(a.nonce))
        line("issuedAtMs", a.issuedAtMs.toString())
        line("expiresAtMs", a.expiresAtMs.toString())
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private const val STAR = "*"

    private class Builder {
        val sb = StringBuilder()

        fun line(key: String, value: String) {
            sb.append(key).append('=').append(value).append('\n')
        }

        fun terms(prefix: String, t: GrantTerms) {
            line(prefix + "recipients", t.recipients.sorted().joinToString(",", transform = ::esc))
            line(prefix + "fields", t.fields.map { it.name }.sorted().joinToString(","))
            line(
                prefix + "planRights",
                t.planRights.entries.sortedBy { it.key }.joinToString(",") { esc(it.key) + ":" + it.value.name },
            )
            line(
                prefix + "scope",
                t.scope.kind.name + "|" + (t.scope.from?.let(::esc) ?: STAR) + "|" + (t.scope.to?.let(::esc) ?: STAR),
            )
            line(prefix + "sources", t.sources?.map { it.name }?.sorted()?.joinToString(",") ?: STAR)
        }
    }

    private fun build(header: String, block: Builder.() -> Unit): ByteArray {
        val b = Builder()
        b.sb.append(header).append('\n')
        b.block()
        return b.sb.toString().toByteArray(Charsets.UTF_8)
    }

    internal fun esc(s: String): String {
        if (s.isEmpty()) return "%"
        val out = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                '%', '\n', '\r', ',', '|', ':', '*', '=' -> out.append('%').append("%02X".format(c.code))
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}

object GuardianConsentPolicy {
    const val SCHEMA = 1
    const val DEFAULT_REQUEST_TTL_MS: Long = 7L * 24 * 3600 * 1000
    const val MAX_REQUEST_TTL_MS: Long = 30L * 24 * 3600 * 1000
    /** Sane cap on the number of guardians of one child. */
    const val MAX_GUARDIANS = 4
    private const val NONCE_HEX_LEN = 32
    private val HEX = Regex("^[0-9a-f]+$")

    /** A VERIFIED guardian link for [childId] (child flagged MINOR); says nothing about qualification. */
    fun isGuardianLink(link: FamilyLink, childId: String): Boolean =
        link.status == FamilyLinkStatus.VERIFIED &&
            link.childAgeProfile == AgeProfile.MINOR &&
            link.childId == childId

    /**
     * The ids of the child's verified guardians: parents of VERIFIED MINOR links that are qualified, i.e. the
     * founding (earliest verified, ties by link id) link, or a link with an APPROVED, unrevoked, intact
     * `GUARDIAN_ADD` record from [records] for that parent. A self-appointed "guardian" the child added without
     * an existing guardian's approval is therefore never part of the set. [records] are the child's records.
     */
    private fun hasActiveGuardianAddApproval(records: List<ConsentRecord>, parentId: String, childId: String): Boolean {
        val approved = latestApprovedRequest(records, ConsentSubject.GUARDIAN_ADD, parentId, childId) ?: return false
        // Audit 2026-12 (5): a newer rejection of the same parent wins over an older approval.
        val rejectedLater = records.any {
            it.request.subject == ConsentSubject.GUARDIAN_ADD && it.request.subjectId == parentId &&
                it.request.childId == childId && it.status == ConsentStatus.REJECTED &&
                it.request.permissionVersion > approved.permissionVersion
        }
        return !rejectedLater
    }

    fun verifiedGuardians(childId: String, links: List<FamilyLink>, records: List<ConsentRecord>): Set<String> {
        val candidates = links.filter { isGuardianLink(it, childId) }
        if (candidates.isEmpty()) return emptySet()
        val founder = candidates.minWithOrNull(compareBy<FamilyLink>({ it.verifiedAtMs ?: Long.MAX_VALUE }, { it.id }))
        return candidates
            .filter { it === founder || hasActiveGuardianAddApproval(records, it.parentId, childId) }
            .map { it.parentId }
            .toSet()
    }

    /** The verified guardian link of [guardianId] for [childId], if that guardian is qualified. */
    fun guardianLink(links: List<FamilyLink>, records: List<ConsentRecord>, childId: String, guardianId: String): FamilyLink? =
        if (guardianId in verifiedGuardians(childId, links, records)) {
            links.firstOrNull { isGuardianLink(it, childId) && it.parentId == guardianId }
        } else {
            null
        }

    /**
     * May [link] (a guardian link of [childId] that the counterparty accepted) become VERIFIED on the child's
     * device? The first guardian needs nothing; every further guardian needs a `GUARDIAN_ADD` approval from an
     * existing guardian for exactly this parent id, and at most [MAX_GUARDIANS] guardians are allowed.
     */
    fun canVerifyGuardianLink(
        link: FamilyLink,
        childId: String,
        links: List<FamilyLink>,
        records: List<ConsentRecord>,
    ): ConsentCheck {
        if (link.childId != childId || link.childAgeProfile != AgeProfile.MINOR || link.parentId == childId) {
            return ConsentCheck.LINK_INVALID
        }
        val others = links.filter { it.id != link.id }
        val existing = verifiedGuardians(childId, others, records)
        if (existing.isEmpty()) return ConsentCheck.OK
        if (link.parentId in existing) return ConsentCheck.OK
        if (existing.size >= MAX_GUARDIANS) return ConsentCheck.TOO_MANY_GUARDIANS
        return if (hasActiveGuardianAddApproval(records, link.parentId, childId)) {
            ConsentCheck.OK
        } else {
            ConsentCheck.GUARDIAN_ADD_MISSING
        }
    }

    private fun checkAddressees(guardianIds: Set<String>, childId: String, ttlMs: Long) {
        require(guardianIds.isNotEmpty() && guardianIds.size <= MAX_GUARDIANS) { "Invalid guardian set" }
        require(childId !in guardianIds) { "Child cannot be its own guardian" }
        require(ttlMs in 1..MAX_REQUEST_TTL_MS) { "Invalid request ttl" }
    }

    /** Builds a share request for [grant], addressed to [guardianIds] (all verified guardians of the child). */
    fun newRequest(
        requestId: String,
        nonce: String,
        guardianIds: Set<String>,
        grant: ShareGrant,
        permissionVersion: Long,
        baseline: GrantTerms?,
        nowMs: Long,
        ttlMs: Long = DEFAULT_REQUEST_TTL_MS,
        displayNames: Map<String, String> = emptyMap(),
    ): GuardianConsentRequest {
        checkAddressees(guardianIds, grant.ownerId, ttlMs)
        return GuardianConsentRequest(
            requestId = requestId,
            nonce = nonce,
            guardianIds = guardianIds,
            childId = grant.ownerId,
            subject = ConsentSubject.SHARE_GRANT,
            subjectId = grant.id,
            permissionVersion = permissionVersion,
            groupId = grant.groupId,
            terms = grant.terms(),
            baseline = baseline,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
            displayNames = displayNames,
        )
    }

    /** Builds a circle join/create request; the guardians see [circleName] and [circleAdminId]. */
    fun newMembershipRequest(
        requestId: String,
        nonce: String,
        guardianIds: Set<String>,
        childId: String,
        circleId: String,
        circleName: String,
        circleAdminId: String,
        action: MembershipAction,
        permissionVersion: Long,
        nowMs: Long,
        ttlMs: Long = DEFAULT_REQUEST_TTL_MS,
        displayNames: Map<String, String> = emptyMap(),
        coAdminIds: Set<String> = emptySet(),
        inviterId: String? = null,
        memberIds: Set<String> = emptySet(),
        previousAdminIds: Set<String> = emptySet(),
    ): GuardianConsentRequest {
        checkAddressees(guardianIds, childId, ttlMs)
        return GuardianConsentRequest(
            circleCoAdminIds = coAdminIds - circleAdminId,
            inviterId = inviterId,
            circleMemberIds = memberIds.take(GuardianConsentRequest.MAX_LISTED_MEMBERS).toSet(),
            circlePreviousAdminIds = previousAdminIds.take(GuardianConsentRequest.MAX_LISTED_MEMBERS).toSet(),
            requestId = requestId,
            nonce = nonce,
            guardianIds = guardianIds,
            childId = childId,
            subject = ConsentSubject.CIRCLE_MEMBERSHIP,
            subjectId = circleId,
            permissionVersion = permissionVersion,
            subjectName = circleName,
            circleAdminId = circleAdminId,
            action = action,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
            displayNames = displayNames,
        )
    }

    /**
     * Builds a request to add [newGuardianId] as another guardian; addressed to the EXISTING guardians. The new
     * id must be the public-key-derived identity id; [newGuardianKeyDigest] is the SHA-256 hex of its key.
     */
    fun newGuardianAddRequest(
        requestId: String,
        nonce: String,
        existingGuardianIds: Set<String>,
        childId: String,
        newGuardianId: String,
        newGuardianName: String,
        newGuardianKeyDigest: String,
        permissionVersion: Long,
        nowMs: Long,
        ttlMs: Long = DEFAULT_REQUEST_TTL_MS,
    ): GuardianConsentRequest {
        checkAddressees(existingGuardianIds, childId, ttlMs)
        require(newGuardianId !in existingGuardianIds && newGuardianId != childId) { "Invalid new guardian id" }
        return GuardianConsentRequest(
            requestId = requestId,
            nonce = nonce,
            guardianIds = existingGuardianIds,
            childId = childId,
            subject = ConsentSubject.GUARDIAN_ADD,
            subjectId = newGuardianId,
            permissionVersion = permissionVersion,
            subjectName = newGuardianName,
            subjectKeyDigest = newGuardianKeyDigest,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
        )
    }

    /** Does [grant] carry exactly the terms (and ids) the [request] asked approval for? */
    fun matches(grant: ShareGrant, request: GuardianConsentRequest): Boolean =
        request.subject == ConsentSubject.SHARE_GRANT &&
            grant.active &&
            grant.id == request.subjectId &&
            grant.ownerId == request.childId &&
            grant.groupId == request.groupId &&
            grant.terms() == request.terms

    /** Subset test per field: everything in [candidate] is allowed by [approved]. */
    fun covers(approved: GrantTerms, candidate: GrantTerms): Boolean {
        if (!approved.recipients.containsAll(candidate.recipients)) return false
        if (!approved.fields.containsAll(candidate.fields)) return false
        val rightsOk = candidate.planRights.all { (planId, right) ->
            (approved.planRights[planId]?.ordinal ?: -1) >= right.ordinal
        }
        if (!rightsOk) return false
        if (!sourcesCovered(approved.sources, candidate.sources)) return false
        return scopeCovers(approved.scope, candidate.scope)
    }

    /**
     * The part of [current] that [wanted] keeps: common recipients, fields, sources and plan rights (the lower
     * right), within the scope of [current]. It never shares more than [current], so it needs no new approval
     * (review B-V02: the narrowing half of an edit that also widens). `null` when nothing is left in common.
     */
    fun commonPart(current: ShareGrant, wanted: ShareGrant): ShareGrant? {
        val recipients = current.recipients intersect wanted.recipients
        val fields = current.fields intersect wanted.fields
        val rights = current.planRights.mapNotNull { (plan, right) ->
            wanted.planRights[plan]?.let { plan to if (it.ordinal < right.ordinal) it else right }
        }.toMap()
        val sources = when {
            wanted.sources == null -> current.sources
            current.sources == null -> wanted.sources
            else -> current.sources intersect wanted.sources
        }
        val empty = recipients.isEmpty() || (fields.isEmpty() && rights.isEmpty()) || (sources != null && sources.isEmpty())
        return if (empty) {
            null
        } else {
            current.copy(
                recipients = recipients, fields = fields, planRights = rights, sources = sources,
                scope = if (scopeCovers(current.scope, wanted.scope)) wanted.scope else current.scope,
            )
        }
    }

    private fun sourcesCovered(outer: Set<Provider>?, inner: Set<Provider>?): Boolean =
        outer == null || (inner != null && outer.containsAll(inner))

    fun scopeCovers(outer: TimeScope, inner: TimeScope): Boolean {
        val outerFrom = outer.from?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return false
        val innerFrom = inner.from?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return false
        if (innerFrom.isBefore(outerFrom)) return false
        if (outer.kind == TimeScope.Kind.ONCE) {
            if (inner.kind != TimeScope.Kind.ONCE) return false
            val outerTo = outer.to?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return false
            val innerTo = inner.to?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return false
            if (innerTo.isAfter(outerTo)) return false
        }
        return true
    }

    /**
     * True when [candidate] only narrows what the owner's [existingGrants] already allow, per recipient
     * (fields, sources, scope and plan rights are all covered). Narrowing never needs a guardian.
     */
    fun isGrantNarrowing(existingGrants: List<ShareGrant>, candidate: ShareGrant): Boolean {
        if (existingGrants.isEmpty() || !candidate.active) return false
        val activeExisting = existingGrants.filter {
            it.active && it.ownerId == candidate.ownerId && it.groupId == candidate.groupId
        }
        if (activeExisting.isEmpty()) return false
        if (candidate.recipients.isEmpty()) return true
        return candidate.recipients.all { recipient ->
            val grantsForRecipient = activeExisting.filter { recipient in it.recipients }
            if (grantsForRecipient.isEmpty()) return@all false
            val fieldsCovered = candidate.fields.all { field ->
                grantsForRecipient.any { g ->
                    field in g.fields &&
                        sourcesCovered(g.sources, candidate.sources) &&
                        scopeCovers(g.scope, candidate.scope)
                }
            }
            val planRightsCovered = candidate.planRights.all { (planId, right) ->
                grantsForRecipient.any { g ->
                    (g.planRights[planId]?.ordinal ?: -1) >= right.ordinal &&
                        scopeCovers(g.scope, candidate.scope)
                }
            }
            fieldsCovered && planRightsCovered
        }
    }

    /**
     * Guardian side: validates an incoming request. [selfId] is the guardian, [envelopeAuthor] the
     * authenticated sender (must be the child, and [selfId] must be one of the addressed guardians with a
     * VERIFIED MINOR link to it). [existing] are the guardian's stored incoming records.
     */
    fun verifyIncomingRequest(
        selfId: String,
        envelopeAuthor: String,
        request: GuardianConsentRequest,
        links: List<FamilyLink>,
        existing: List<ConsentRecord>,
        now: Long,
    ): ConsentCheck {
        if (request.schema != SCHEMA) return ConsentCheck.UNSUPPORTED_SCHEMA
        if (!request.wellFormed || request.guardianIds.size > MAX_GUARDIANS) return ConsentCheck.MALFORMED
        if (selfId !in request.guardianIds || request.childId != envelopeAuthor) return ConsentCheck.ID_MISMATCH
        val hasLink = links.any { it.parentId == selfId && isGuardianLink(it, envelopeAuthor) }
        if (!hasLink) return ConsentCheck.LINK_INVALID
        if (request.nonce.length != NONCE_HEX_LEN || !HEX.matches(request.nonce)) return ConsentCheck.BAD_NONCE
        // The issue time comes from the child's clock. A clock that runs ahead is not a reason to refuse (review
        // B-09: such a child never got a request through and nothing told either side why): replays are stopped by
        // the request id and nonce, and the guardian counts the validity on its own clock ([effectiveExpiry]).
        if (request.permissionVersion < 1L || request.issuedAtMs > request.expiresAtMs ||
            request.expiresAtMs - request.issuedAtMs > MAX_REQUEST_TTL_MS
        ) {
            return ConsentCheck.INVALID_VALIDITY
        }
        if (now > request.expiresAtMs) return ConsentCheck.EXPIRED
        if (existing.any { it.request.requestId == request.requestId || it.request.nonce == request.nonce }) {
            return ConsentCheck.DUPLICATE_REQUEST
        }
        val highest = existing
            .filter { sameSubject(it.request, request) }
            .maxOfOrNull { it.request.permissionVersion }
        if (highest != null && request.permissionVersion <= highest) return ConsentCheck.OLDER_PERMISSION_VERSION
        return ConsentCheck.OK
    }

    /**
     * Guardian side: until when (guardian's clock) a request received at [receivedAtMs] may be decided. Never later
     * than the request says, and never longer after receipt than the validity the child asked for, so a child clock
     * that runs ahead cannot stretch a request beyond its time to live.
     */
    fun effectiveExpiry(request: GuardianConsentRequest, receivedAtMs: Long): Long {
        val ttl = (request.expiresAtMs - request.issuedAtMs).coerceIn(0L, MAX_REQUEST_TTL_MS)
        return minOf(request.expiresAtMs, receivedAtMs + ttl)
    }

    /**
     * Child side: verifies an incoming decision against the child's OWN stored request. The signer
     * (`decision.guardianId`) must be a verified guardian addressed by the request; the first valid decision
     * wins because only a PENDING request accepts one. [records] are all the child's outgoing records (the
     * stored one is looked up by requestId), [proposedGrant] is the locally stored grant a SHARE_GRANT request
     * was made for (ignored, may be `null`, for other subjects).
     */
    fun verifyDecision(
        selfId: String,
        envelopeAuthor: String,
        decision: GuardianDecision,
        proposedGrant: ShareGrant?,
        records: List<ConsentRecord>,
        links: List<FamilyLink>,
        now: Long,
        verifierFor: SignatureVerifierResolver,
        narrowingRecords: List<ConsentRecord> = records,
    ): ConsentCheck {
        if (decision.schema != SCHEMA) return ConsentCheck.UNSUPPORTED_SCHEMA
        if (envelopeAuthor != decision.guardianId) return ConsentCheck.AUTHOR_MISMATCH
        val stored = records.firstOrNull { it.request.requestId == decision.requestId }
            ?: return ConsentCheck.UNKNOWN_REQUEST
        val req = stored.request
        if (req.childId != selfId || decision.childId != selfId) return ConsentCheck.ID_MISMATCH
        if (!req.wellFormed) return ConsentCheck.MALFORMED
        // A REJECTED decision only narrows: guardian standing then comes from the structurally intact records
        // (narrowingRecords), so a co-guardian whose GUARDIAN_ADD signer's key is gone keeps it (audit 2026-12).
        val standing = if (decision.verdict == ConsentVerdict.REJECTED) narrowingRecords else records
        if (decision.guardianId !in req.guardianIds ||
            decision.guardianId !in verifiedGuardians(selfId, links, standing)
        ) {
            return ConsentCheck.NOT_A_GUARDIAN
        }
        if (stored.status != ConsentStatus.PENDING) return ConsentCheck.NOT_PENDING
        if (now > req.expiresAtMs || decision.decidedAtMs > req.expiresAtMs) return ConsentCheck.EXPIRED
        if (decision.requestDigest != ConsentCanonical.requestDigestHex(req)) return ConsentCheck.DIGEST_MISMATCH
        if (decision.verdict == ConsentVerdict.APPROVED) {
            if (req.subject == ConsentSubject.SHARE_GRANT && (proposedGrant == null || !matches(proposedGrant, req))) {
                return ConsentCheck.PROPOSAL_MISMATCH
            }
            val newer = records.any {
                sameSubject(it.request, req) &&
                    it.request.permissionVersion > req.permissionVersion &&
                    (it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.REVOKED)
            }
            if (newer) return ConsentCheck.OLDER_PERMISSION_VERSION
        }
        val verifier = verifierFor(decision.guardianId) ?: return ConsentCheck.NO_GUARDIAN_KEY
        if (!verifier(ConsentCanonical.decision(decision), decision.signatureHex)) return ConsentCheck.BAD_SIGNATURE
        return ConsentCheck.OK
    }

    /**
     * Child side: verifies a revocation of an APPROVED permission. ANY verified guardian may revoke, also an
     * approval another guardian gave. A `GUARDIAN_ADD` approval can NOT be revoked: guardians are equal and a
     * guardian leaves only by removing their own link ([REVOCATION_NOT_ALLOWED]).
     */
    fun verifyRevocation(
        selfId: String,
        envelopeAuthor: String,
        revocation: GuardianRevocation,
        records: List<ConsentRecord>,
        links: List<FamilyLink>,
        verifierFor: SignatureVerifierResolver,
        narrowingRecords: List<ConsentRecord> = records,
    ): ConsentCheck {
        if (revocation.schema != SCHEMA) return ConsentCheck.UNSUPPORTED_SCHEMA
        if (envelopeAuthor != revocation.guardianId) return ConsentCheck.AUTHOR_MISMATCH
        // A revocation only narrows access: it is looked up and guardian standing is decided among all stored
        // records (narrowingRecords), not only those whose approval can be re-verified right now. Otherwise an
        // approval whose signer contact was deleted could not be revoked and came back once re-added (audit 2026-12).
        val stored = narrowingRecords.firstOrNull { it.request.requestId == revocation.requestId }
            ?: return ConsentCheck.UNKNOWN_REQUEST
        val req = stored.request
        if (req.childId != selfId || revocation.childId != selfId || revocation.permissionId != req.permissionId) {
            return ConsentCheck.ID_MISMATCH
        }
        if (revocation.guardianId !in verifiedGuardians(selfId, links, narrowingRecords)) return ConsentCheck.NOT_A_GUARDIAN
        if (req.subject == ConsentSubject.GUARDIAN_ADD) return ConsentCheck.REVOCATION_NOT_ALLOWED
        // Povolíme přechod PENDING -> REVOKED (Audit H-4): pokud dorazí revokace rodiče A dříve než
        // opožděné APPROVED rodiče B, revokace vyhraje a pozdější APPROVED selže na NOT_PENDING.
        // Review B-04: a guardian revokes the permission, not one version of it. When the version it knows was
        // replaced by a newer one meanwhile, the revocation applies to that newer one ([revocationTarget]).
        if (revocationTarget(revocation, narrowingRecords) == null) return ConsentCheck.NOT_APPROVED
        val verifier = verifierFor(revocation.guardianId) ?: return ConsentCheck.NO_GUARDIAN_KEY
        if (!verifier(ConsentCanonical.revocation(revocation), revocation.signatureHex)) return ConsentCheck.BAD_SIGNATURE
        return ConsentCheck.OK
    }

    /**
     * The record a valid [revocation] ends. It is the named one while that is still APPROVED or PENDING. When the
     * named version was superseded, it is the newest version of the same permission that is in force (APPROVED and
     * not followed by a revoked one), or else the newest one still waiting. `null` when nothing is left to revoke.
     */
    @Suppress("ReturnCount")
    fun revocationTarget(revocation: GuardianRevocation, records: List<ConsentRecord>): ConsentRecord? {
        val named = records.firstOrNull { it.request.requestId == revocation.requestId } ?: return null
        if (named.status == ConsentStatus.APPROVED || named.status == ConsentStatus.PENDING) return named
        if (named.status != ConsentStatus.SUPERSEDED) return null
        val newer = records.filter {
            sameSubject(it.request, named.request) && it.request.permissionVersion > named.request.permissionVersion
        }
        val decisive = newer
            .filter { it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.REVOKED }
            .maxWithOrNull(
                compareBy<ConsentRecord> { it.request.permissionVersion }
                    .thenBy { if (it.status == ConsentStatus.REVOKED) 1 else 0 },
            )
        if (decisive != null && decisive.status == ConsentStatus.APPROVED) return decisive
        return newer
            .filter {
                it.status == ConsentStatus.PENDING &&
                    (decisive == null || it.request.permissionVersion > decisive.request.permissionVersion)
            }
            .maxByOrNull { it.request.permissionVersion }
    }

    /**
     * Re-verifies the stored APPROVED decision of [record] (digest, ids, signer among the addressed guardians,
     * signature); use when loading approvals for sending. Whether guardians still exist is checked by
     * [isEffective]; approvals survive the removal of the signing guardian while another guardian remains.
     */
    fun verifyStoredApproval(
        selfId: String,
        record: ConsentRecord,
        verifierFor: SignatureVerifierResolver,
    ): ConsentCheck {
        val d = record.decision ?: return ConsentCheck.NOT_APPROVED
        val req = record.request
        if (record.status != ConsentStatus.APPROVED || d.verdict != ConsentVerdict.APPROVED) {
            return ConsentCheck.NOT_APPROVED
        }
        if (!req.wellFormed || req.childId != selfId || d.childId != selfId || d.requestId != req.requestId) {
            return ConsentCheck.ID_MISMATCH
        }
        if (d.guardianId !in req.guardianIds) return ConsentCheck.NOT_A_GUARDIAN
        if (d.requestDigest != ConsentCanonical.requestDigestHex(req)) return ConsentCheck.DIGEST_MISMATCH
        val verifier = verifierFor(d.guardianId) ?: return ConsentCheck.NO_GUARDIAN_KEY
        if (!verifier(ConsentCanonical.decision(d), d.signatureHex)) return ConsentCheck.BAD_SIGNATURE
        return ConsentCheck.OK
    }

    private fun sameSubject(a: GuardianConsentRequest, b: GuardianConsentRequest): Boolean =
        a.subject == b.subject && a.subjectId == b.subjectId && a.childId == b.childId

    /**
     * Main enforcement rule: may [grant] flow data right now?
     *
     * - ADULT: whenever the grant is active.
     * - MINOR: active AND covered by the latest APPROVED terms (all of recipients, fields, plan rights,
     *   scope and sources are subsets), not REVOKED, while the child still has at least one verified guardian.
     *   Approvals survive the removal of one guardian; with the last guardian link gone nothing is effective.
     * - UNKNOWN: like MINOR, but grants whose id is in [grandfatheredIds] keep flowing.
     *
     * Narrowing therefore works offline: a narrower grant is still covered by the old approval.
     * Cryptographic re-verification of the stored decision is done by [verifyStoredApproval] when the
     * approvals are loaded; this function only checks structural integrity. [now] is reserved for
     * time-bound approvals and is currently not used.
     */
    @Suppress("UNUSED_PARAMETER")
    fun isEffective(
        grant: ShareGrant,
        ageState: AgeState,
        links: List<FamilyLink>,
        approvals: List<ConsentRecord>,
        grandfatheredIds: Set<String>,
        now: Long,
    ): Boolean {
        if (!grant.active) return false
        if (ageState == AgeState.ADULT) return true
        if (ageState == AgeState.UNKNOWN && grant.id in grandfatheredIds) return true
        val req = latestApprovedRequest(approvals, ConsentSubject.SHARE_GRANT, grant.id, grant.ownerId) ?: return false
        if (verifiedGuardians(grant.ownerId, links, approvals).isEmpty()) return false
        return req.terms?.let { covers(it, grant.terms()) } ?: false
    }

    /**
     * May the child [childId] take part in circle [circleId] (join / create / keep sending membership messages)?
     * ADULT: always. MINOR/UNKNOWN: only with an APPROVED, unrevoked CIRCLE_MEMBERSHIP approval while the child
     * still has a verified guardian. [now] is reserved, as in [isEffective].
     */
    @Suppress("UNUSED_PARAMETER")
    fun isMembershipAllowed(
        childId: String,
        circleId: String,
        ageState: AgeState,
        links: List<FamilyLink>,
        approvals: List<ConsentRecord>,
        now: Long,
        group: Group? = null,
        legacy: LegacyCircleApproval? = null,
    ): Boolean {
        if (ageState == AgeState.ADULT) return true
        val req = latestApprovedRequest(approvals, ConsentSubject.CIRCLE_MEMBERSHIP, circleId, childId) ?: return false
        if (group != null && !coversCircle(req, group, legacy)) return false
        return verifiedGuardians(childId, links, approvals).isNotEmpty()
    }

    /** The request of the approval that is in force for [circleId], or `null` (no approval, or revoked). */
    fun approvedCircleRequest(childId: String, circleId: String, approvals: List<ConsentRecord>): GuardianConsentRequest? =
        latestApprovedRequest(approvals, ConsentSubject.CIRCLE_MEMBERSHIP, circleId, childId)

    /**
     * Does [group] still match what the guardian approved in [req]: same circle, same name, and no admin the
     * guardian was not shown (audit 2026-12: an approval used to be bound to the circle id only, so a later
     * update could swap the admin or rename the circle without a new approval). A dissolved circle always
     * matches: it grants nothing. [legacy] widens an approval signed before the binding existed (review B-V01).
     */
    fun matchesApprovedCircle(req: GuardianConsentRequest, group: Group, legacy: LegacyCircleApproval? = null): Boolean =
        coversCircle(req, group, legacy) && (group.dissolved || group.effectiveAdmins.isNotEmpty())

    /**
     * Like [matchesApprovedCircle], but a copy without any admin also passes. The copy a minor's device keeps while
     * a new admin waits for the guardian ([CircleConsentPolicy.narrowed]) may have lost every approved admin; it
     * still holds nobody the guardian did not see.
     */
    @Suppress("ReturnCount")
    fun coversCircle(req: GuardianConsentRequest, group: Group, legacy: LegacyCircleApproval? = null): Boolean {
        if (req.subject != ConsentSubject.CIRCLE_MEMBERSHIP || group.id != req.subjectId) return false
        if (group.dissolved) return true
        val bound = legacy?.takeIf { it.requestId == req.requestId && it.circleId == group.id }
        val nameOk = group.name == req.subjectName || (bound != null && group.name == bound.name)
        val admins = if (bound == null) req.approvedCircleAdmins else req.approvedCircleAdmins + bound.admins
        return nameOk && admins.containsAll(group.effectiveAdmins)
    }

    /**
     * The request of the highest-version decisive (APPROVED or REVOKED) record of the subject, provided it is
     * APPROVED and structurally intact (decision matches request digest and ids, signer was an addressed
     * guardian). Returns `null` otherwise. Does not look at links.
     */
    private fun latestApprovedRequest(
        records: List<ConsentRecord>,
        subject: ConsentSubject,
        subjectId: String,
        childId: String,
    ): GuardianConsentRequest? {
        val latest = records
            .filter {
                it.request.subject == subject && it.request.subjectId == subjectId && it.request.childId == childId &&
                    (it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.REVOKED)
            }
            .maxWithOrNull(
                compareBy<ConsentRecord> { it.request.permissionVersion }
                    .thenBy { if (it.status == ConsentStatus.REVOKED) 1 else 0 },
            ) ?: return null
        if (latest.status != ConsentStatus.APPROVED) return null
        val req = latest.request
        val d = latest.decision ?: return null
        if (!req.wellFormed || d.verdict != ConsentVerdict.APPROVED || d.requestId != req.requestId ||
            d.childId != req.childId || d.guardianId !in req.guardianIds ||
            d.requestDigest != ConsentCanonical.requestDigestHex(req)
        ) {
            return null
        }
        return req
    }

    /** Approved records signed by [guardianId] (e.g. to offer "revoke everything this guardian approved"). */
    fun approvalsSignedBy(guardianId: String, records: List<ConsentRecord>): List<ConsentRecord> =
        records.filter { it.status == ConsentStatus.APPROVED && it.decision?.guardianId == guardianId }

    /**
     * Guardian side: what one record inside a [GuardianConsentSync] from the authenticated [childId] is worth. The
     * receiving [guardianId] must hold a VERIFIED MINOR link for [childId].
     *
     * Audit 9 (24): the child's phone wrote the message, the request in it and the list of guardians the request
     * names, so none of that says who decided. What counts is [trust], this phone's own knowledge of the child's
     * guardians:
     *
     * - [ConsentCheck.OK]: an `APPROVED` or `REJECTED` decision signed by this phone or by a guardian it knows, a
     *   `REVOKED` state with such a guardian's revocation of this permission, or the child's report that a request
     *   is void (`SUPERSEDED`, `EXPIRED`; review B-11: these only ever narrow, and the caller never lets them hide
     *   what this guardian approved).
     * - [ConsentCheck.UNKNOWN_GUARDIAN], [ConsentCheck.NO_GUARDIAN_KEY]: a well-formed decision that rests on the
     *   child's word ([ConsentCheck.unproven]). The caller keeps it apart as unverified.
     * - [ConsentCheck.UNPROVEN_REVOCATION]: `REVOKED` without a revocation this phone can check; worth no more
     *   than the child's report that the request is void.
     * - anything else: the message is refused. That includes a signature that a key of the named signer refutes.
     */
    fun verifyConsentSyncRecord(
        guardianId: String,
        childId: String,
        record: ConsentRecord,
        links: List<FamilyLink>,
        trust: CoGuardianTrust,
    ): ConsentCheck {
        if (links.none { it.parentId == guardianId && isGuardianLink(it, childId) }) {
            return ConsentCheck.NOT_A_GUARDIAN
        }
        val req = record.request
        if (req.schema != SCHEMA) return ConsentCheck.UNSUPPORTED_SCHEMA
        if (!req.wellFormed) return ConsentCheck.MALFORMED
        if (req.childId != childId) return ConsentCheck.ID_MISMATCH
        return when (record.status) {
            ConsentStatus.APPROVED, ConsentStatus.REJECTED -> {
                val dec = record.decision ?: return ConsentCheck.MALFORMED
                if (dec.schema != SCHEMA) return ConsentCheck.UNSUPPORTED_SCHEMA
                val expectedVerdict = if (record.status == ConsentStatus.APPROVED) ConsentVerdict.APPROVED else ConsentVerdict.REJECTED
                if (dec.verdict != expectedVerdict) return ConsentCheck.MALFORMED
                if (dec.childId != childId || dec.requestId != req.requestId) return ConsentCheck.ID_MISMATCH
                if (dec.guardianId !in req.guardianIds) return ConsentCheck.NOT_A_GUARDIAN
                if (dec.requestDigest != ConsentCanonical.requestDigestHex(req)) return ConsentCheck.DIGEST_MISMATCH
                signerCheck(trust, dec.guardianId, ConsentCanonical.decision(dec), dec.signatureHex)
            }
            ConsentStatus.REVOKED -> {
                val rev = record.revocation
                if (rev == null || rev.schema != SCHEMA || !trust.covers(rev, req)) return ConsentCheck.UNPROVEN_REVOCATION
                when (signerCheck(trust, rev.guardianId, ConsentCanonical.revocation(rev), rev.signatureHex)) {
                    ConsentCheck.OK -> ConsentCheck.OK
                    ConsentCheck.BAD_SIGNATURE -> ConsentCheck.BAD_SIGNATURE
                    else -> ConsentCheck.UNPROVEN_REVOCATION
                }
            }
            // Review B-11: the child also reports requests it withdrew, replaced or let expire, so that the
            // guardian's list shows what really happened. These states only ever narrow.
            ConsentStatus.SUPERSEDED, ConsentStatus.EXPIRED -> ConsentCheck.OK
            ConsentStatus.PENDING -> ConsentCheck.MALFORMED
        }
    }

    /** A signature in a consent sync: refuted by a key of the signer, made by a guardian this phone knows, or neither. */
    private fun signerCheck(trust: CoGuardianTrust, signerId: String, bytes: ByteArray, signatureHex: String): ConsentCheck {
        val known = trust.knows(signerId)
        return when (trust.signed(signerId, bytes, signatureHex)) {
            false -> ConsentCheck.BAD_SIGNATURE
            null -> if (known) ConsentCheck.NO_GUARDIAN_KEY else ConsentCheck.UNKNOWN_GUARDIAN
            true -> if (known) ConsentCheck.OK else ConsentCheck.UNKNOWN_GUARDIAN
        }
    }
}

/**
 * Review B-V01: releases up to 0.2.15 signed only the circle id, its name and one admin. Such an approval keeps
 * covering the circle as the child's device held it when the admin binding arrived (its name and admins then), and
 * only for that one approval: a later approval is taken literally.
 */
@Serializable
data class LegacyCircleApproval(
    val circleId: String,
    val requestId: String,
    val name: String,
    val admins: Set<String>,
)

/** How a circle change that a minor's guardian has not approved yet is split (review B-01). */
object CircleConsentPolicy {
    /**
     * [stored] with only the narrowing part of the newer authentic copy [head] applied: members and admins that
     * [head] no longer has are dropped, a handover that is no longer offered is cleared, and members [head] marks as
     * invited are marked. Everything that widens (a new admin, a new name, new members, a new handover) waits for
     * the guardian. The version and name of [stored] are kept.
     */
    @Suppress("ReturnCount")
    fun narrowed(stored: Group, head: Group): Group {
        if (stored.id != head.id || stored.dissolved) return stored
        if (head.dissolved) {
            return stored.copy(
                members = emptySet(), admins = emptySet(), pendingAdminHandover = null, dissolved = true, invited = emptySet(),
            )
        }
        val members = stored.members intersect head.members
        val admins = stored.effectiveAdmins intersect head.effectiveAdmins intersect members
        val kept = stored.copy(
            adminId = if (stored.adminId in admins) stored.adminId else admins.minOrNull().orEmpty(),
            members = members,
            admins = if (stored.admins.isEmpty() && stored.adminId in admins) stored.admins else admins,
            pendingAdminHandover = stored.pendingAdminHandover?.takeIf {
                it == head.pendingAdminHandover && it.initiatedBy in admins && it.targetMemberId in members
            },
            invited = head.invited intersect members - admins,
            // Review B-03: what the newer copy knows about removals and demotions is kept with the narrowed one.
            removals = CircleHistory.maxCounts(stored.removals, head.removals),
            demotions = CircleHistory.maxCounts(stored.demotions, head.demotions),
        )
        return CircleHistory.carry(kept, stored)
    }

    /**
     * [g] as it waits on the device of [self] while [self] is only invited, not a member yet. An invited child never
     * gets the admin role by an invitation or by a change of one (audit 2026-12: a stranger's circle would look like
     * the child's own one to the guardian), so the copy is kept without that role; everything else of [g] is kept,
     * above all what it takes away. `null` when nobody else who is a member administers [g]: then nobody invites any
     * more and the invitation is over (eighth audit, finding 1).
     */
    @Suppress("ReturnCount")
    fun asInvitation(g: Group, self: String): Group? {
        if (g.dissolved || self !in g.members) return null
        val admins = g.effectiveAdmins - self
        val inviting = admins.filter { it in g.members }
        if (inviting.isEmpty()) return null
        if (self !in g.effectiveAdmins && g.adminId != self) return g
        return g.copy(
            adminId = if (g.adminId == self) inviting.min() else g.adminId,
            admins = admins,
            pendingAdminHandover = g.pendingAdminHandover?.takeUnless { it.initiatedBy == self },
        )
    }

    /**
     * What a minor's device stores when its guardian approves the request made from [snapshot] while the newest
     * authentic copy [head] holds more than that approval covers (eighth audit, findings 1 and 2). It is the approved
     * copy without everything [head] took away since ([narrowed]), together with the members the device already
     * keeps in [stored] (the copy an earlier approval covered; `null` when the device is not a member yet) and
     * [head] still lists. So the answer to an older request neither brings back a member or an admin that was removed
     * while the guardian decided, nor drops a member that joined meanwhile under the approval before.
     *
     * The admins and the name are those of [snapshot] only: the new approval replaces the earlier one. The version
     * never goes back below the one of [stored].
     */
    fun approvedPart(snapshot: Group, stored: Group?, head: Group): Group {
        val approved = narrowed(snapshot, head)
        val kept = stored?.takeIf { it.id == snapshot.id && !it.dissolved }?.let { narrowed(it, head) }
        if (kept == null || kept.dissolved || approved.dissolved) return approved
        val members = approved.members + kept.members
        return approved.copy(
            members = members,
            invited = head.invited intersect members - approved.effectiveAdmins,
            version = maxOf(approved.version, kept.version),
            removals = CircleHistory.maxCounts(approved.removals, kept.removals),
            demotions = CircleHistory.maxCounts(approved.demotions, kept.demotions),
        )
    }
}
