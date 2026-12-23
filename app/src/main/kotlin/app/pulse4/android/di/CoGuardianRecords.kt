package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CoGuardianTrust
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentCheck
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.DecisionProof
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.GuardianSignerKey
import app.pulse4.sharing.HeldConsent
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Wire
import java.util.Base64
import kotlinx.serialization.Serializable

/**
 * Audit 9 (24): what a guardian's phone keeps next to its consent rows, so that it never has to take a child's word
 * for what another guardian did. Stored as one settings value
 * ([app.pulse4.android.data.AgeProfileManager.KEY_CO_GUARDIAN_EVIDENCE]); it moves with the identity.
 */
@Serializable
internal data class CoGuardianEvidence(
    /**
     * Identity -> public key (64 B, base64) of somebody a request of a child proposes, or proposed, as a guardian,
     * as the child's phone passed it on. Only a cache: an entry is used solely to check a signature of the identity
     * that derives from the key, and whether that identity is a guardian is decided elsewhere ([CoGuardianTrust]).
     */
    val keys: Map<String, String> = emptyMap(),
    /**
     * Request id -> the decision of another guardian as the child's phone reported it and this phone could not
     * verify. The request itself stays as it was; the claim is shown as a claim and never acted on.
     */
    val claims: Map<String, GuardianDecision> = emptyMap(),
    /**
     * Audit 10 (24): replaced identity -> marks of the signatures of that identity which this phone held when it
     * first dealt with a consent sync after the replacement ([CoGuardianRecords.sealRetired]). The replaced key
     * vouches for those and for nothing that turns up later.
     */
    val sealed: Map<String, List<String>> = emptyMap(),
)

/**
 * Audit 9 (24): the guardian's side of what a child's phone reports about the other guardians.
 *
 * The rule: a decision, a revocation or a release counts on this phone only when this phone itself or a guardian it
 * knows ([CoGuardianTrust]) signed it and the signature was checked. Anything else in a `guardian.consent.sync` is
 * the child's word. It is kept visibly apart ([DecisionProof.UNVERIFIED], [CoGuardianEvidence.claims]) and it
 * changes nothing this guardian decided or still has to decide:
 *
 * - the request a row holds is never replaced;
 * - a request that waits keeps waiting until a decision is verified (the claim is shown next to it);
 * - this guardian's own approval is never replaced by somebody else's decision, and a report that it no longer
 *   applies changes only the state of the row: the approval stays listed and can still be revoked;
 * - `REVOKED` is taken only with a known guardian's revocation; without one it is a report that the request is void;
 * - older versions are retired only by a verified approval of a newer one.
 *
 * A request this guardian has never seen is still stored with what the child's phone says about it, because a
 * guardian who joined later would otherwise see nothing of what was approved before. The same holds for a request
 * that stopped waiting here without this guardian's decision ([stopWaiting]): a permission that the child's phone
 * calls approved must not drop out of sight, and out of reach of a revocation, only because this phone cannot check
 * who approved it. How much such a row is worth is worked out whenever it is shown ([withProof]), from the keys
 * and contacts the phone has at that moment, so rows written by older versions are judged by the same rule.
 */
@Suppress("TooManyFunctions")
internal class CoGuardianRecords(
    private val c: GuardianConsentService,
    private val data: PulseDataAccess,
    private val sign: (ByteArray) -> ByteArray,
    private val retiredKey: (id: String) -> String?,
    private val currentIdentity: (id: String) -> String,
    /** Audit 10 (24): this phone saw [id] replaced by an in-person confirmation; its key is not to be trusted. */
    private val replacedWithoutStanding: (id: String) -> Boolean = { false },
) {
    private val json = Wire.json
    private val voidStates = setOf(ConsentStatus.SUPERSEDED, ConsentStatus.EXPIRED)

    /** Signature checks that were already made: the rows are read far more often than they change. */
    private val checked = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > MAX_CHECKED
    }

    // ------------------------------------------------------------------ what is kept

    fun evidence(): CoGuardianEvidence =
        c.age.coGuardianEvidenceRaw()?.takeIf { it.isNotBlank() }
            ?.let { runCatchingCancellable { json.decodeFromString(CoGuardianEvidence.serializer(), it) }.getOrNull() }
            ?: CoGuardianEvidence()

    private fun save(e: CoGuardianEvidence) {
        val bounded = CoGuardianEvidence(
            keys = e.keys.entries.toList().takeLast(MAX_KEYS).associate { it.key to it.value },
            // Counted for each child, so that one child's phone cannot push out what another child's phone claimed.
            claims = e.claims.entries.groupBy { it.value.childId }.values.flatMap { it.takeLast(MAX_CLAIMS_PER_CHILD) }.associate { it.key to it.value },
            // The oldest marks go first; an identity whose marks are gone vouches for nothing any more.
            sealed = e.sealed.entries.toList().takeLast(MAX_SEALED_IDS).associate { it.key to it.value.takeLast(MAX_SEALED_MARKS) },
        )
        c.age.setCoGuardianEvidenceRaw(json.encodeToString(CoGuardianEvidence.serializer(), bounded))
    }

    /**
     * Runs [work] so that what it stored here is taken back when [kept] says that it did not go through, or when it
     * threw. A refused message is rolled back with its transaction, rows and this settings value alike; but the
     * settings are also held in memory, and there the value would stay until the app starts again.
     */
    fun <T> allOrNothing(kept: (T) -> Boolean, work: () -> T): T {
        val before = c.age.coGuardianEvidenceRaw()
        var done = false
        try {
            return work().also { done = kept(it) }
        } finally {
            if (!done && c.age.coGuardianEvidenceRaw() != before) c.age.setCoGuardianEvidenceRaw(before.orEmpty())
        }
    }

    /** A row written again as it is: whoever watches the rows hears that something next to them changed. */
    private fun touch(requestId: String) {
        data.guardianConsents().get(requestId)?.let { data.guardianConsents().upsert(it) }
    }

    /**
     * Remembers the [offered] keys that belong to somebody a request of [childId] on this phone names as a new
     * guardian, with exactly that key. A contact's key is never taken from here, and neither is a key for anybody
     * else: the phone has no use for it.
     */
    fun takeKeys(childId: String, offered: Map<String, String>) {
        if (offered.isEmpty()) return
        val evidence = evidence()
        val current = currentIds()
        val child = current(childId)
        val additions = c.items(ConsentRole.GUARDIAN_IN).map { it.request }
            .filter { current(it.childId) == child && it.subject == ConsentSubject.GUARDIAN_ADD }
        val fresh = offered.entries.take(MAX_OFFERED).filter { (id, key) ->
            evidence.keys[id] != key && data.contacts().get(id) == null &&
                contactEd25519Key(ContactRow(id, "", key, "", 0L)) != null &&
                additions.any { it.subjectId == id && it.subjectKeyDigest == keyDigest(key) }
        }
        if (fresh.isEmpty()) return
        val kept = evidence.keys - fresh.map { it.key }.toSet() + fresh.associate { it.key to it.value }
        // Counted for each child: a phone that asks for one addition after another pushes out only keys it passed on.
        val ofThisChild = additions.mapTo(HashSet()) { it.subjectId }
        val pushedOut = kept.keys.filter { it in ofThisChild }.dropLast(MAX_KEYS_PER_CHILD).toSet()
        save(evidence.copy(keys = kept - pushedOut))
        // A key can turn what was the child's word into a checked decision: the rows are shown anew.
        touch(additions.first().requestId)
    }

    private fun keyDigest(keyB64: String): String? =
        runCatchingCancellable { ConsentCanonical.sha256Hex(Base64.getDecoder().decode(keyB64)) }.getOrNull()

    /** Child side: the key of [id] as this phone holds it, to send along with what [id] signed. */
    fun keyToPassOn(id: String): String? =
        (data.contacts().get(id)?.publicKeyB64 ?: retiredKey(id))?.takeIf { contactEd25519Key(ContactRow(id, "", it, "", 0L)) != null }

    // ------------------------------------------------------------------ who is known

    /** The id each identity has now, looked up once for one piece of work (the record of key changes is read each time). */
    private fun currentIds(): (String) -> String {
        val seen = HashMap<String, String>()
        return { id -> seen.getOrPut(id) { currentIdentity(id) } }
    }

    // ------------------------------------------------------------------ replaced keys

    /** A replaced identity: no contact any more, and a key that keeps its standing is on record. */
    private fun isRetired(id: String): Boolean = data.contacts().get(id) == null && retiredKey(id) != null

    private fun mark(signatureHex: String): String = ConsentCanonical.sha256Hex(signatureHex.toByteArray(Charsets.UTF_8)).take(SEAL_MARK_CHARS)

    /** The signatures of [id] in the rows this phone holds now. */
    private fun heldMarks(id: String, held: List<ConsentItem>): List<String> =
        held.mapNotNull { it.decision }.filter { it.guardianId == id }.map { mark(it.signatureHex) }.distinct()

    /**
     * Audit 10 (24): before anything of a consent sync is stored, the signatures that this phone holds of every
     * replaced identity among [signers] and among its rows are noted, once for each identity. Rows come to a
     * guardian's phone through a sync only, so what is held at the first sync after the replacement is what was
     * held at the replacement. From then on the replaced key vouches for these signatures alone
     * ([GuardianSignerKey.speaksFor]). Runs inside the receive transaction, like every write of this record.
     */
    fun sealRetired(signers: Collection<String>) {
        val evidence = evidence()
        val held = c.items(ConsentRole.GUARDIAN_IN)
        val ids = (signers + held.mapNotNull { it.decision?.guardianId }).toSet().filter { it !in evidence.sealed && isRetired(it) }
        if (ids.isEmpty()) return
        save(evidence.copy(sealed = evidence.sealed + ids.associateWith { heldMarks(it, held) }))
    }

    /**
     * What the replaced key of [id] may still vouch for: the signatures noted by [sealRetired], and before the first
     * sync after the replacement the ones in the rows held now (nothing was stored in between).
     */
    private fun vouchedFor(id: String): (String) -> Boolean {
        val marks by lazy { (evidence().sealed[id] ?: heldMarks(id, c.items(ConsentRole.GUARDIAN_IN))).toSet() }
        return { signatureHex -> mark(signatureHex) in marks }
    }

    /**
     * Audit 10 (10): the rows that say who is a guardian are the additions approved under this phone's supervision
     * as it is now, that is under one of its VERIFIED guardian links to the child. An addition approved while an
     * earlier link was in force says who was a guardian then: the supervision ended, and with it everybody's
     * standing in it. This phone's own approval of an addition counts only when it was signed since that link was
     * verified, so an approval from an earlier supervision that comes back as a "new" row adds nobody either.
     */
    private fun underCurrentSupervision(item: ConsentItem, links: Map<String, FamilyLink>, self: String, current: (String) -> String): Boolean {
        val link = links[item.linkId]
        val own = item.decision?.takeIf { current(it.guardianId) == self }
        return when {
            item.subject != ConsentSubject.GUARDIAN_ADD -> true
            link == null -> false
            else -> own == null || own.decidedAtMs >= (link.verifiedAtMs ?: Long.MAX_VALUE)
        }
    }

    /** What this phone knows about the guardians of [childId]; [held] are its rows when the caller has them at hand. */
    fun trust(
        self: String,
        childId: String,
        held: List<ConsentItem> = c.items(ConsentRole.GUARDIAN_IN),
        book: Map<String, String> = evidence().keys,
        current: (String) -> String = currentIds(),
    ): CoGuardianTrust {
        val keys = HashMap<String, GuardianSignerKey?>()
        val child = current(childId)
        val links = c.links()
            .filter { it.parentId == self && current(it.childId) == child && GuardianConsentPolicy.isGuardianLink(it, it.childId) }
            .associateBy { it.id }
        return CoGuardianTrust(
            selfId = self,
            childId = childId,
            held = held.filter { it.role == ConsentRole.GUARDIAN_IN && current(it.request.childId) == child }
                .filter { underCurrentSupervision(it, links, self, current) }
                .map { HeldConsent(it.request, it.status, it.decision) },
            keys = { id -> if (id in keys) keys[id] else signerKey(id, book, current).also { keys[id] = it } },
            // Ed25519 signatures are deterministic: what this phone signed is recognised by signing it again.
            signedByThisPhone = { bytes, sig ->
                remembered("self:$self", bytes, sig) { runCatchingCancellable { bytesToHex(sign(bytes)) == sig }.getOrDefault(false) }
            },
            currentId = current,
        )
    }

    /**
     * The key of [id]: a contact's, the one a replaced identity had, or one the child's phone passed on. Each is used
     * only when the id derives from it. Whether the user paired with the identity is said of the contact it is now:
     * a row in the contacts is there because the user of this phone paired with it, never because a child's phone
     * passed a key on.
     */
    private fun signerKey(id: String, book: Map<String, String>, current: (String) -> String): GuardianSignerKey? {
        val contact = data.contacts().get(id)
        val retired = if (contact == null) retiredKey(id) else null
        val ed = contactEd25519Key(keyHolder(id, contact, retired, book)) ?: return null
        val person = contact ?: current(id).takeIf { it != id }?.let { data.contacts().get(it) }
        return GuardianSignerKey(
            verify = { bytes, sig ->
                remembered(id, bytes, sig) { hexToBytesOrNull(sig)?.let { E2eeCrypto.verifyDetached(ed, bytes, it) } ?: false }
            },
            pairedInPerson = person != null && person.verifiedAtMs > 0,
            // A replaced key vouches only for what this phone held when the identity was replaced.
            speaksFor = if (retired != null) vouchedFor(id) else { _ -> true },
        )
    }

    /**
     * Whose key answers for [id]: the contact's, else the one a replaced identity had, else one the child's phone
     * passed on. Audit 10 (24): an identity that this phone saw replaced in person has no key here at all, not even
     * a passed-on one: its place was taken because its key can no longer be trusted.
     */
    private fun keyHolder(id: String, contact: ContactRow?, retired: String?, book: Map<String, String>): ContactRow? = when {
        contact != null -> contact
        retired != null -> ContactRow(id, "", retired, "", 0L)
        replacedWithoutStanding(id) -> null
        else -> book[id]?.let { ContactRow(id, "", it, "", 0L) }
    }

    private fun remembered(signer: String, bytes: ByteArray, signatureHex: String, check: () -> Boolean): Boolean {
        val key = "$signer:$signatureHex:${ConsentCanonical.sha256Hex(bytes)}"
        synchronized(checked) { checked[key] }?.let { return it }
        return check().also { synchronized(checked) { checked[key] = it } }
    }

    // ------------------------------------------------------------------ what is shown

    /**
     * The guardian's rows with how each stored decision is known ([ConsentItem.proof]) and with what the child's
     * phone claims on top ([ConsentItem.unverifiedClaim]). Rows of the other role pass through unchanged.
     */
    fun withProof(self: String, items: List<ConsentItem>): List<ConsentItem> {
        if (items.none { it.role == ConsentRole.GUARDIAN_IN }) return items
        // Who is known is worked out from everything this phone holds, whatever part of it the caller shows.
        val held by lazy { c.items(ConsentRole.GUARDIAN_IN) }
        val evidence = evidence()
        val current = currentIds()
        val trusts = HashMap<String, CoGuardianTrust>()
        return items.map { item ->
            val claim = evidence.claims[item.requestId]
            // A request that nobody decided and nothing is claimed about needs no judging.
            if (item.role != ConsentRole.GUARDIAN_IN || (item.decision == null && claim == null)) return@map item
            val trust = trusts.getOrPut(item.request.childId) { trust(self, item.request.childId, held, evidence.keys, current) }
            item.copy(
                proof = item.decision?.let { trust.proofOf(item.request, it) },
                unverifiedClaim = claim?.takeIf { claimMatters(item, it, trust) },
            )
        }
    }

    /**
     * A claim is worth showing while the request waits, or when this guardian refused it and the child's phone says
     * that somebody else approved it. Next to this guardian's own approval, or to a verified decision, it says nothing.
     */
    private fun claimMatters(row: ConsentItem, claim: GuardianDecision, trust: CoGuardianTrust): Boolean {
        if (row.status == ConsentStatus.PENDING) return true
        val own = row.decision?.let { trust.proofOf(row.request, it) == DecisionProof.OWN } == true
        return own && row.status == ConsentStatus.REJECTED && claim.verdict == ConsentVerdict.APPROVED
    }

    // ------------------------------------------------------------------ what a sync changes

    /** Where a record came from: the guardian's link to the child, the names the message carried, and the time. */
    class Source(val linkId: String, val names: Map<String, String>, val nowMs: Long)

    /**
     * One record of a consent sync, after the policy said what it is worth ([check] is OK or
     * [ConsentCheck.unproven]). Returns whether anything was stored.
     */
    fun apply(record: ConsentRecord, check: ConsentCheck, trust: CoGuardianTrust, from: Source): Boolean {
        val existing = c.item(record.request.requestId)
        return when {
            existing == null -> storeUnseen(record, check, from)
            // Audit 2026-12: a child may only sync its own rows; never overwrite another child's (or an own) row.
            existing.role != ConsentRole.GUARDIAN_IN || existing.request.childId != record.request.childId -> false
            else -> update(existing, record, check, trust, from)
        }
    }

    /** The child's phone says that a request is void: by `SUPERSEDED` or `EXPIRED`, or by `REVOKED` that nothing proves. */
    private fun reportsVoid(record: ConsentRecord, check: ConsentCheck): Boolean =
        record.status in voidStates || (record.status == ConsentStatus.REVOKED && !check.ok)

    /**
     * A request this guardian has never seen. A guardian who joined later learns this way what was approved before
     * (audit H-4), so the row is stored with what the child's phone says; whether that is more than the child's word
     * is worked out when the row is shown. Review B-11: a void state of an unknown request says nothing.
     */
    private fun storeUnseen(record: ConsentRecord, check: ConsentCheck, from: Source): Boolean {
        val req = record.request
        val decision = record.decision
        if (decision == null || (record.status != ConsentStatus.APPROVED && record.status != ConsentStatus.REJECTED)) return false
        c.putRow(
            req = req.copy(displayNames = c.mergeDisplayNames(req.displayNames, from.names)),
            role = ConsentRole.GUARDIAN_IN, status = record.status, nowMs = req.issuedAtMs, peerId = req.childId, linkId = from.linkId,
            decision = decision, decidedAtMs = decision.decidedAtMs,
        )
        if (check.ok && record.status == ConsentStatus.APPROVED) retireOlderVersions(req)
        return true
    }

    private fun update(existing: ConsentItem, record: ConsentRecord, check: ConsentCheck, trust: CoGuardianTrust, from: Source): Boolean {
        // The request this phone was asked about is never replaced: a record about other content under the same id
        // is not about this row. And a revoked consent never comes back.
        val sameRequest = ConsentCanonical.requestDigestHex(existing.request) == ConsentCanonical.requestDigestHex(record.request)
        if (!sameRequest || existing.status == ConsentStatus.REVOKED) return false
        rememberNames(existing, c.mergeDisplayNames(record.request.displayNames, from.names))
        val decision = record.decision
        return when {
            reportsVoid(record, check) ->
                reportVoid(existing, if (record.status == ConsentStatus.EXPIRED) ConsentStatus.EXPIRED else ConsentStatus.SUPERSEDED, from.nowMs)
            record.status == ConsentStatus.REVOKED -> {
                c.setStatus(existing.requestId, ConsentStatus.REVOKED, decidedAtMs = record.revocation?.revokedAtMs ?: from.nowMs)
                true
            }
            decision == null -> false
            check.ok -> decided(existing, record.status, decision, trust)
            else -> claimed(existing, record.status, decision, trust)
        }
    }

    /**
     * Review B-11: the child's phone says that a request no longer applies. That only ever narrows, so it is taken:
     * a waiting request can no longer be decided. A decision stored with the row stays where it is, so that an
     * approval of this guardian is still listed and can still be revoked (audit 9, finding 24).
     */
    private fun reportVoid(existing: ConsentItem, status: ConsentStatus, nowMs: Long): Boolean {
        if (existing.status in voidStates) return false
        c.setStatus(existing.requestId, status, decidedAtMs = existing.decidedAtMs ?: nowMs)
        return true
    }

    /** A decision that this phone or a guardian it knows signed, about a request this phone holds. */
    private fun decided(existing: ConsentItem, status: ConsentStatus, decision: GuardianDecision, trust: CoGuardianTrust): Boolean {
        val held = existing.decision
        val nothingNew = held == decision && existing.status == status
        // This guardian's own approval is never replaced, and of two checked decisions the approval stays: it is
        // the one that lets data flow and the one a guardian may want to revoke.
        val heldChecked = held != null && held != decision && trust.proofOf(existing.request, held) != DecisionProof.UNVERIFIED
        val heldStays = heldChecked && (held?.verdict == ConsentVerdict.APPROVED || status != ConsentStatus.APPROVED)
        if (nothingNew || heldStays) return false
        c.setStatus(existing.requestId, status, decision, decision.decidedAtMs)
        if (status == ConsentStatus.APPROVED) retireOlderVersions(existing.request)
        dropClaim(existing.requestId)
        return true
    }

    /**
     * A decision that only the child's phone vouches for. While this guardian is still asked, or holds a decision
     * this phone can check, the row stays as it is and the claim is kept next to it. A row that no longer waits and
     * holds nothing this phone can check (the request expired here, a newer one took its place, or the row was the
     * child's word from the start) says what the child's phone says now: as an unverified report.
     */
    private fun claimed(existing: ConsentItem, status: ConsentStatus, decision: GuardianDecision, trust: CoGuardianTrust): Boolean {
        val held = existing.decision
        val heldChecked = held != null && trust.proofOf(existing.request, held) != DecisionProof.UNVERIFIED
        return when {
            existing.status != ConsentStatus.PENDING && !heldChecked -> reported(existing, status, decision)
            claimMatters(existing, decision, trust) -> keepClaim(existing.requestId, decision)
            else -> false
        }
    }

    /** The row takes what the child's phone reports; whoever shows it finds it [DecisionProof.UNVERIFIED]. */
    private fun reported(existing: ConsentItem, status: ConsentStatus, decision: GuardianDecision): Boolean {
        if (existing.decision == decision && existing.status == status) return false
        c.setStatus(existing.requestId, status, decision, decision.decidedAtMs)
        return true
    }

    private fun keepClaim(requestId: String, decision: GuardianDecision): Boolean {
        val evidence = evidence()
        if (evidence.claims[requestId] == decision) return false
        save(evidence.copy(claims = evidence.claims - requestId + (requestId to decision)))
        touch(requestId)
        return true
    }

    /**
     * A request stops waiting on this phone without this guardian's decision: it expired, or a newer request for the
     * same thing took its place. When the child's phone said that another guardian approved it, the permission may
     * well be in force, so the row takes that claim as what became of the request. It stays the word of the child's
     * phone ([DecisionProof.UNVERIFIED] until this phone can check it), it stays listed, and it can be revoked.
     * Without such a claim the row takes [otherwise].
     */
    fun stopWaiting(row: ConsentItem, otherwise: ConsentStatus) {
        val claim = if (row.role == ConsentRole.GUARDIAN_IN && row.status == ConsentStatus.PENDING) evidence().claims[row.requestId] else null
        if (claim?.verdict == ConsentVerdict.APPROVED && CoGuardianTrust.decides(row.request, claim)) {
            c.setStatus(row.requestId, ConsentStatus.APPROVED, claim, claim.decidedAtMs)
        } else {
            c.setStatus(row.requestId, otherwise)
        }
        if (claim != null) dropClaim(row.requestId)
    }

    /** Is anything kept that a later key or pairing could prove? Cheap enough to ask before opening a transaction. */
    fun hasClaims(): Boolean = evidence().claims.isNotEmpty()

    private fun dropClaim(requestId: String) {
        val evidence = evidence()
        if (requestId in evidence.claims) save(evidence.copy(claims = evidence.claims - requestId))
    }

    private fun rememberNames(existing: ConsentItem, offered: Map<String, String>) {
        val merged = c.mergeDisplayNames(existing.request.displayNames, offered)
        if (merged == existing.request.displayNames) return
        val row = data.guardianConsents().get(existing.requestId) ?: return
        data.guardianConsents().upsert(
            row.copy(requestJson = json.encodeToString(GuardianConsentRequest.serializer(), existing.request.copy(displayNames = merged))),
        )
    }

    /** A verified approval of a newer version retires what waited or applied before it for the same permission. */
    private fun retireOlderVersions(req: GuardianConsentRequest) {
        c.items(ConsentRole.GUARDIAN_IN)
            .filter {
                it.requestId != req.requestId && it.request.childId == req.childId && it.subject == req.subject &&
                    it.subjectId == req.subjectId && it.permissionVersion < req.permissionVersion &&
                    (it.status == ConsentStatus.PENDING || it.status == ConsentStatus.APPROVED)
            }
            .forEach { c.setStatus(it.requestId, ConsentStatus.SUPERSEDED) }
    }

    /**
     * Claims that this phone can check by now (a key arrived, the two guardians paired) become what they claimed;
     * claims about rows that no longer wait are dropped. Returns whether a row changed.
     */
    fun settleClaims(self: String): Boolean {
        val before = evidence().claims
        if (before.isEmpty()) return false
        val rows = c.items(ConsentRole.GUARDIAN_IN)
        val current = currentIds()
        val trusts = HashMap<String, CoGuardianTrust>()
        var changed = false
        val keep = LinkedHashMap<String, GuardianDecision>()
        for ((requestId, claim) in before) {
            val row = rows.firstOrNull { it.requestId == requestId } ?: continue
            val trust = trusts.getOrPut(row.request.childId) { trust(self, row.request.childId, rows, current = current) }
            when {
                trust.proofOf(row.request, claim) == DecisionProof.VERIFIED -> {
                    val status = if (claim.verdict == ConsentVerdict.APPROVED) ConsentStatus.APPROVED else ConsentStatus.REJECTED
                    if (row.status != ConsentStatus.REVOKED && decided(row, status, claim, trust)) changed = true
                }
                claimMatters(row, claim, trust) -> keep[requestId] = claim
            }
        }
        val after = evidence()
        val left = after.claims.filterKeys { it in keep }
        if (left != after.claims) save(after.copy(claims = left))
        return changed
    }

    companion object {
        const val MAX_KEYS = 64
        const val MAX_KEYS_PER_CHILD = 16
        const val MAX_CLAIMS_PER_CHILD = 64
        const val MAX_OFFERED = 16
        private const val MAX_CHECKED = 1024
        private const val MAX_SEALED_IDS = 32
        private const val MAX_SEALED_MARKS = 512
        private const val SEAL_MARK_CHARS = 24
    }
}
