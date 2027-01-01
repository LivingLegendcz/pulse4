package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.data.AgeProfileManager
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.GuardianConsentRow
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.domain.tr
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentCheck
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkPolicy
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sharing.GuardianAgeRelease
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianConsentSync
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.GuardianRevocation
import app.pulse4.sharing.LegacyCircleApproval
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.RevocationReason
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SignatureVerifierResolver
import app.pulse4.sharing.terms
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import java.security.SecureRandom
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

internal fun hexToBytesOrNull(hex: String): ByteArray? {
    if (hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** The Ed25519 half of a contact's 64-byte public key (X25519 || Ed25519), only when it derives to the contact id. */
internal fun contactEd25519Key(contact: ContactRow?): ByteArray? {
    contact ?: return null
    val pub = runCatchingCancellable { Base64.getDecoder().decode(contact.publicKeyB64) }.getOrNull() ?: return null
    if (pub.size != 64) return null
    if (ServiceMigrations.deriveDeliveryHashes(contact.publicKeyB64).first != contact.identity) return null
    return pub.copyOfRange(32, 64)
}

/** Resolver that returns a verifier only for contacts whose stored key derives to the claimed identity id. */
internal fun contactVerifierResolver(lookup: (String) -> ContactRow?): SignatureVerifierResolver = { id ->
    contactEd25519Key(lookup(id))?.let { ed ->
        { bytes: ByteArray, sigHex: String ->
            hexToBytesOrNull(sigHex)?.let { E2eeCrypto.verifyDetached(ed, bytes, it) } ?: false
        }
    }
}

/**
 * Engine behind the guardian-consent features of [ShareService]: persistence in `guardian_consent`, verification
 * of every inbound decision / revocation / release, signed outbound messages and the effectiveness rule used at
 * send time. Handler paths pass the receiving identity explicitly (`self`); API paths use [selfIdProvider].
 */
internal class GuardianConsentService(
    private val data: PulseDataAccess,
    val age: AgeProfileManager,
    private val outbox: OutboxManager,
    private val selfIdProvider: () -> String,
    private val sign: (ByteArray) -> ByteArray,
    private val revokeGrantHook: (grantId: String, nowMs: Long, reason: RevocationReason) -> Unit,
    private val broadcastMembership: (group: Group, nowMs: Long, extraRecipients: Set<String>, self: String) -> Unit,
    /** Audit 2026-12 (4): the cleanup after a stored circle is replaced (queue to and grants of removed members). */
    private val onGroupReplaced: (previous: Group?, updated: Group, nowMs: Long) -> Unit = { _, _, _ -> },
    /** Review B-01: runs a circle change of this device once its guardian approved it. */
    applyOwnCircleChange: (change: OwnCircleChange, nowMs: Long) -> Unit = { _, _ -> },
    /**
     * Review B-V05 + audit 2026-12 (8): a VERIFIED link in which this device is the parent ended and no other
     * verified link to the same child remains; what hangs on it (the child's Withings binding) is cleaned up.
     */
    private val onChildLinkEnded: (childId: String) -> Unit = {},
    /**
     * Review I-01 / B-05: the public key an id had before it was replaced ([app.pulse4.android.data.IdentityAliasStore]).
     * What that key signed while it was in use stays verifiable after its contact row moved to the new id.
     */
    private val retiredKey: (id: String) -> String? = { null },
    /**
     * Audit 9 (24): the id a person is known under now, from this phone's record of verified key changes
     * ([app.pulse4.android.data.IdentityAliasStore]). A guardian that changed its key stays the same guardian.
     */
    currentIdentity: (id: String) -> String = { it },
    /** Audit 10 (24): this phone saw [id] replaced by an in-person confirmation (its key is lost or in other hands). */
    replacedWithoutStanding: (id: String) -> Boolean = { false },
    /**
     * Review B-05: [parentId] is the new identity of a guardian that a waiting guardian succession replaces. Its
     * accepted link waits even at the guardian cap: the replaced guardian's slot becomes free at the end.
     */
    private val waitingSuccessor: (parentId: String) -> Boolean = { false },
    /** Audit 2026-12 (7): an approval replaced an active grant in place; its queued data may need withdrawing. */
    private val onGrantReplaced: (grantId: String, contentChanged: Boolean) -> Unit = { _, _ -> },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val newNonce: () -> String = { ByteArray(16).also { SecureRandom().nextBytes(it) }.let(::bytesToHex) },
    /** Sixth audit (2): the signed admin histories of the circles; `null` = this device keeps none. */
    circleCharters: CircleCharterBook? = null,
) {
    private val json = Wire.json
    private val activeOutbox = setOf(
        DeliveryState.QUEUED.name, DeliveryState.HANDED_TO_TRANSPORT.name,
        DeliveryState.STORED_IN_PROPAGATION.name, DeliveryState.ACKED.name,
    )

    /** A message that is still on its way: queued, handed over or stored for pick-up, not confirmed yet. */
    private val underWayOutbox = activeOutbox - DeliveryState.ACKED.name
    private val approvalCacheLock = Any()

    /** The guardian's phone answered with a refusal (not a local cancel: that one is re-sent at once, as before). */
    private val refusedOutbox = setOf(DeliveryState.EXPIRED_NEEDS_SNAPSHOT.name)

    /** States in which a request can no longer be decided. */
    private val voidStates = setOf(ConsentStatus.SUPERSEDED, ConsentStatus.EXPIRED, ConsentStatus.REVOKED)
    private val approvalCache = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 512
    }

    val verifierFor: SignatureVerifierResolver = contactVerifierResolver(::signerKey)

    /**
     * Audit 10 (24): the keys for what arrives now (a decision, a revocation, a release). A replaced key verifies
     * what this phone stored while the key was in use ([verifierFor], for the stored approvals); it never signs
     * anything new, so a message that comes in is checked with the keys of the contacts as they are today.
     */
    private val arrivingVerifierFor: SignatureVerifierResolver = contactVerifierResolver { id -> data.contacts().get(id) }

    /**
     * The contact row of a signer, or the key of a retired id (review I-01: never instead of a live contact).
     * Audit 10 (24): [retiredKey] answers only for a replacement that keeps the old key's standing; an identity
     * replaced by an in-person confirmation has no key here.
     */
    private fun signerKey(id: String): ContactRow? =
        data.contacts().get(id) ?: retiredKey(id)?.let { ContactRow(id, "", it, "", 0L) }

    /** Everything that stores, parks or sends a circle on this device. */
    val circles = CircleConsentGate(this, data, CircleHooks(onGroupReplaced, broadcastMembership, applyOwnCircleChange), circleCharters)

    /** What an age release changes on both sides besides the age itself (review B-02). */
    val ageRelease = AgeReleaseEffects(this)

    /** Audit 9 (24): what this phone, as a guardian, believes of what a child's phone reports about other guardians. */
    val coGuardians = CoGuardianRecords(this, data, sign, retiredKey, currentIdentity, replacedWithoutStanding)

    // ------------------------------------------------------------------ loading

    /**
     * Audit 2026-12 (3): the verification time of [link]. The founding guardian is the earliest verified link, so a
     * later link must never sort before an existing one, even when the device clock was set back: the stamp is at
     * least one past every other verified guardian link of the same child.
     */
    private fun verifiedStamp(link: FamilyLink, nowMs: Long): Long {
        val latest = links()
            .filter { it.id != link.id && GuardianConsentPolicy.isGuardianLink(it, link.childId) }
            .mapNotNull { it.verifiedAtMs }
            .maxOrNull()
        return if (latest != null && nowMs <= latest) latest + 1 else nowMs
    }

    fun links(): List<FamilyLink> =
        data.familyLinks().allNow().mapNotNull { runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), it.json) }.getOrNull() }

    private fun GuardianConsentRow.toItem(): ConsentItem? = runCatchingCancellable {
        ConsentItem(
            requestId = requestId,
            role = ConsentRole.valueOf(role),
            subject = ConsentSubject.valueOf(subject),
            subjectId = subjectId,
            permissionVersion = permissionVersion,
            status = ConsentStatus.valueOf(status),
            request = json.decodeFromString(GuardianConsentRequest.serializer(), requestJson),
            proposedGrant = proposedGrantJson?.let { json.decodeFromString(ShareGrant.serializer(), it) },
            decision = decisionJson?.let { json.decodeFromString(GuardianDecision.serializer(), it) },
            linkId = linkId,
            peerId = peerId,
            createdAtMs = createdAtMs,
            expiresAtMs = expiresAtMs,
            decidedAtMs = decidedAtMs,
        )
    }.getOrNull()

    fun decode(row: GuardianConsentRow): ConsentItem? = row.toItem()

    fun items(role: ConsentRole): List<ConsentItem> =
        data.guardianConsents().byRole(role.name).mapNotNull { it.toItem() }

    fun allItems(): List<ConsentItem> = data.guardianConsents().allNow().mapNotNull { it.toItem() }

    fun item(requestId: String): ConsentItem? = data.guardianConsents().get(requestId)?.toItem()

    /**
     * Audit 9 (24): [items] as a guardian's screen needs them, with how each stored decision of the guardian rows is
     * known ([ConsentItem.proof]) and what the child's phone only claims ([ConsentItem.unverifiedClaim]).
     */
    fun withCoGuardianProof(items: List<ConsentItem>): List<ConsentItem> =
        if (items.none { it.role == ConsentRole.GUARDIAN_IN }) items else coGuardians.withProof(selfIdProvider(), items)

    private fun ConsentItem.record() = ConsentRecord(request, status, decision)

    /**
     * The child's own records with every APPROVED one cryptographically re-verified (signature, digest, signer key
     * bound to its id); an APPROVED row that fails (tampered DB, replaced key) is dropped, i.e. never effective.
     * The result of each verification is cached per (row content, signer key) and re-done when either changes.
     */
    fun verifiedChildRecords(self: String): List<ConsentRecord> {
        // Audit 10 (12): an approved addition asked for a link that ended since approves nothing any more.
        val ended by lazy { links().filter { it.status == FamilyLinkStatus.REVOKED || it.status == FamilyLinkStatus.REJECTED }.mapTo(HashSet()) { it.id } }
        return items(ConsentRole.CHILD_OUT).mapNotNull { item ->
            val rec = item.record()
            if (rec.status != ConsentStatus.APPROVED) return@mapNotNull rec
            if (item.subject == ConsentSubject.GUARDIAN_ADD && item.linkId != null && item.linkId in ended) return@mapNotNull null
            val signer = rec.decision?.guardianId
            val keyFp = signer?.let { signerKey(it)?.publicKeyB64 }.orEmpty()
            // SHA-256 klíč + omezená LRU cache místo 32-bit hashCode() (Audit M-10).
            val cacheKey = ConsentCanonical.sha256Hex(
                buildString {
                    append(item.requestId); append('|')
                    append(json.encodeToString(GuardianConsentRequest.serializer(), item.request)); append('|')
                    append(item.decision?.let { json.encodeToString(GuardianDecision.serializer(), it) }.orEmpty()); append('|')
                    append(keyFp); append('|')
                    append(self)
                }.toByteArray(Charsets.UTF_8),
            )
            val cached = synchronized(approvalCacheLock) { approvalCache[cacheKey] }
            val ok = cached ?: GuardianConsentPolicy.verifyStoredApproval(self, rec, verifierFor).ok.also { result ->
                synchronized(approvalCacheLock) { approvalCache[cacheKey] = result }
            }
            if (ok) rec else null
        }
    }

    private fun newestFirst(items: List<ConsentItem>) =
        items.sortedWith(compareByDescending<ConsentItem> { it.permissionVersion }.thenByDescending { it.createdAtMs })

    // ------------------------------------------------------------------ effectiveness

    fun ageState(): AgeState = age.state

    fun verifiedGuardianIds(self: String): Set<String> =
        GuardianConsentPolicy.verifiedGuardians(self, links(), verifiedChildRecords(self))

    /**
     * With [group] (an incoming update of the circle), the approval must also cover that group's name and every
     * one of its admins; otherwise the update needs a new guardian approval (audit 2026-12).
     */
    fun isMembershipAllowed(self: String, circleId: String, nowMs: Long, group: Group? = null): Boolean {
        val state = age.state
        if (state == AgeState.ADULT) return true
        if (state == AgeState.UNKNOWN && circleId in age.grandfatheredCircleIds()) return true
        return GuardianConsentPolicy.isMembershipAllowed(
            self, circleId, state, links(), verifiedChildRecords(self), nowMs, group, group?.let { legacyBinding(self, circleId) },
        )
    }

    /**
     * Review B-V01: approvals signed by 0.2.15 or older name one admin only, while those releases stored any later
     * admin change. The first time this build looks at a circle approval it records, once, the name and admins of
     * every approved circle whose stored copy the approval does not cover literally. Such an approval keeps covering
     * that copy; anything newer needs a new approval, which is then taken literally.
     */
    internal fun legacyBinding(self: String, circleId: String): LegacyCircleApproval? {
        val recorded = age.legacyCircleBindings() ?: recordLegacyBindings(self)
        return recorded.firstOrNull { it.circleId == circleId }
    }

    private fun recordLegacyBindings(self: String): List<LegacyCircleApproval> {
        val records = verifiedChildRecords(self)
        val bindings = data.grants().groupsNow()
            .mapNotNull { runCatchingCancellable { json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }
            .filter { self in it.members && !it.dissolved }
            .mapNotNull { g ->
                GuardianConsentPolicy.approvedCircleRequest(self, g.id, records)
                    ?.takeIf { !GuardianConsentPolicy.coversCircle(it, g) }
                    ?.let { LegacyCircleApproval(g.id, it.requestId, g.name, g.effectiveAdmins) }
            }
        age.setLegacyCircleBindings(bindings)
        return bindings
    }

    /** All stored CHILD_OUT records, verified or not; used only for decisions that narrow access. */
    private fun rawChildRecords(): List<ConsentRecord> = items(ConsentRole.CHILD_OUT).map { it.record() }

    /** Own, active grants that may flow right now (age rule + signature-verified guardian approvals + circle approval). */
    fun effectiveGrants(all: List<ShareGrant>, self: String, nowMs: Long): List<ShareGrant> {
        val own = all.filter { it.active && it.ownerId == self }
        val state = age.state
        if (state == AgeState.ADULT) return own
        val links = links()
        val records = verifiedChildRecords(self)
        val gf = age.grandfatheredGrantIds()
        val gfCircles = age.grandfatheredCircleIds()
        // Review B-01: the approval must cover the circle as it is stored (its name and every admin), the same rule
        // as on the receive path. The stored copy of a minor never holds more than the guardian approved.
        val circleOk = HashMap<String, Boolean>()
        return own.filter { g ->
            val circleId = g.groupId
            GuardianConsentPolicy.isEffective(g, state, links, records, gf, nowMs) &&
                (
                    circleId == null ||
                        (state == AgeState.UNKNOWN && circleId in gfCircles) ||
                        circleOk.getOrPut(circleId) {
                            val stored = circles.stored(circleId)
                            stored != null && GuardianConsentPolicy.isMembershipAllowed(
                                self, circleId, state, links, records, nowMs, stored, legacyBinding(self, circleId),
                            )
                        }
                    )
        }
    }

    fun canActivate(self: String, grant: ShareGrant, nowMs: Long): Boolean {
        val state = age.state
        if (state == AgeState.ADULT) return grant.active && grant.ownerId == self
        return FamilyLinkPolicy.canActivateGrant(
            self, state, grant, links(), verifiedChildRecords(self), age.grandfatheredGrantIds(), nowMs,
        )
    }

    /** May membership messages about [group] leave this device? (A child that is not an approved member sends none.) */
    fun mayBroadcastGroup(self: String, group: Group, nowMs: Long): Boolean {
        if (age.state == AgeState.ADULT) return true
        if (group.dissolved || self !in group.members) return true
        // Review B-01: only a copy the approval covers, and not while a newer copy waits for the guardian (an edit
        // built on the older stored copy would undo what the other admins did meanwhile).
        return circles.head(group.id) == null && isMembershipAllowed(self, group.id, nowMs, group)
    }

    fun onboardingState(self: String): OnboardingState = when (val s = age.state) {
        AgeState.UNKNOWN -> OnboardingState.UNKNOWN
        AgeState.ADULT -> OnboardingState.ADULT
        AgeState.MINOR ->
            if (FamilyLinkPolicy.isOnboardingComplete(s, self, links(), verifiedChildRecords(self))) {
                OnboardingState.MINOR_READY
            } else {
                OnboardingState.MINOR_WAITING_FOR_GUARDIAN
            }
    }

    fun grantStates(grants: List<ShareGrant>, self: String, nowMs: Long): Map<String, ConsentUiState> {
        val own = grants.filter { it.active && it.ownerId == self }
        val state = age.state
        if (state == AgeState.ADULT) return own.associate { it.id to ConsentUiState.NOT_REQUIRED }
        val effective = effectiveGrants(own, self, nowMs).map { it.id }.toSet()
        val gf = age.grandfatheredGrantIds()
        val bySubject = items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.SHARE_GRANT }.groupBy { it.subjectId }
        return own.associate { g ->
            g.id to when {
                g.id in effective -> if (state == AgeState.UNKNOWN && g.id in gf) ConsentUiState.GRANDFATHERED else ConsentUiState.APPROVED
                else -> uiStateOf(bySubject[g.id].orEmpty(), nowMs)
            }
        }
    }

    fun circleStates(circleIds: Collection<String>, self: String, nowMs: Long): Map<String, ConsentUiState> {
        val state = age.state
        if (state == AgeState.ADULT) return circleIds.associateWith { ConsentUiState.NOT_REQUIRED }
        val bySubject = items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.CIRCLE_MEMBERSHIP }.groupBy { it.subjectId }
        return circleIds.associateWith { id ->
            // Review B-01: "approved" only when the stored copy is covered and nothing newer waits for the guardian.
            // A circle with a parked change falls to the state of its newest request, i.e. "needs approval" until
            // the child asks, so the request button is offered.
            val stored = circles.stored(id)
            val settled = stored != null && self in stored.members && !stored.dissolved && circles.head(id) == null
            when {
                state == AgeState.UNKNOWN && id in age.grandfatheredCircleIds() -> ConsentUiState.GRANDFATHERED
                settled && isMembershipAllowed(self, id, nowMs, stored) -> ConsentUiState.APPROVED
                else -> uiStateOf(bySubject[id].orEmpty(), nowMs)
            }
        }
    }

    private fun uiStateOf(rows: List<ConsentItem>, nowMs: Long): ConsentUiState {
        val latest = newestFirst(rows).firstOrNull() ?: return ConsentUiState.NEEDS_APPROVAL
        return when (latest.status) {
            ConsentStatus.PENDING -> if (nowMs > latest.expiresAtMs) ConsentUiState.EXPIRED else ConsentUiState.WAITING
            ConsentStatus.REJECTED -> ConsentUiState.REJECTED
            ConsentStatus.EXPIRED -> ConsentUiState.EXPIRED
            ConsentStatus.REVOKED -> ConsentUiState.REVOKED
            ConsentStatus.APPROVED, ConsentStatus.SUPERSEDED -> ConsentUiState.NEEDS_APPROVAL
        }
    }

    // ------------------------------------------------------------------ persistence helpers

    internal fun putRow(
        req: GuardianConsentRequest,
        role: ConsentRole,
        status: ConsentStatus,
        nowMs: Long,
        peerId: String,
        linkId: String? = null,
        proposed: ShareGrant? = null,
        decision: GuardianDecision? = null,
        decidedAtMs: Long? = null,
    ) {
        data.guardianConsents().upsert(
            GuardianConsentRow(
                requestId = req.requestId,
                role = role.name,
                peerId = peerId,
                subject = req.subject.name,
                subjectId = req.subjectId,
                linkId = linkId,
                permissionVersion = req.permissionVersion,
                status = status.name,
                createdAtMs = nowMs,
                // Review B-09: the guardian counts the time to decide on its own clock (the child's may run ahead).
                expiresAtMs = if (role == ConsentRole.GUARDIAN_IN) GuardianConsentPolicy.effectiveExpiry(req, nowMs) else req.expiresAtMs,
                decidedAtMs = decidedAtMs,
                requestJson = json.encodeToString(GuardianConsentRequest.serializer(), req),
                proposedGrantJson = proposed?.let { json.encodeToString(ShareGrant.serializer(), it) },
                decisionJson = decision?.let { json.encodeToString(GuardianDecision.serializer(), it) },
            ),
        )
    }

    internal fun setStatus(requestId: String, status: ConsentStatus, decision: GuardianDecision? = null, decidedAtMs: Long? = null) {
        val row = data.guardianConsents().get(requestId) ?: return
        data.guardianConsents().upsert(
            row.copy(
                status = status.name,
                decisionJson = decision?.let { json.encodeToString(GuardianDecision.serializer(), it) } ?: row.decisionJson,
                decidedAtMs = decidedAtMs ?: row.decidedAtMs,
            ),
        )
    }

    internal fun emit(
        self: String,
        recipient: String,
        kind: String,
        objectType: String,
        objectId: String,
        objectVersion: Long,
        payload: String,
        nowMs: Long,
        expiresAtMs: Long? = null,
    ): String {
        val msg = MessageBuilder(self).build(
            recipient, kind, objectType, objectId, objectVersion, payload, nowMs, expiresAtMs = expiresAtMs,
        )
        val e = msg.envelope
        // grantId stays null on purpose: revoke() would otherwise treat these as delivered projections.
        outbox.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs))
        // The id lets a caller follow what the recipient's phone answered (review B-05: notices that must be seen).
        return e.eventId
    }

    private fun emitRequest(self: String, req: GuardianConsentRequest, recipient: String, nowMs: Long) =
        emit(
            self, recipient, Kinds.GUARDIAN_CONSENT_REQUEST, "consent_request", req.requestId, req.permissionVersion,
            json.encodeToString(GuardianConsentRequest.serializer(), req), nowMs, req.expiresAtMs,
        )

    internal fun emitLinkRevoke(self: String, recipient: String, link: FamilyLink, nowMs: Long) =
        emit(
            self, recipient, Kinds.FAMILY_LINK_REVOKE, "family_link", link.id, link.version,
            json.encodeToString(FamilyLink.serializer(), link), nowMs,
        )

    fun emitFamilyLinkRequest(self: String, link: FamilyLink, nowMs: Long) =
        emit(
            self, link.counterpartyOf(self), Kinds.FAMILY_LINK_REQUEST, "family_link", link.id, link.version,
            json.encodeToString(FamilyLink.serializer(), link), nowMs,
        )

    private fun FamilyLink.counterpartyOf(self: String) = if (self == parentId) childId else parentId

    private fun cancelQueuedRequestMessages(requestIds: Set<String>, recipient: String? = null) {
        if (requestIds.isEmpty() && recipient == null) return
        // Only what has not left the phone yet; the queue cancels in its own lock order (database, then the queue lock).
        outbox.cancelWhere {
            it.kind == Kinds.GUARDIAN_CONSENT_REQUEST && it.state == DeliveryState.QUEUED &&
                (requestIds.isEmpty() || it.objectId in requestIds) && (recipient == null || it.recipient == recipient)
        }
    }

    private fun sanitizeDisplayName(raw: String): String =
        raw.replace(Regex("[\\p{Cntrl}\\s]+"), " ").trim().take(48)

    private fun resolveDisplayNames(ids: Collection<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (id in ids.distinct().take(64)) {
            val name = data.contacts().get(id)?.displayName?.let(::sanitizeDisplayName).orEmpty()
            if (name.isNotEmpty()) out[id] = name
        }
        return out
    }

    internal fun mergeDisplayNames(vararg maps: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in maps) {
            for ((id, raw) in m) {
                if (out.size >= 64) break
                val clean = sanitizeDisplayName(raw)
                if (id.isNotBlank() && clean.isNotEmpty() && id !in out) {
                    out[id] = clean
                }
            }
        }
        return out
    }

    /** Sends [records] to each verified guardian in [targetGuardians] via `guardian.consent.sync`. */
    private fun emitConsentSync(
        self: String,
        targetGuardians: Set<String>,
        records: List<ConsentRecord>,
        nowMs: Long,
    ) {
        if (targetGuardians.isEmpty() || records.isEmpty()) return
        val idsToName = buildSet {
            for (r in records) {
                r.request.terms?.recipients?.let(::addAll)
                r.request.circleAdminId?.let(::add)
                r.decision?.guardianId?.let(::add)
            }
        }
        val names = resolveDisplayNames(idsToName)
        // Audit 9 (24): guardians need not be each other's contacts, so the keys of the signers travel along. A key
        // only lets the receiver check a signature; whether the signer is a guardian it decides from its own records.
        val signers = records.flatMapTo(LinkedHashSet()) { listOfNotNull(it.decision?.guardianId, it.revocation?.guardianId) }
        val sync = GuardianConsentSync(
            childId = self,
            records = records,
            displayNames = names,
            sentAtMs = nowMs,
            guardianKeys = signers.mapNotNull { id -> coGuardians.keyToPassOn(id)?.let { id to it } }.toMap(),
        )
        val payload = json.encodeToString(GuardianConsentSync.serializer(), sync)
        val objId = if (records.size == 1) records.single().request.requestId else "snapshot-$self-$nowMs"
        for (guardian in targetGuardians) {
            emit(self, guardian, Kinds.GUARDIAN_CONSENT_SYNC, "consent_sync", objId, nowMs, payload, nowMs)
        }
    }

    /**
     * Audit H-4: Sends the child's currently active (verified, non-superseded) APPROVED consents to a newly
     * verified guardian so that they can see and revoke previously approved sharing and circles.
     */
    internal fun syncApprovedConsentsToGuardian(self: String, guardianId: String, nowMs: Long) {
        val verified = verifiedChildRecords(self)
        val activeApproved = verified
            .filter { it.status == ConsentStatus.APPROVED }
            .groupBy { it.request.subject to it.request.subjectId }
            .values
            .mapNotNull { rows ->
                // Include only if the latest decisive record for this subject is APPROVED (not REVOKED).
                val latestForSubject = verified
                    .filter {
                        it.request.subject == rows.first().request.subject &&
                            it.request.subjectId == rows.first().request.subjectId &&
                            (it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.REVOKED)
                    }
                    .maxWithOrNull(
                        compareBy<ConsentRecord> { it.request.permissionVersion }
                            .thenBy { if (it.status == ConsentStatus.REVOKED) 1 else 0 },
                    )
                latestForSubject?.takeIf { it.status == ConsentStatus.APPROVED }
            }
            .sortedBy { it.request.issuedAtMs }
            .take(100)
        if (activeApproved.isEmpty()) return
        emitConsentSync(self, setOf(guardianId), activeApproved, nowMs)
    }

    // ------------------------------------------------------------------ child: issuing requests

    /** Stores and sends a request; the caller made sure the guardian set is valid. */
    private fun issue(self: String, req: GuardianConsentRequest, proposed: ShareGrant?, nowMs: Long, linkId: String? = null) {
        putRow(req, ConsentRole.CHILD_OUT, ConsentStatus.PENDING, nowMs, req.guardianIds.sorted().joinToString(","), linkId = linkId, proposed = proposed)
        for (g in req.guardianIds) emitRequest(self, req, g, nowMs)
    }

    private fun nextVersion(items: List<ConsentItem>) = (items.maxOfOrNull { it.permissionVersion } ?: 0L) + 1L

    private fun childSubjectItems(subject: ConsentSubject, subjectId: String) =
        items(ConsentRole.CHILD_OUT).filter { it.subject == subject && it.subjectId == subjectId }

    /**
     * The grant was changed without a guardian decision (narrowed or revoked). Pending SHARE_GRANT requests whose
     * proposal no longer matches it are superseded, so a later approval cannot restore what the child removed.
     */
    fun onGrantChangedDirectly(grant: ShareGrant) {
        val outdated = childSubjectItems(ConsentSubject.SHARE_GRANT, grant.id).filter {
            it.status == ConsentStatus.PENDING &&
                (!grant.active || it.request.terms != grant.terms() || it.request.groupId != grant.groupId)
        }
        if (outdated.isNotEmpty()) supersedeAndTell(selfIdProvider(), outdated, System.currentTimeMillis())
    }

    private fun supersedePending(rows: List<ConsentItem>) {
        rows.forEach { setStatus(it.requestId, ConsentStatus.SUPERSEDED) }
        cancelQueuedRequestMessages(rows.map { it.requestId }.toSet())
    }

    /**
     * Review B-11: a request the child withdrew, or that its own change made void, is not replaced by a newer one
     * that would tell the guardians. Without a word they keep it in their inbox and "approve" something that can no
     * longer take effect. Each void request goes out as its own consent-sync message: a guardian on an older release
     * refuses the unknown state and must not lose other records with it.
     */
    private fun supersedeAndTell(self: String, rows: List<ConsentItem>, nowMs: Long) {
        if (rows.isEmpty()) return
        supersedePending(rows)
        val guardians = verifiedGuardianIds(self)
        for (row in rows) {
            emitConsentSync(
                self, guardians intersect row.request.guardianIds,
                listOf(ConsentRecord(row.request, ConsentStatus.SUPERSEDED, null)), nowMs,
            )
        }
    }

    /** The circle dropped this device, or the device left it: requests still waiting for it are void (review B-V06). */
    internal fun withdrawCircleRequests(self: String, circleId: String, nowMs: Long) {
        val pending = childSubjectItems(ConsentSubject.CIRCLE_MEMBERSHIP, circleId).filter { it.status == ConsentStatus.PENDING }
        supersedeAndTell(self, pending, nowMs)
        for (p in pending) {
            data.pendingRequests().get(circleSnapshotId(p.requestId))?.let { data.pendingRequests().upsert(it.copy(status = "CANCELLED")) }
        }
        circles.cancelProposals(circleId)
    }

    /**
     * Audit 2026-12 (5): a GUARDIAN_ADD approval belongs to the link it was asked for. When that link ends before it
     * was verified (the child cancels it or the parent rejects it) and no other live link to [parentId] remains, the
     * pending or approved GUARDIAN_ADD rows for that parent are retired, so a later link cannot reuse the old approval.
     * The guardians that hold such a request are told that it is void (review B-11).
     *
     * Audit 10 (12): "another live link" used to be any other PENDING or VERIFIED link to the parent, also one the
     * parent asked for alone and the child never answered: that request kept the approval alive after its own link
     * was gone, and when the child accepted the request later, the old approval verified it. Now a request for an
     * addition is bound to the link it was asked for (the row's link id): it ends with that link and serves no
     * other. A row from before the binding (no link id) stays only while the parent is a guardian by a VERIFIED
     * link or the child's acceptance of another link is parked for exactly this approval.
     */
    private fun retireGuardianAddFor(self: String, parentId: String, endedLinkId: String, nowMs: Long) {
        val others = links().filter { it.id != endedLinkId && it.childId == self && it.parentId == parentId }
        val stillServed = others.filter { it.status == FamilyLinkStatus.VERIFIED || (it.status == FamilyLinkStatus.PENDING && isAcceptanceParked(it.id)) }
            .mapTo(HashSet()) { it.id }
        val live = childSubjectItems(ConsentSubject.GUARDIAN_ADD, parentId)
            .filter { it.status == ConsentStatus.PENDING || it.status == ConsentStatus.APPROVED }
            .filter { row -> if (row.linkId == null) stillServed.isEmpty() else row.linkId !in stillServed }
        supersedeAndTell(self, live, nowMs)
    }

    /** The link of this child to [parentId] that an addition is asked for now: a parked acceptance, else the child's own request. */
    private fun linkAskedFor(self: String, parentId: String): String? {
        val open = links().filter { it.childId == self && it.parentId == parentId && it.status == FamilyLinkStatus.PENDING }
        return (open.firstOrNull { isAcceptanceParked(it.id) } ?: open.firstOrNull { it.initiator == self })?.id
    }

    /**
     * Audit 10 (12): the child's records as they count for [link]. An approved addition of the link's parent that
     * was asked for another link is left out: an approval belongs to the link it was asked for.
     */
    private fun recordsForLink(self: String, link: FamilyLink): List<ConsentRecord> {
        val foreign = childSubjectItems(ConsentSubject.GUARDIAN_ADD, link.parentId)
            .filter { it.status == ConsentStatus.APPROVED && it.linkId != null && it.linkId != link.id }
            .mapTo(HashSet()) { it.requestId }
        val records = verifiedChildRecords(self)
        return if (foreign.isEmpty()) records else records.filterNot { it.request.requestId in foreign }
    }

    fun requestGuardianConsent(grant: ShareGrant, nowMs: Long): Result<GuardianConsentRequest> {
        val self = selfIdProvider()
        if (grant.ownerId != self || !grant.active) return Result.failure(IllegalArgumentException(tr("Neplatné sdílení.", "Invalid sharing.")))
        when (age.state) {
            AgeState.ADULT -> return Result.failure(IllegalStateException(tr("Souhlas zákonného zástupce se nevyžaduje.", "A legal guardian's consent is not required.")))
            AgeState.UNKNOWN -> return Result.failure(AgeNotConfirmedException())
            AgeState.MINOR -> Unit
        }
        return data.inTransaction {
            expireStale(nowMs)
            val records = verifiedChildRecords(self)
            val guardians = GuardianConsentPolicy.verifiedGuardians(self, links(), records)
            if (guardians.isEmpty()) return@inTransaction Result.failure(NoGuardianException())
            val same = childSubjectItems(ConsentSubject.SHARE_GRANT, grant.id)
            val pending = same.filter { it.status == ConsentStatus.PENDING && it.expiresAtMs >= nowMs }
            pending.firstOrNull { it.request.terms == grant.terms() && it.request.groupId == grant.groupId }
                ?.let { return@inTransaction Result.success(it.request) }
            supersedePending(pending)
            supersedeAndTell(self, coveredBy(grant, nowMs), nowMs)
            val baseline = same.filter { it.status == ConsentStatus.APPROVED && it.record() in records }
                .maxByOrNull { it.permissionVersion }?.request?.terms
            val req = GuardianConsentPolicy.newRequest(
                newId(), newNonce(), guardians, grant, nextVersion(same), baseline, nowMs,
                displayNames = resolveDisplayNames(grant.recipients),
            )
            issue(self, req, grant, nowMs)
            Result.success(req)
        }
    }

    /** Child: the sharing its guardians have not answered yet, as it was proposed. */
    fun waitingProposals(nowMs: Long): List<ShareGrant> =
        if (age.state == AgeState.ADULT) emptyList() else openGrantRequests(nowMs).mapNotNull { it.proposedGrant }

    private fun openGrantRequests(nowMs: Long) =
        items(ConsentRole.CHILD_OUT).filter { it.status == ConsentStatus.PENDING && it.expiresAtMs >= nowMs && it.subject == ConsentSubject.SHARE_GRANT }

    /**
     * Requests for a sharing that does not exist yet and that [grant] asks for again under a new id (the child saved
     * the same form twice): same circle, nobody and no kind of data that [grant] would not cover. The guardian gets
     * one question, and two approvals cannot make two sharings of the same thing.
     */
    private fun coveredBy(grant: ShareGrant, nowMs: Long): List<ConsentItem> {
        val kinds = grant.fields.mapTo(HashSet()) { it.category }
        fun covers(old: ShareGrant) = old.id != grant.id && old.groupId == grant.groupId && old.planRights.isEmpty() &&
            grant.recipients.containsAll(old.recipients) && old.fields.all { it.category in kinds } && data.grants().get(old.id) == null
        return openGrantRequests(nowMs).filter { it.proposedGrant?.let(::covers) == true }
    }

    /** Child: withdraws the open requests for the proposed sharings [ids]. */
    fun withdrawRequestsFor(ids: Collection<String>, nowMs: Long) = supersedeAndTell(selfIdProvider(), openGrantRequests(nowMs).filter { it.subjectId in ids }, nowMs)

    /**
     * A circle the guardian itself invites the child to: the child's phone asks for the approval right away instead
     * of waiting for a tap. The guardian still approves the membership; a request that was withdrawn, refused or has
     * expired is not repeated.
     */
    private fun askForGuardianInvitations(self: String, nowMs: Long) {
        circleInvites().filter { it.fromId in verifiedGuardianIds(self) && childSubjectItems(ConsentSubject.CIRCLE_MEMBERSHIP, it.group.id).isEmpty() }
            .forEach { requestCircleMembership(it.group, MembershipAction.JOIN, nowMs, it.fromId) }
    }

    /**
     * Asks the guardians to approve this device's membership in a circle as the circle is on this device now.
     * Review B-01 / B-V03: the request is built from the newest authentic copy here (a parked change or invitation,
     * else the stored circle), never from the copy the caller holds, and a circle this device is no longer in
     * cannot be asked for: its admin has to invite again.
     *
     * [inviterId] is the authenticated author of a first invitation (JOIN). It must be a member-admin of the circle,
     * the guardian is shown it as the circle's admin, and an invitation that names this device as an admin is
     * refused (audit 2026-12: a stranger's invite could otherwise appear as "the child creates their own circle").
     */
    fun requestCircleMembership(
        circle: Group,
        action: MembershipAction,
        nowMs: Long,
        inviterId: String? = null,
    ): Result<GuardianConsentRequest> {
        val self = selfIdProvider()
        val stored = circles.stored(circle.id)
        val subject = circles.head(circle.id)?.group ?: stored ?: circle
        val member = stored != null && self in stored.members && !stored.dissolved
        val inviter = inviterId.takeUnless { member }
        val problem = circleAskProblem(self, subject, inviter)
        if (problem != null) return Result.failure(problem)
        val primary = inviter ?: subject.adminId.takeIf { it in subject.effectiveAdmins } ?: subject.effectiveAdmins.minOrNull().orEmpty()
        return requestCircleApproval(self, CircleAsk(subject, primary, action, inviter, member, subject), nowMs)
    }

    private fun circleAskProblem(self: String, subject: Group, inviter: String?): Throwable? = when {
        age.state == AgeState.ADULT -> IllegalStateException(tr("Souhlas zákonného zástupce se nevyžaduje.", "A legal guardian's consent is not required."))
        age.state == AgeState.UNKNOWN -> AgeNotConfirmedException()
        subject.dissolved || self !in subject.members ->
            IllegalStateException(tr(
                "V tomto kruhu už nejste. Zpět se dostanete jen novou pozvánkou od správce kruhu.",
                "You are no longer in this circle. You can only get back with a new invitation from the circle admin.",
            ))
        subject.effectiveAdmins.isEmpty() -> IllegalArgumentException(tr("Kruh nemá správce.", "The circle has no admin."))
        inviter == null -> null
        inviter == self || !CircleAdminPolicy.hasAuthority(subject, inviter) ->
            IllegalArgumentException(tr("Pozvánku neposlal správce kruhu.", "The invitation was not sent by the circle admin."))
        self in subject.effectiveAdmins || subject.adminId == self ->
            IllegalArgumentException(tr("Pozvánka nesmí dělat z pozvaného správce kruhu.", "The invitation must not make the invited person a circle admin."))
        else -> null
    }

    /** What a circle request asks for: the name and admins of [subject]. [snapshot] is the copy it was made from. */
    private class CircleAsk(
        val subject: Group,
        val primary: String,
        val action: MembershipAction,
        val inviter: String?,
        val member: Boolean,
        val snapshot: Group,
    )

    /**
     * Review B-01: a minor admin wants to change [current] into [updated], and the result has an admin the guardian
     * has not approved (a promoted member, or this device itself after a handover). The request covers the admins
     * before and after the change, so the circle stays covered whether or not the change can still be made when the
     * answer arrives.
     */
    internal fun requestOwnCircleChange(self: String, current: Group, updated: Group, nowMs: Long): Result<GuardianConsentRequest> {
        if (age.state != AgeState.MINOR) return Result.failure(AgeNotConfirmedException())
        val admins = current.effectiveAdmins + updated.effectiveAdmins
        val primary = current.adminId.takeIf { it in admins } ?: admins.minOrNull().orEmpty()
        val action = if (current.ownerId == self && self in current.effectiveAdmins) MembershipAction.CREATE else MembershipAction.JOIN
        return requestCircleApproval(self, CircleAsk(updated.copy(admins = admins), primary, action, null, true, current), nowMs)
    }

    private fun requestCircleApproval(self: String, ask: CircleAsk, nowMs: Long): Result<GuardianConsentRequest> =
        data.inTransaction {
            expireStale(nowMs)
            val records = verifiedChildRecords(self)
            val guardians = GuardianConsentPolicy.verifiedGuardians(self, links(), records)
            if (guardians.isEmpty()) return@inTransaction Result.failure(NoGuardianException())
            val circle = ask.subject
            val same = childSubjectItems(ConsentSubject.CIRCLE_MEMBERSHIP, circle.id)
            reusableCircleRequest(self, ask, same, records, nowMs)?.let { return@inTransaction Result.success(it) }
            supersedePending(same.filter { it.status == ConsentStatus.PENDING && it.expiresAtMs >= nowMs })
            circles.cancelProposals(circle.id)
            val coAdmins = circle.effectiveAdmins - ask.primary
            val req = GuardianConsentPolicy.newMembershipRequest(
                newId(), newNonce(), guardians, self, circle.id, circle.name, ask.primary, ask.action, nextVersion(same), nowMs,
                displayNames = resolveDisplayNames(listOf(ask.primary) + coAdmins.sorted() + (circle.members - self).sorted()),
                coAdminIds = coAdmins,
                inviterId = ask.inviter,
                memberIds = circle.members,
                previousAdminIds = if (ask.member) approvedCircleAdmins(self, circle.id, records) else emptySet(),
            )
            // Uložíme neměnný snapshot Group navázaný na requestId (ochrana proti TOCTOU změně pozvánky; Audit H-5).
            data.pendingRequests().upsert(
                PendingRequestRow(
                    id = circleSnapshotId(req.requestId),
                    kind = "CIRCLE_INVITE_SNAPSHOT",
                    fromId = ask.primary,
                    toId = self,
                    status = "PENDING",
                    createdAtMs = nowMs,
                    json = json.encodeToString(Group.serializer(), ask.snapshot),
                ),
            )
            issue(self, req, null, nowMs)
            Result.success(req)
        }

    /**
     * An existing request that already answers [ask]: the approval in force when it covers the circle as it is now
     * (review B-01: it used to be returned for any copy, so a circle with a new admin could never be approved
     * again), or a still open request for exactly this name and these admins.
     */
    private fun reusableCircleRequest(
        self: String,
        ask: CircleAsk,
        same: List<ConsentItem>,
        records: List<ConsentRecord>,
        nowMs: Long,
    ): GuardianConsentRequest? {
        val circle = ask.subject
        val approved = same.filter { it.status == ConsentStatus.APPROVED && it.record() in records }.maxByOrNull { it.permissionVersion }
        val covering = approved?.takeIf {
            newestFirst(same).first().requestId == it.requestId &&
                GuardianConsentPolicy.coversCircle(it.request, circle, legacyBinding(self, circle.id))
        }
        return covering?.request ?: same.firstOrNull {
            it.status == ConsentStatus.PENDING && it.expiresAtMs >= nowMs && it.request.action == ask.action &&
                it.request.subjectName == circle.name && it.request.approvedCircleAdmins == circle.effectiveAdmins
        }?.request
    }

    /** The admins the approval in force for [circleId] covers (with its legacy binding), for the guardian's diff. */
    private fun approvedCircleAdmins(self: String, circleId: String, records: List<ConsentRecord>): Set<String> {
        val req = GuardianConsentPolicy.approvedCircleRequest(self, circleId, records) ?: return emptySet()
        val bound = legacyBinding(self, circleId)?.takeIf { it.requestId == req.requestId }
        return req.approvedCircleAdmins + bound?.admins.orEmpty()
    }

    /**
     * Asks the guardians to approve [newParent] as a further guardian. Audit 10 (12): the request is bound to the
     * link it is asked for ([forLinkId], or the one found by [linkAskedFor]); the approval verifies that link only.
     */
    fun requestGuardianAdd(newParent: ContactRow, nowMs: Long, forLinkId: String? = null): Result<GuardianConsentRequest> {
        if (isUnchecked(newParent.identity)) return Result.failure(IllegalStateException(UNCHECKED_CONTACT))
        val self = selfIdProvider()
        if (age.state != AgeState.MINOR) return Result.failure(IllegalStateException(tr(
            "Přidat zástupce lze jen na účtu nezletilého.",
            "A guardian can be added only on a minor's account.",
        )))
        if (contactEd25519Key(newParent) == null) {
            return Result.failure(IllegalArgumentException(tr("Klíč kontaktu neodpovídá jeho identitě.", "The contact's key does not match their identity.")))
        }
        val keyDigest = ConsentCanonical.sha256Hex(Base64.getDecoder().decode(newParent.publicKeyB64))
        return data.inTransaction {
            expireStale(nowMs)
            val records = verifiedChildRecords(self)
            val guardians = GuardianConsentPolicy.verifiedGuardians(self, links(), records)
            if (guardians.isEmpty()) return@inTransaction Result.failure(NoGuardianException())
            if (newParent.identity in guardians || newParent.identity == self) {
                return@inTransaction Result.failure(IllegalArgumentException(tr("Tento zástupce už je přidán.", "This guardian has already been added.")))
            }
            if (guardians.size >= GuardianConsentPolicy.MAX_GUARDIANS) {
                return@inTransaction Result.failure(IllegalStateException(tr("Dosažen maximální počet zástupců.", "The maximum number of guardians has been reached.")))
            }
            val same = childSubjectItems(ConsentSubject.GUARDIAN_ADD, newParent.identity)
            val pending = same.filter { it.status == ConsentStatus.PENDING && it.expiresAtMs >= nowMs }
            val linkId = forLinkId ?: linkAskedFor(self, newParent.identity)
            pending.firstOrNull { it.request.guardianIds == guardians && (it.linkId == null || it.linkId == linkId) }
                ?.let { return@inTransaction Result.success(it.request) }
            supersedePending(pending)
            val req = GuardianConsentPolicy.newGuardianAddRequest(
                newId(), newNonce(), guardians, self, newParent.identity, newParent.displayName, keyDigest, nextVersion(same), nowMs,
            )
            issue(self, req, null, nowMs, linkId)
            Result.success(req)
        }
    }

    /**
     * Audit 2026-12 (8): deleting a contact withdraws the child's pending share requests that name it, so a late
     * guardian approval cannot start sharing with the deleted contact. Returns how many were withdrawn. The guardians
     * are told, like after any other withdrawal (review B-11).
     */
    fun withdrawRequestsNaming(identity: String, nowMs: Long = System.currentTimeMillis()): Int {
        val naming = items(ConsentRole.CHILD_OUT).filter {
            it.status == ConsentStatus.PENDING && it.subject == ConsentSubject.SHARE_GRANT &&
                it.proposedGrant?.recipients?.contains(identity) == true
        }
        supersedeAndTell(selfIdProvider(), naming, nowMs)
        return naming.size
    }

    /** Withdraws a still pending outgoing request (nothing was approved yet). */
    fun withdrawRequest(requestId: String): Boolean {
        val it = item(requestId) ?: return false
        if (it.role != ConsentRole.CHILD_OUT || it.status != ConsentStatus.PENDING) return false
        supersedeAndTell(selfIdProvider(), listOf(it), System.currentTimeMillis())
        return true
    }

    // ------------------------------------------------------------------ expiry / re-emit

    /** PENDING rows past their expiry become EXPIRED (both roles); queued request messages are cancelled. */
    fun expireStale(nowMs: Long): Int {
        // Audit 9 (24): what a child's phone only claimed about another guardian may be checkable by now.
        if (coGuardians.hasClaims()) data.inTransaction { coGuardians.settleClaims(selfIdProvider()) }
        val all = allItems()
        markUnusedDecisions(all, nowMs)
        val stale = all.filter { it.status == ConsentStatus.PENDING && nowMs > it.expiresAtMs }
        if (stale.isEmpty()) return 0
        // A guardian's request of which the child's phone said "approved by another guardian" stays listed as that.
        data.inTransaction { stale.forEach { coGuardians.stopWaiting(it, ConsentStatus.EXPIRED) } }
        cancelQueuedRequestMessages(stale.filter { it.role == ConsentRole.CHILD_OUT }.map { it.requestId }.toSet())
        return stale.size
    }

    /**
     * Review B-11: a decision that reached the child only after the request had expired there was refused, yet this
     * guardian's row kept saying "approved". Such a row becomes EXPIRED ("not used").
     */
    private fun markUnusedDecisions(all: List<ConsentItem>, nowMs: Long) {
        val decided = all.filter {
            it.role == ConsentRole.GUARDIAN_IN && (it.status == ConsentStatus.APPROVED || it.status == ConsentStatus.REJECTED) &&
                nowMs > it.request.expiresAtMs && nowMs - it.request.expiresAtMs < UNUSED_DECISION_WINDOW_MS
        }
        if (decided.isEmpty()) return
        val refused = data.outbox().heads().filter {
            (it.kind == Kinds.GUARDIAN_CONSENT_APPROVED || it.kind == Kinds.GUARDIAN_CONSENT_REJECTED) &&
                it.state == DeliveryState.EXPIRED_NEEDS_SNAPSHOT.name && it.lastError == app.pulse4.sync.RejectReason.EXPIRED.name
        }.mapTo(HashSet()) { it.objectId }
        decided.filter { it.requestId in refused }.forEach { setStatus(it.requestId, ConsentStatus.EXPIRED) }
    }

    /**
     * Re-sends PENDING requests to every addressed guardian that has no active outbox item for it. Review B-09: a
     * request the guardian's phone keeps refusing is retried a few times with a pause, not at every run.
     */
    fun reemitPendingRequests(self: String, nowMs: Long): Int {
        val pending = items(ConsentRole.CHILD_OUT).filter { it.status == ConsentStatus.PENDING && nowMs <= it.expiresAtMs }
        if (pending.isEmpty()) return 0
        val rows = data.outbox().heads().filter { it.kind == Kinds.GUARDIAN_CONSENT_REQUEST }
        // Audit 2026-12 (8): only to guardians still linked; a removed guardian's cancelled request stays cancelled.
        val current = verifiedGuardianIds(self)
        var n = 0
        for (p in pending) {
            for (g in p.request.guardianIds.filter { it in current }) {
                val sent = rows.filter { it.objectId == p.requestId && it.recipient == g }
                val refusals = sent.count { it.state in refusedOutbox }
                val recent = sent.any { nowMs - it.createdAtMs < REEMIT_PAUSE_MS }
                val blocked = sent.any { it.state in activeOutbox } || refusals >= MAX_REFUSED_SENDS || (refusals > 0 && recent)
                if (!blocked) { emitRequest(self, p.request, g, nowMs); n++ }
            }
        }
        return n
    }

    /** Child: ids of own pending requests that a guardian's phone refused (wrong date or time on one of the phones). */
    fun requestsRefusedByGuardian(): Set<String> {
        val pending = items(ConsentRole.CHILD_OUT).filter { it.status == ConsentStatus.PENDING }.mapTo(HashSet()) { it.requestId }
        if (pending.isEmpty()) return emptySet()
        return data.outbox().heads()
            .filter { it.kind == Kinds.GUARDIAN_CONSENT_REQUEST && it.objectId in pending && it.state == DeliveryState.EXPIRED_NEEDS_SNAPSHOT.name }
            .mapTo(HashSet()) { it.objectId }
    }

    fun maintenance(self: String, nowMs: Long) {
        if (age.state == AgeState.ADULT) return
        expireStale(nowMs)
        reemitPendingRequests(self, nowMs)
        reissueGuardianAdds(self, nowMs)
        askForGuardianInvitations(self, nowMs)
    }

    /**
     * Review B-06: a parent who accepted the link while another guardian exists waits for that guardian's approval.
     * When no request for it exists (both parents were asked at once during onboarding) or the request expired, it
     * is issued again. A request the guardian rejected or an approval that was revoked is not repeated by itself.
     */
    private fun reissueGuardianAdds(self: String, nowMs: Long) {
        data.pendingRequests().allNow()
            .filter { it.kind == "GUARDIAN_LINK_AWAITING_ADD" && it.status == "AWAITING" && it.toId == self }
            .forEach { marker ->
                val rows = childSubjectItems(ConsentSubject.GUARDIAN_ADD, marker.fromId)
                val open = rows.any { it.status == ConsentStatus.PENDING && it.expiresAtMs >= nowMs }
                val closed = rows.any { it.status in setOf(ConsentStatus.REJECTED, ConsentStatus.REVOKED, ConsentStatus.APPROVED) }
                val linkId = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), marker.json).id }.getOrNull()
                if (!open && !closed) data.contacts().get(marker.fromId)?.let { requestGuardianAdd(it, nowMs, linkId) }
            }
    }

    // ------------------------------------------------------------------ guardian: handler + decisions

    private fun failure(c: ConsentCheck): app.pulse4.sync.HandlerResult = when (c) {
        ConsentCheck.UNSUPPORTED_SCHEMA, ConsentCheck.MALFORMED, ConsentCheck.INVALID_VALIDITY, ConsentCheck.BAD_NONCE ->
            app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        ConsentCheck.EXPIRED -> app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.EXPIRED)
        else -> app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
    }

    private val applied get() = app.pulse4.sync.HandlerResult.Applied
    private val stale get() = app.pulse4.sync.HandlerResult.Stale

    /**
     * Ends of family links that have to be said again: link id and the phone to tell. A handler that refuses a
     * message cannot queue anything itself, because the receiver rolls its transaction back together with everything
     * the handler wrote. So the handler only notes it here and [sendEndedLinkReminders] sends it once the transaction
     * is over. In memory only: after a restart the other phone's next message notes it again.
     */
    private val endedLinkReminders = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()

    /**
     * Eighth audit (7): [child] still turns to this phone as to its guardian, although this phone ended the link.
     * The message that said so never reached the child: the child's phone was away for longer than the message is
     * kept, the contact was deleted and its key given up before the message left, or the child restored an older
     * backup. Until now nothing ever said it again, so the child's phone kept a guardian that refuses everything: its
     * sharing stayed blocked and every request (with the terms of the share and the names of its recipients) kept
     * coming here.
     *
     * The request is refused as before; the end of this parent's newest links with the child is noted to be said once
     * more ([sendEndedLinkReminders]), so that the child's phone drops the link the ordinary way ([onFamilyLinkRevoke]
     * checks it like the first message).
     */
    private fun remindOfEndedLink(self: String, child: String) {
        links()
            .filter { it.parentId == self && it.childId == child && it.status == FamilyLinkStatus.REVOKED }
            .sortedByDescending { it.createdAtMs }
            .take(MAX_ENDED_LINK_REMINDERS)
            .forEach { endedLinkReminders += it.id to child }
    }

    /**
     * Sends what the handlers noted ([endedLinkReminders]); called after the receive transaction, never inside one.
     * A link is said again only while this phone still holds it as ended and the other phone is its other party.
     * Never while such a message is on its way, and not within [REEMIT_PAUSE_MS] of one the other phone confirmed
     * (what it sent meanwhile may have crossed it). Returns how many messages were queued.
     */
    fun sendEndedLinkReminders(self: String, nowMs: Long): Int {
        if (endedLinkReminders.isEmpty()) return 0
        val noted = endedLinkReminders.toList()
        endedLinkReminders.removeAll(noted.toSet())
        return data.inTransaction {
            val ended = links().filter { it.status == FamilyLinkStatus.REVOKED && (it.parentId == self || it.childId == self) }.associateBy { it.id }
            val sent = data.outbox().heads().filter { it.kind == Kinds.FAMILY_LINK_REVOKE }
            noted.count { (linkId, recipient) ->
                val link = ended[linkId]?.takeIf { it.counterpartyOf(self) == recipient } ?: return@count false
                val told = sent.filter { it.objectId == link.id && it.recipient == recipient }
                val underWay = told.any { it.state in underWayOutbox }
                val justConfirmed = told.any { it.state == DeliveryState.ACKED.name && nowMs - it.createdAtMs in 0 until REEMIT_PAUSE_MS }
                if (underWay || justConfirmed) return@count false
                emitLinkRevoke(self, recipient, link, nowMs)
                true
            }
        }
    }

    fun onIncomingRequest(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val req = runCatchingCancellable { json.decodeFromString(GuardianConsentRequest.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        val existing = items(ConsentRole.GUARDIAN_IN).map { it.record() }
        val check = GuardianConsentPolicy.verifyIncomingRequest(self, author, req, links(), existing, nowMs)
        when (check) {
            ConsentCheck.OK -> Unit
            ConsentCheck.DUPLICATE_REQUEST, ConsentCheck.OLDER_PERMISSION_VERSION -> return stale
            else -> {
                if (check == ConsentCheck.LINK_INVALID) remindOfEndedLink(self, author)
                return failure(check)
            }
        }
        val link = links().first { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, author) }
        // a newer version of the same subject supersedes older still-pending rows
        // Audit 2026-12: only the same child's rows (subject ids are not unique across children).
        items(ConsentRole.GUARDIAN_IN)
            .filter {
                it.status == ConsentStatus.PENDING && it.subject == req.subject && it.subjectId == req.subjectId &&
                    it.request.childId == req.childId
            }
            .forEach { coGuardians.stopWaiting(it, ConsentStatus.SUPERSEDED) }
        // Audit 2026-12-23 (10, finding 28): one child's phone can keep only so many questions open with its guardian;
        // a flood of requests for ever new subjects would otherwise grow the table and the guardian's list for ever.
        val openFromChild = items(ConsentRole.GUARDIAN_IN).count { it.status == ConsentStatus.PENDING && it.request.childId == req.childId }
        if (openFromChild >= MAX_PENDING_REQUESTS_PER_CHILD) {
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        }
        val sanitizedReq = if (req.displayNames.isEmpty()) req else req.copy(displayNames = mergeDisplayNames(req.displayNames))
        putRow(sanitizedReq, ConsentRole.GUARDIAN_IN, ConsentStatus.PENDING, nowMs, peerId = author, linkId = link.id)
        return applied
    }

    /**
     * Guardian side: handles `guardian.consent.sync` from an authenticated verified child.
     * - Populates prior active APPROVED consents for a newly added 2nd guardian (Audit H-4).
     * - Updates local PENDING/APPROVED rows when another guardian that this phone knows decided or revoked them.
     * - Audit 9 (24): what only the child's phone vouches for never changes a row of this guardian
     *   ([CoGuardianRecords]).
     */
    fun onConsentSync(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val sync = runCatchingCancellable { json.decodeFromString(GuardianConsentSync.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        if (sync.schema != GuardianConsentPolicy.SCHEMA || sync.records.isEmpty() || sync.records.size > 100) {
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        }
        if (sync.childId != author) {
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        }
        val allLinks = links()
        val link = allLinks.firstOrNull { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, author) }
        if (link == null) {
            remindOfEndedLink(self, author)
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        }
        // Audit 9 (24): what each record is worth is decided by what this phone itself knows about the child's
        // guardians ([CoGuardianRecords]); the rest is the child's word and is kept apart as such.
        return coGuardians.allOrNothing(kept = { it !is app.pulse4.sync.HandlerResult.Rejected }) {
            // Audit 10 (24): what a replaced key may still vouch for is fixed before anything new is stored.
            coGuardians.sealRetired(sync.records.mapNotNull { it.decision?.guardianId })
            syncRecords(self, sync, allLinks, CoGuardianRecords.Source(link.id, sync.displayNames, nowMs))
        }
    }

    /** The records of a consent sync from the child `sync.childId`, which the caller checked to be the sender. */
    private fun syncRecords(
        self: String,
        sync: GuardianConsentSync,
        allLinks: List<FamilyLink>,
        from: CoGuardianRecords.Source,
    ): app.pulse4.sync.HandlerResult {
        val author = sync.childId
        coGuardians.takeKeys(author, sync.guardianKeys)
        var trust = coGuardians.trust(self, author)
        var appliedAny = false
        for (rec in sync.records) {
            val check = GuardianConsentPolicy.verifyConsentSyncRecord(self, author, rec, allLinks, trust)
            if (!check.ok && !check.unproven) return failure(check)
            if (!coGuardians.apply(rec, check, trust, from)) continue
            appliedAny = true
            if (rec.request.subject == ConsentSubject.GUARDIAN_ADD) {
                // Who was added, and with which key, counts for the records that follow in the same message.
                coGuardians.takeKeys(author, sync.guardianKeys)
                trust = coGuardians.trust(self, author)
            }
        }
        // A key or an addition that came with this message may prove what was only a claim until now.
        if (coGuardians.settleClaims(self)) appliedAny = true
        return if (appliedAny) applied else stale
    }

    fun decideConsent(requestId: String, approve: Boolean, nowMs: Long): Result<GuardianDecision> {
        val self = selfIdProvider()
        val item = item(requestId)?.takeIf { it.role == ConsentRole.GUARDIAN_IN }
            ?: return Result.failure(IllegalArgumentException(tr("Žádost nenalezena.", "Request not found.")))
        if (item.status != ConsentStatus.PENDING) return Result.failure(IllegalStateException(tr("Žádost už byla vyřízena.", "The request has already been handled.")))
        if (nowMs > item.expiresAtMs) {
            data.inTransaction { coGuardians.stopWaiting(item, ConsentStatus.EXPIRED) }
            return Result.failure(IllegalStateException(tr("Platnost žádosti vypršela.", "The request has expired.")))
        }
        val req = item.request
        val childId = req.childId
        if (self !in req.guardianIds || links().none { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, childId) }) {
            return Result.failure(IllegalStateException(tr("Nejste ověřený zástupce tohoto dítěte.", "You are not a verified guardian of this child.")))
        }
        val unsigned = GuardianDecision(
            verdict = if (approve) ConsentVerdict.APPROVED else ConsentVerdict.REJECTED,
            requestId = requestId, guardianId = self, childId = childId,
            requestDigest = ConsentCanonical.requestDigestHex(req), decidedAtMs = nowMs, signatureHex = "",
        )
        val decision = unsigned.copy(signatureHex = bytesToHex(sign(ConsentCanonical.decision(unsigned))))
        data.inTransaction {
            setStatus(requestId, if (approve) ConsentStatus.APPROVED else ConsentStatus.REJECTED, decision, nowMs)
            emit(
                self, childId, if (approve) Kinds.GUARDIAN_CONSENT_APPROVED else Kinds.GUARDIAN_CONSENT_REJECTED,
                "consent_decision", requestId, req.permissionVersion,
                json.encodeToString(GuardianDecision.serializer(), decision), nowMs, req.expiresAtMs,
            )
        }
        return Result.success(decision)
    }

    /**
     * Audit 9 (24): an approval that the child's phone reported as no longer applying (`SUPERSEDED`, `EXPIRED`) can
     * still be revoked. The report is the child's word; the signed approval may well be in use.
     */
    private fun revocable(item: ConsentItem): Boolean = when (item.status) {
        ConsentStatus.APPROVED, ConsentStatus.PENDING, ConsentStatus.REJECTED -> true
        ConsentStatus.SUPERSEDED, ConsentStatus.EXPIRED -> item.decision?.verdict == ConsentVerdict.APPROVED
        ConsentStatus.REVOKED -> false
    }

    /** Guardian revokes an approval (any request row it holds, also one another guardian approved). */
    fun revokeConsent(permissionId: String, nowMs: Long, childId: String? = null): Result<GuardianRevocation> {
        val self = selfIdProvider()
        val candidates = items(ConsentRole.GUARDIAN_IN).filter {
            it.permissionId == permissionId &&
                (childId == null || it.request.childId == childId) && revocable(it)
        }.sortedBy { if (it.status == ConsentStatus.APPROVED) 0 else 1 }
        if (candidates.isEmpty()) return Result.failure(IllegalArgumentException(tr("Souhlas nenalezen.", "Consent not found.")))
        if (childId == null && candidates.map { it.request.childId }.distinct().size > 1) {
            return Result.failure(IllegalStateException(tr(
                "Souhlas sdílí více dětí – zadejte konkrétní dítě.",
                "Several children share this consent – choose a specific child.",
            )))
        }
        val item = candidates.first()
        if (item.subject == ConsentSubject.GUARDIAN_ADD) {
            // Guardians are equal: nobody removes another guardian; a guardian leaves only by removing their own link.
            return Result.failure(IllegalStateException(tr(
                "Přidání zástupce nelze odvolat. Zástupce odchází odebráním vlastní vazby.",
                "Adding a guardian cannot be withdrawn. A guardian leaves by removing their own link.",
            )))
        }
        val targetChildId = item.request.childId
        if (links().none { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, targetChildId) }) {
            return Result.failure(IllegalStateException(tr("Nejste ověřený zástupce tohoto dítěte.", "You are not a verified guardian of this child.")))
        }
        val unsigned = GuardianRevocation(
            requestId = item.requestId, guardianId = self, childId = targetChildId, permissionId = permissionId,
            revokedAtMs = nowMs, signatureHex = "",
        )
        val rev = unsigned.copy(signatureHex = bytesToHex(sign(ConsentCanonical.revocation(unsigned))))
        data.inTransaction {
            setStatus(item.requestId, ConsentStatus.REVOKED)
            emit(
                self, targetChildId, Kinds.GUARDIAN_CONSENT_REVOKED, "consent_revocation", item.requestId, nowMs,
                json.encodeToString(GuardianRevocation.serializer(), rev), nowMs,
            )
        }
        return Result.success(rev)
    }

    fun releaseAge(childId: String, nowMs: Long): Result<GuardianAgeRelease> {
        val self = selfIdProvider()
        val link = links().firstOrNull { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, childId) }
            ?: return Result.failure(IllegalStateException(tr("Nejste ověřený zástupce tohoto dítěte.", "You are not a verified guardian of this child.")))
        val unsigned = GuardianAgeRelease(
            guardianId = self, childId = childId, linkId = link.id, nonce = newNonce(), issuedAtMs = nowMs,
            expiresAtMs = nowMs + app.pulse4.sharing.AgeProfilePolicy.MAX_RELEASE_TTL_MS, signatureHex = "",
        )
        val rel = unsigned.copy(signatureHex = bytesToHex(sign(ConsentCanonical.ageRelease(unsigned))))
        emit(
            self, childId, Kinds.GUARDIAN_AGE_RELEASE, "age_release", rel.nonce, nowMs,
            json.encodeToString(GuardianAgeRelease.serializer(), rel), nowMs, rel.expiresAtMs,
        )
        return Result.success(rel)
    }

    // ------------------------------------------------------------------ child: handlers

    private fun markPendingLinkInbox(linkId: String, status: String) {
        data.pendingRequests().get(linkId)?.let { data.pendingRequests().upsert(it.copy(status = status)) }
    }

    fun onDecision(self: String, author: String, payload: String, kindVerdict: ConsentVerdict, nowMs: Long): app.pulse4.sync.HandlerResult {
        val dec = runCatchingCancellable { json.decodeFromString(GuardianDecision.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        if (dec.verdict != kindVerdict) return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        val row = data.guardianConsents().get(dec.requestId)
        val rowItem = row?.toItem()?.takeIf { it.role == ConsentRole.CHILD_OUT }
        val records = verifiedChildRecords(self)
        val check = GuardianConsentPolicy.verifyDecision(
            self, author, dec, rowItem?.proposedGrant, records, links(), nowMs, arrivingVerifierFor,
            narrowingRecords = rawChildRecords(),
        )
        when (check) {
            ConsentCheck.OK -> Unit
            ConsentCheck.NOT_PENDING -> {
                // Review B-11: the request is no longer open here, but the guardian's phone has already recorded its
                // own decision. Send back what the request really ended as, so its list does not show "approved".
                rowItem?.takeIf { it.status in voidStates }?.let {
                    emitConsentSync(self, setOf(author), listOf(ConsentRecord(it.request, it.status, it.decision)), nowMs)
                }
                return stale
            }
            ConsentCheck.EXPIRED -> {
                if (rowItem != null && rowItem.status == ConsentStatus.PENDING) setStatus(rowItem.requestId, ConsentStatus.EXPIRED)
                return failure(check)
            }
            else -> return failure(check)
        }
        val item = checkNotNull(rowItem)
        if (dec.verdict == ConsentVerdict.REJECTED) {
            setStatus(item.requestId, ConsentStatus.REJECTED, dec, nowMs)
            if (item.subject == ConsentSubject.CIRCLE_MEMBERSHIP) circles.onRejected(self, item, nowMs)
            if (item.subject == ConsentSubject.GUARDIAN_ADD) {
                // Audit 2026-12 (5): a newer rejection of the same parent overrides an older approval (and cancels queued
                // requests). Review B-11: the guardians that hold the older request are told that it is void.
                val older = childSubjectItems(item.subject, item.subjectId)
                    .filter {
                        it.requestId != item.requestId && it.permissionVersion < item.permissionVersion &&
                            (it.status == ConsentStatus.PENDING || it.status == ConsentStatus.APPROVED)
                    }
                supersedeAndTell(self, older, nowMs)
            }
            val otherGuardians = verifiedGuardianIds(self) - author
            emitConsentSync(self, otherGuardians, listOf(ConsentRecord(item.request, ConsentStatus.REJECTED, dec)), nowMs)
            return applied
        }
        // APPROVED: state transition, older versions superseded, subject effects: one transaction (caller's receive tx).
        setStatus(item.requestId, ConsentStatus.APPROVED, dec, nowMs)
        childSubjectItems(item.subject, item.subjectId)
            .filter { it.requestId != item.requestId && it.permissionVersion < item.permissionVersion &&
                (it.status == ConsentStatus.PENDING || it.status == ConsentStatus.APPROVED) }
            .forEach { setStatus(it.requestId, ConsentStatus.SUPERSEDED) }
        var newlyVerifiedGuardians = emptySet<String>()
        when (item.subject) {
            ConsentSubject.SHARE_GRANT -> {
                val proposed = checkNotNull(item.proposedGrant)
                val existing = data.grants().get(proposed.id)?.let { runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
                if (existing != null && !existing.active) {
                    // a revoked grant is never revived by a late approval
                    setStatus(item.requestId, ConsentStatus.SUPERSEDED)
                    return stale
                }
                data.grants().upsert(app.pulse4.android.data.GrantRow(proposed.id, !proposed.active, json.encodeToString(ShareGrant.serializer(), proposed)))
                // Audit 2026-12 (7): the approval replaced an active grant in place; what the new terms no longer
                // cover is withdrawn (deferred: this runs inside the receive transaction).
                if (existing != null && existing.active && existing != proposed) {
                    onGrantReplaced(proposed.id, existing.fields != proposed.fields || existing.sources != proposed.sources)
                }
                // Review B-V02: the approved profile replaces the other grants it was made from.
                replacedOnApproval(item.requestId).forEach { revokeGrantHook(it, nowMs, RevocationReason.OWNER) }
            }
            ConsentSubject.CIRCLE_MEMBERSHIP -> circles.onApproved(self, item, nowMs)
            ConsentSubject.GUARDIAN_ADD -> newlyVerifiedGuardians = finalizeAwaitingLinksReturningGuardians(self, nowMs)
        }
        val otherGuardians = verifiedGuardianIds(self) - author - newlyVerifiedGuardians
        emitConsentSync(self, otherGuardians, listOf(ConsentRecord(item.request, ConsentStatus.APPROVED, dec)), nowMs)
        return applied
    }

    /** Review B-V02: grants that the grant asked for in [requestId] replaces; revoked when the approval arrives. */
    fun replaceOnApproval(requestId: String, grantIds: List<String>) {
        if (grantIds.isEmpty()) return
        data.pendingRequests().upsert(
            PendingRequestRow(
                id = "grant-replace-$requestId", kind = "GRANT_REPLACE", fromId = selfIdProvider(), toId = requestId,
                status = "PENDING", createdAtMs = System.currentTimeMillis(),
                json = json.encodeToString(ListSerializer(String.serializer()), grantIds),
            ),
        )
    }

    private fun replacedOnApproval(requestId: String): List<String> {
        val row = data.pendingRequests().get("grant-replace-$requestId")?.takeIf { it.status == "PENDING" } ?: return emptyList()
        data.pendingRequests().upsert(row.copy(status = "ACCEPTED"))
        return runCatchingCancellable {
            json.decodeFromString(ListSerializer(String.serializer()), row.json)
        }.getOrDefault(emptyList())
    }

    internal fun circleSnapshotId(requestId: String) = "circle-invite-snap-$requestId"

    fun inviteId(circleId: String) = "circle-invite-$circleId"

    fun circleInvites(): List<CircleInvite> =
        data.pendingRequests().pendingNow().filter { it.kind == CircleConsentGate.KIND_INVITE }.mapNotNull { r ->
            runCatchingCancellable { CircleInvite(json.decodeFromString(Group.serializer(), r.json), r.fromId) }.getOrNull()
        }

    fun onRevocation(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val rev = runCatchingCancellable { json.decodeFromString(GuardianRevocation.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        // Review B-02: nobody revokes an adult's sharing. After the age release a former guardian has no power left.
        if (age.state == AgeState.ADULT) return stale
        val records = verifiedChildRecords(self)
        val check = GuardianConsentPolicy.verifyRevocation(
            self, author, rev, records, links(), arrivingVerifierFor, narrowingRecords = rawChildRecords(),
        )
        when (check) {
            ConsentCheck.OK -> Unit
            ConsentCheck.NOT_APPROVED -> return stale
            else -> return failure(check)
        }
        // Review B-04: the guardian revokes the permission; when the version it knows was replaced by a newer one
        // (approved by the other guardian meanwhile), the newer one ends.
        val item = checkNotNull(GuardianConsentPolicy.revocationTarget(rev, rawChildRecords())?.let { item(it.request.requestId) })
        setStatus(item.requestId, ConsentStatus.REVOKED, decidedAtMs = nowMs)
        // Ninth audit (28): a revocation ends the permission, not one version of it. A newer request for the same
        // sharing or circle that still waited (asked after a change) used to stay open, so the other guardian's late
        // "yes" to it, perhaps signed before the revocation, became the newest approval and undid the revocation.
        // Whatever still waits for this subject is void now, and the guardians are told.
        voidWaitingAfterRevocation(self, item, nowMs)
        when (item.subject) {
            ConsentSubject.SHARE_GRANT -> revokeGrantHook(item.subjectId, nowMs, RevocationReason.GUARDIAN_REVOKED)
            ConsentSubject.CIRCLE_MEMBERSHIP -> leaveCircleForced(self, item.subjectId, nowMs, RevocationReason.GUARDIAN_REVOKED)
            // Unreachable: verifyRevocation rejects GUARDIAN_ADD (a guardian is never removed by another guardian).
            ConsentSubject.GUARDIAN_ADD -> Unit
        }
        // The revoking guardian is told too when another version ended than the one it named.
        val tell = verifiedGuardianIds(self) - (if (item.requestId == rev.requestId) setOf(author) else emptySet())
        // Audit 9 (24): the revocation goes along, so that the other guardians do not have to take this phone's word.
        emitConsentSync(self, tell, listOf(ConsentRecord(item.request, ConsentStatus.REVOKED, item.decision, revocation = rev)), nowMs)
        return applied
    }

    private fun voidWaitingAfterRevocation(self: String, revoked: ConsentItem, nowMs: Long) = when (revoked.subject) {
        ConsentSubject.CIRCLE_MEMBERSHIP -> withdrawCircleRequests(self, revoked.subjectId, nowMs)
        ConsentSubject.SHARE_GRANT ->
            supersedeAndTell(self, childSubjectItems(ConsentSubject.SHARE_GRANT, revoked.subjectId).filter { it.status == ConsentStatus.PENDING }, nowMs)
        ConsentSubject.GUARDIAN_ADD -> Unit
    }

    fun onAgeRelease(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val rel = runCatchingCancellable { json.decodeFromString(GuardianAgeRelease.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        return when (val out = age.applyRelease(self, author, rel, links(), verifiedChildRecords(self), nowMs, arrivingVerifierFor)) {
            // The release's follow-up (links between adults, pending guardian links withdrawn: audit 2026-12 (6),
            // open requests void, guardians told) lives in [AgeReleaseEffects.afterRelease].
            is app.pulse4.sharing.ReleaseOutcome.Released -> applied.also { ageRelease.afterRelease(self, rel, nowMs) }
            is app.pulse4.sharing.ReleaseOutcome.Rejected -> when (out.reason) {
                // Already an adult: the guardian's phone still has to learn it ([AgeReleaseEffects.alreadyReleased]).
                app.pulse4.sharing.ReleaseRejection.NOT_MINOR ->
                    stale.also { if (age.state == AgeState.ADULT) ageRelease.alreadyReleased(self, author, rel, nowMs) }
                app.pulse4.sharing.ReleaseRejection.NONCE_REUSED -> stale
                app.pulse4.sharing.ReleaseRejection.EXPIRED ->
                    app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.EXPIRED)
                app.pulse4.sharing.ReleaseRejection.UNSUPPORTED_SCHEMA, app.pulse4.sharing.ReleaseRejection.INVALID_VALIDITY,
                app.pulse4.sharing.ReleaseRejection.BAD_NONCE ->
                    app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
                else -> app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
            }
        }
    }

    /**
     * Audit 2026-12 (6): after a guardian released this user to ADULT, no link that is still on its way may verify
     * later and put the user back under a new guardian's MINOR lock. The user's own pending child requests and the
     * links accepted on the child side that wait for a GUARDIAN_ADD approval are withdrawn (the other side is told).
     */
    internal fun withdrawOwnPendingGuardianLinks(self: String, nowMs: Long) {
        val awaiting = data.pendingRequests().allNow()
            .filter { it.kind == "GUARDIAN_LINK_AWAITING_ADD" && it.status == "AWAITING" }
            .mapNotNull { runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), it.json).id }.getOrNull() }
            .toSet()
        links()
            .filter { it.childId == self && it.status == FamilyLinkStatus.PENDING && (it.initiator == self || it.id in awaiting) }
            .forEach { removeLinkLocally(self, it, nowMs, notifyCounterparty = true) }
    }

    // ------------------------------------------------------------------ circles

    /**
     * The guardian took the membership back: every grant to the circle is revoked and the child leaves it
     * ([CircleConsentGate.leaveForced]: a plain member tells the admins, an admin hands the circle on).
     */
    fun leaveCircleForced(self: String, circleId: String, nowMs: Long, reason: RevocationReason) {
        data.grants().allNow()
            .mapNotNull { runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
            .filter { it.ownerId == self && it.active && it.groupId == circleId }
            .forEach { revokeGrantHook(it.id, nowMs, reason) }
        circles.leaveForced(self, circleId, nowMs)
    }

    // ------------------------------------------------------------------ family links

    internal fun putLink(link: FamilyLink) =
        data.familyLinks().upsert(
            FamilyLinkRow(link.id, link.parentId, link.childId, link.status.name, link.version, json.encodeToString(FamilyLink.serializer(), link)),
        )

    private fun markerId(linkId: String) = "gadd-await-$linkId"

    private fun parkAwaitingGuardianAdd(accepted: FamilyLink, nowMs: Long) {
        data.pendingRequests().upsert(
            PendingRequestRow(
                id = markerId(accepted.id), kind = "GUARDIAN_LINK_AWAITING_ADD", fromId = accepted.parentId, toId = accepted.childId,
                status = "AWAITING", createdAtMs = nowMs, json = json.encodeToString(FamilyLink.serializer(), accepted),
            ),
        )
    }

    /** Child side: the link becomes VERIFIED (ever-verified flag, age ratchet). */
    private fun markChildLinkVerified(self: String, link: FamilyLink, nowMs: Long) {
        age.markGuardianLinkVerified()
        age.onLinkAccepted(link, self, nowMs)
    }

    /** Child: a link request was accepted by the other side; may it become VERIFIED right now? */
    fun childAcceptCheck(self: String, accepted: FamilyLink): ConsentCheck =
        GuardianConsentPolicy.canVerifyGuardianLink(accepted, self, links(), recordsForLink(self, accepted))

    /**
     * Re-checks links waiting for a GUARDIAN_ADD approval and verifies those that can now be. Child-initiated links
     * need nothing more; for parent-initiated ones the (so far withheld) acceptance is sent to the parent.
     */
    fun finalizeAwaitingLinks(self: String, nowMs: Long): Int =
        finalizeAwaitingLinksReturningGuardians(self, nowMs).size

    private fun finalizeAwaitingLinksReturningGuardians(self: String, nowMs: Long): Set<String> {
        val verifiedGuardians = LinkedHashSet<String>()
        for (marker in data.pendingRequests().allNow().filter { it.kind == "GUARDIAN_LINK_AWAITING_ADD" && it.status == "AWAITING" }) {
            val accepted = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), marker.json) }.getOrNull()
            val current = accepted?.let { data.familyLinks().get(it.id) }?.let { runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), it.json) }.getOrNull() }
            if (accepted == null || current == null || current.status != FamilyLinkStatus.PENDING || current.childId != self) {
                data.pendingRequests().upsert(marker.copy(status = "CANCELLED"))
                continue
            }
            // Audit 2026-12 (6): a released (ADULT) user is never verified as someone's child again.
            if (age.state == AgeState.ADULT) {
                removeLinkLocally(self, current, nowMs, notifyCounterparty = true)
                continue
            }
            if (childAcceptCheck(self, accepted) != ConsentCheck.OK) continue
            val verified = current.copy(status = FamilyLinkStatus.VERIFIED, verifiedAtMs = verifiedStamp(current, nowMs), version = maxOf(accepted.version, current.version + 1))
            putLink(verified)
            markChildLinkVerified(self, verified, nowMs)
            data.pendingRequests().upsert(marker.copy(status = "DONE"))
            if (current.initiator != self) {
                emit(
                    self, current.parentId, Kinds.FAMILY_LINK_RESPONSE, "family_link", verified.id, verified.version,
                    json.encodeToString(FamilyLink.serializer(), verified), nowMs,
                )
            }
            syncApprovedConsentsToGuardian(self, verified.parentId, nowMs)
            verifiedGuardians += verified.parentId
        }
        return verifiedGuardians
    }

    /** Kontakt předaný někým jiným, jehož kontrolní kód uživatel ještě neporovnal, se do rodiny vzít nedá. */
    fun isUnchecked(id: String): Boolean = data.contacts().get(id)?.unchecked == true

    fun sendChildFamilyLinkRequest(parent: ContactRow, nowMs: Long): Result<FamilyLink> {
        if (isUnchecked(parent.identity)) return Result.failure(IllegalStateException(UNCHECKED_CONTACT))
        val self = selfIdProvider()
        if (age.state != AgeState.MINOR) return Result.failure(IllegalStateException(tr(
            "Žádost o zástupce může poslat jen účet nezletilého.",
            "Only a minor's account can send a guardian request.",
        )))
        if (contactEd25519Key(parent) == null) return Result.failure(IllegalArgumentException(tr(
            "Klíč kontaktu neodpovídá jeho identitě.",
            "The contact's key does not match their identity.",
        )))
        if (parent.identity == self) return Result.failure(IllegalArgumentException(tr("Nelze požádat sám sebe.", "You cannot send a request to yourself.")))
        return data.inTransaction {
            val existing = links().firstOrNull {
                it.childId == self && it.parentId == parent.identity &&
                    (it.status == FamilyLinkStatus.PENDING || it.status == FamilyLinkStatus.VERIFIED)
            }
            if (existing != null) {
                if (existing.status == FamilyLinkStatus.VERIFIED) {
                    return@inTransaction Result.failure(IllegalStateException(tr("Tento zástupce už je propojen.", "This guardian is already linked.")))
                }
                if (existing.initiator == self) return@inTransaction Result.success(existing)
            }
            val guardians = verifiedGuardianIds(self)
            if (guardians.size >= GuardianConsentPolicy.MAX_GUARDIANS) {
                return@inTransaction Result.failure(IllegalStateException(tr("Dosažen maximální počet zástupců.", "The maximum number of guardians has been reached.")))
            }
            val link = FamilyLinkPolicy.createChildRequest(newId(), parent.identity, self, nowMs)
            putLink(link)
            emitFamilyLinkRequest(self, link, nowMs)
            if (guardians.isNotEmpty()) requestGuardianAdd(parent, nowMs, link.id)
            Result.success(link)
        }
    }

    /** Accept / reject a pending incoming link request (the counterparty of the initiator). */
    fun respondFamilyLink(linkId: String, accept: Boolean, nowMs: Long): FamilyLink? {
        val row = data.familyLinks().get(linkId) ?: return null
        val link = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), row.json) }.getOrNull() ?: return null
        val self = selfIdProvider()
        if (accept && isUnchecked(link.initiator)) return null
        val updated = runCatchingCancellable { FamilyLinkPolicy.respond(link, self, accept, nowMs) }.getOrNull()
            ?.let { if (it.verifiedAtMs != null) it.copy(verifiedAtMs = verifiedStamp(it, nowMs)) else it }
            ?: return null
        val wasAdult = age.state == AgeState.ADULT
        return data.inTransaction {
            if (accept && self == link.childId && link.childAgeProfile == AgeProfile.MINOR) {
                // The child accepts a guardian link: the first guardian needs nothing, a further one needs GUARDIAN_ADD.
                when (childAcceptCheck(self, updated)) {
                    ConsentCheck.OK -> Unit
                    ConsentCheck.GUARDIAN_ADD_MISSING -> {
                        parkAwaitingGuardianAdd(updated, nowMs)
                        data.contacts().get(link.parentId)?.let { requestGuardianAdd(it, nowMs, updated.id) }
                        markPendingLinkInbox(linkId, "ACCEPTED")
                        return@inTransaction link
                    }
                    else -> return@inTransaction null
                }
                markChildLinkVerified(self, updated, nowMs)
            }
            putLink(updated)
            markPendingLinkInbox(linkId, if (accept) "ACCEPTED" else "REJECTED")
            if (!accept && self == updated.childId) {
                data.pendingRequests().get(markerId(updated.id))?.let { data.pendingRequests().upsert(it.copy(status = "CANCELLED")) }
                retireGuardianAddFor(self, updated.parentId, updated.id, nowMs)
            }
            emit(
                self, link.initiator, Kinds.FAMILY_LINK_RESPONSE, "family_link", updated.id, updated.version,
                json.encodeToString(FamilyLink.serializer(), updated), nowMs,
            )
            if (accept && self == link.childId && link.childAgeProfile == AgeProfile.MINOR) {
                syncApprovedConsentsToGuardian(self, updated.parentId, nowMs)
                // one millisecond later: the acceptance has to reach the parent before the requests do
                if (wasAdult) requestApprovalsForExisting(self, nowMs + 1)
            }
            updated
        }
    }

    /**
     * Review B-14: an adult device that accepted a parent's link is a minor from now on, and everything it already
     * shares needs the guardian. The requests for its active grants and its circles are made at once, so the parent
     * gets them in one batch instead of the sharing just stopping without a word.
     */
    private fun requestApprovalsForExisting(self: String, nowMs: Long) {
        data.grants().allNow()
            .mapNotNull { runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
            .filter { it.ownerId == self && it.active }
            .forEach { requestGuardianConsent(it, nowMs) }
        data.grants().groupsNow()
            .mapNotNull { runCatchingCancellable { json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }
            .filter { self in it.members && !it.dissolved }
            .forEach { g ->
                val own = g.ownerId == self && self in g.effectiveAdmins
                requestCircleMembership(g, if (own) MembershipAction.CREATE else MembershipAction.JOIN, nowMs, null)
            }
    }

    /** Inbound FAMILY_LINK_REQUEST (either direction). */
    fun onFamilyLinkRequest(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val link = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        val normalized = FamilyLinkPolicy.acceptIncomingRequest(link, self, author)
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        // Audit 2026-12 (8): the link id keys a pending_request row next to the prefixed circle and marker rows. An id
        // in their namespace, or one that already keys a row of another kind, would overwrite (or later be
        // overwritten by) that row.
        val clash = data.pendingRequests().get(link.id)?.let { it.kind != "FAMILY_LINK_REQUEST" } == true
        if (clash || RESERVED_PENDING_PREFIXES.any { link.id.startsWith(it) } || link.id.isBlank() || link.id.length > 64) {
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        }
        val existingRow = data.familyLinks().get(link.id)
        if (existingRow == null) {
            // Audit 2026-12 (8): one open inbound request per pair, and a cap per author.
            val openFromAuthor = links().filter { it.status == FamilyLinkStatus.PENDING && it.initiator == author }
            if (openFromAuthor.any { it.parentId == normalized.parentId && it.childId == normalized.childId }) return stale
            if (openFromAuthor.size >= MAX_OPEN_INBOUND_LINKS_PER_AUTHOR) {
                return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
            }
        }
        if (existingRow != null) {
            val ex = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), existingRow.json) }.getOrNull()
            // SEC-2 / Audit M-10: nobody takes over an existing link by UUID; VERIFIED, REJECTED and REVOKED links are terminal.
            if (ex == null || ex.parentId != normalized.parentId || ex.childId != normalized.childId || ex.initiator != author) {
                return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
            }
            if (ex.status in setOf(FamilyLinkStatus.VERIFIED, FamilyLinkStatus.REJECTED, FamilyLinkStatus.REVOKED)) {
                return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
            }
            if (normalized.version <= existingRow.version) return stale
        }
        val json0 = json.encodeToString(FamilyLink.serializer(), normalized)
        putLink(normalized)
        data.pendingRequests().upsert(
            PendingRequestRow(
                id = normalized.id, kind = "FAMILY_LINK_REQUEST", fromId = author, toId = self,
                status = "PENDING", createdAtMs = nowMs, json = json0,
            ),
        )
        return applied
    }

    /** Inbound FAMILY_LINK_RESPONSE (to the initiator, from its counterparty). */
    fun onFamilyLinkResponse(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val link = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        if (link.status != FamilyLinkStatus.VERIFIED && link.status != FamilyLinkStatus.REJECTED) {
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        }
        val row = data.familyLinks().get(link.id)
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        val ex = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), row.json) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        if (ex.parentId != link.parentId || ex.childId != link.childId || ex.initiator != self ||
            !FamilyLinkPolicy.isValidRemoteResponse(ex, author)
        ) {
            remindAfterCancelAcceptRace(self, author, ex, link)
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        }
        if (link.version <= ex.version) return stale
        if (link.status == FamilyLinkStatus.REJECTED) {
            putLink(ex.copy(status = FamilyLinkStatus.REJECTED, version = link.version))
            data.pendingRequests().get(markerId(ex.id))?.let { data.pendingRequests().upsert(it.copy(status = "CANCELLED")) }
            if (self == ex.childId && ex.status != FamilyLinkStatus.VERIFIED) retireGuardianAddFor(self, ex.parentId, ex.id, nowMs)
            return applied
        }
        val verified = ex.copy(status = FamilyLinkStatus.VERIFIED, verifiedAtMs = verifiedStamp(ex, nowMs), version = link.version)
        if (self == ex.childId) {
            // Audit 2026-12 (6): a released (ADULT) user is never verified as someone's child again; the late
            // acceptance withdraws the link instead (not a rejection, so the withdrawal is kept and sent).
            if (age.state == AgeState.ADULT) {
                removeLinkLocally(self, ex, nowMs, notifyCounterparty = true)
                return applied
            }
            // Child-initiated link accepted by the parent: the child verifies it only when policy allows.
            when (childAcceptCheck(self, verified)) {
                ConsentCheck.OK -> Unit
                ConsentCheck.GUARDIAN_ADD_MISSING -> {
                    parkAwaitingGuardianAdd(verified, nowMs)
                    // Review B-06: the existing guardian has to be asked now; nobody did when the request went out.
                    data.contacts().get(ex.parentId)?.let { requestGuardianAdd(it, nowMs, ex.id) }
                    return applied
                }
                ConsentCheck.TOO_MANY_GUARDIANS -> {
                    if (!waitingSuccessor(ex.parentId)) {
                        return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
                    }
                    // Review B-05: kept until the succession retires the guardian it replaces; then asked for as usual.
                    parkAwaitingGuardianAdd(verified, nowMs)
                    return applied
                }
                else -> return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
            }
            markChildLinkVerified(self, verified, nowMs)
        }
        putLink(verified)
        if (self == ex.childId && verified.childAgeProfile == AgeProfile.MINOR) {
            syncApprovedConsentsToGuardian(self, verified.parentId, nowMs)
        }
        return applied
    }

    /**
     * A refused FAMILY_LINK_RESPONSE in the concurrent cancel/accept race: the child cancelled a PENDING link while
     * the parent simultaneously accepted it. Our revocation is said again so the parent converges to REVOKED even if
     * the earlier cancel was lost. Queued right in the handler it never went out: the refusal rolls the receive
     * transaction back, the queued message included. So it is noted and sent after the transaction
     * ([sendEndedLinkReminders]).
     */
    private fun remindAfterCancelAcceptRace(self: String, author: String, ex: FamilyLink, link: FamilyLink) {
        if (ex.status == FamilyLinkStatus.REVOKED &&
            ex.initiator == self &&
            self == ex.childId &&
            author == ex.parentId &&
            link.status == FamilyLinkStatus.VERIFIED &&
            link.version == ex.version
        ) {
            val alreadyQueued = data.outbox().heads().any {
                it.kind == Kinds.FAMILY_LINK_REVOKE && it.objectId == ex.id && it.recipient == ex.parentId && it.state in activeOutbox
            }
            if (!alreadyQueued) endedLinkReminders += ex.id to ex.parentId
        }
    }

    /**
     * Removes a link. A VERIFIED link can be removed only by its parent (a child cannot drop a guardian); a PENDING
     * one can be cancelled by its initiator or rejected by the counterparty. Sends `family.link.revoke` to the
     * other party and applies the consent fallout.
     */
    fun revokeFamilyLink(linkId: String, nowMs: Long): Result<FamilyLink> {
        val self = selfIdProvider()
        val link = links().firstOrNull { it.id == linkId } ?: return Result.failure(IllegalArgumentException(tr("Vazba nenalezena.", "Link not found.")))
        if (self != link.parentId && self != link.childId) return Result.failure(IllegalStateException(tr("Vazbu může odebrat jen jedna ze stran.", "Only one of the two sides can remove the link.")))
        if (link.status == FamilyLinkStatus.REVOKED) return Result.success(link)
        if (link.status == FamilyLinkStatus.REJECTED) return Result.failure(IllegalStateException(tr("Odmítnutou vazbu nelze odebrat.", "A declined link cannot be removed.")))
        // Review B-V08: the rule "only the parent ends a verified link" protects a minor's guardian links. An adult
        // device ends any of its links.
        if (!FamilyLinkPolicy.canRemove(link, self) && age.state != AgeState.ADULT) {
            return Result.failure(IllegalStateException(tr(
                "Potvrzenou vazbu na rodiče může odebrat jen rodič. Dítě může zrušit jen žádost, kterou rodič ještě nepřijal.",
                "Only the parent can remove a confirmed link to a parent. The child can cancel only a request the parent has not accepted yet.",
            )))
        }
        return Result.success(data.inTransaction { removeLinkLocally(self, link, nowMs, notifyCounterparty = true) })
    }

    /**
     * Review B-05: the end of a guardian succession on the child's phone ([app.pulse4.sharing.GuardianSuccessionPolicy])
     * retires the replaced guardian's link, with the ordinary fallout and notice. A separate entry: the rule that only
     * the parent ends a verified link ([revokeFamilyLink]) and the checks of a guardian's return stay as they are.
     */
    internal fun retireReplacedGuardian(self: String, link: FamilyLink, nowMs: Long): FamilyLink =
        data.inTransaction { removeLinkLocally(self, link, nowMs, notifyCounterparty = true) }

    /**
     * Tenth audit, follow-up to finding 4: on the phone of the guardian that a completed succession replaced, its own
     * link to the child ends (which one: [app.pulse4.sharing.GuardianSuccessionPolicy.linksEndedForReplaced]). The
     * child's phone retired the link already, so nothing is sent; on this side it is the ordinary end of a link: the
     * row stays as an ended one, the requests still to decide are void, what was decided stays. Called from the
     * handler of the child's notice, inside its transaction.
     *
     * A phone that became the child's guardian again by another link keeps supervising: then only the replaced
     * link's row ends, and what the child asked since stays to be decided. `true` = the supervision from this phone
     * is over.
     */
    internal fun endReplacedGuardianLink(self: String, link: FamilyLink, nowMs: Long): Boolean {
        val guardianAnew = links().any {
            it.id != link.id && it.parentId == self && it.childId == link.childId && it.status == FamilyLinkStatus.VERIFIED
        }
        if (!guardianAnew) {
            removeLinkLocally(self, link, nowMs, notifyCounterparty = false)
            return true
        }
        putLink(link.copy(status = FamilyLinkStatus.REVOKED, version = link.version + 1))
        markPendingLinkInbox(link.id, "REVOKED")
        return false
    }

    /**
     * Review B-05: the successor of the only guardian takes over as the founding guardian. Called once by the guardian
     * succession after its veto period, right before the replaced guardian's link is retired: the parked acceptance of
     * [linkId] waited for a `GUARDIAN_ADD` of exactly the guardian being replaced. No other caller and no other link:
     * a successor next to other guardians still needs their ordinary approval.
     */
    internal fun verifySuccessorLink(self: String, linkId: String, nowMs: Long): FamilyLink? {
        // A guardian link is verified on a minor's phone only: an adult is never put (back) under a guardian this way.
        val marker = data.pendingRequests().get(markerId(linkId))
            ?.takeIf { it.kind == "GUARDIAN_LINK_AWAITING_ADD" && it.status == "AWAITING" && it.toId == self && age.state == AgeState.MINOR }
        val accepted = marker?.let { runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), it.json) }.getOrNull() }
            ?.takeIf { it.childAgeProfile == AgeProfile.MINOR }
        val current = accepted?.let { a ->
            links().firstOrNull { it.id == linkId }?.takeIf {
                it.status == FamilyLinkStatus.PENDING && it.childId == self && it.parentId == a.parentId && it.childAgeProfile == AgeProfile.MINOR
            }
        }
        if (marker == null || accepted == null || current == null) return null
        val verified = current.copy(
            status = FamilyLinkStatus.VERIFIED, verifiedAtMs = verifiedStamp(current, nowMs), version = maxOf(accepted.version, current.version + 1),
        )
        putLink(verified)
        markChildLinkVerified(self, verified, nowMs)
        data.pendingRequests().upsert(marker.copy(status = "DONE"))
        if (current.initiator != self) {
            emit(
                self, current.parentId, Kinds.FAMILY_LINK_RESPONSE, "family_link", verified.id, verified.version,
                json.encodeToString(FamilyLink.serializer(), verified), nowMs,
            )
        }
        return verified
    }

    /** Review B-05: whether the counterparty of [linkId] accepted it and only the guardian's approval is missing. */
    internal fun isAcceptanceParked(linkId: String): Boolean =
        data.pendingRequests().get(markerId(linkId))?.let { it.kind == "GUARDIAN_LINK_AWAITING_ADD" && it.status == "AWAITING" } == true

    /** Inbound `family.link.revoke`: only the other party may remove it; a child cannot remove a VERIFIED link. */
    fun onFamilyLinkRevoke(self: String, author: String, payload: String, nowMs: Long): app.pulse4.sync.HandlerResult {
        val msg = runCatchingCancellable { json.decodeFromString(FamilyLink.serializer(), payload) }.getOrNull()
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        if (msg.status != FamilyLinkStatus.REVOKED) return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.INVALID_PAYLOAD)
        val all = links()
        val ex = all.firstOrNull { it.id == msg.id }
            ?: return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        if (ex.status == FamilyLinkStatus.REVOKED) return stale
        if (ex.status == FamilyLinkStatus.REJECTED) return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        val isCancelAcceptRace = isConcurrentCancelAcceptRace(self, author, ex, msg) || isCancelOfNeverVerified(self, author, ex, msg)
        if (!isCancelAcceptRace &&
            (!FamilyLinkPolicy.isValidRemoteRevoke(ex, author, self) || !FamilyLinkPolicy.isValidLinkRemoval(ex, author, all, emptyList()))
        ) {
            return app.pulse4.sync.HandlerResult.Rejected(app.pulse4.sync.RejectReason.NOT_PERMITTED)
        }
        if (isCancelAcceptRace) {
            // The acceptance that crossed the child's cancellation must not go out any more, in whatever state it can
            // still leave the phone from.
            outbox.cancelWhere { it.kind == Kinds.FAMILY_LINK_RESPONSE && it.objectId == ex.id && it.recipient == ex.childId }
        }
        removeLinkLocally(self, ex, nowMs, notifyCounterparty = false)
        return applied
    }

    /**
     * Detects the exact concurrent race where the child cancelled its own PENDING link request (`v -> v+1`)
     * while the parent simultaneously accepted it (`v -> v+1`) before the child ever received/ACKed the parent's
     * acceptance. Never fires after the child has ACKed `FAMILY_LINK_RESPONSE` or sent any consent traffic under
     * this link, preserving the invariant that a child can never drop a verified guardian.
     */
    private fun isConcurrentCancelAcceptRace(
        self: String,
        author: String,
        ex: FamilyLink,
        msg: FamilyLink,
    ): Boolean {
        if (ex.status != FamilyLinkStatus.VERIFIED) return false
        if (self != ex.parentId || author != ex.childId || ex.initiator != ex.childId) return false
        if (msg.version != ex.version) return false
        val responses = data.outbox().heads().filter {
            it.kind == Kinds.FAMILY_LINK_RESPONSE && it.objectId == ex.id && it.recipient == ex.childId
        }
        if (responses.isEmpty() || responses.any { it.state == DeliveryState.ACKED.name }) return false
        if (items(ConsentRole.GUARDIAN_IN).any { it.linkId == ex.id }) return false
        return true
    }

    /**
     * Review B-06: the child cancels its own request that this parent had accepted but the child never verified (it
     * waited for the existing guardian). The child's copy carries no verification time and nothing was ever asked
     * or synced under the link, so the parent's phone lets it go instead of keeping a "verified" child for good.
     */
    private fun isCancelOfNeverVerified(self: String, author: String, ex: FamilyLink, msg: FamilyLink): Boolean =
        ex.status == FamilyLinkStatus.VERIFIED && self == ex.parentId && author == ex.childId && ex.initiator == ex.childId &&
            msg.verifiedAtMs == null && items(ConsentRole.GUARDIAN_IN).none { it.linkId == ex.id }

    private fun removeLinkLocally(self: String, link: FamilyLink, nowMs: Long, notifyCounterparty: Boolean): FamilyLink {
        val wasVerified = link.status == FamilyLinkStatus.VERIFIED
        val removed = link.copy(status = FamilyLinkStatus.REVOKED, version = link.version + 1)
        putLink(removed)
        markPendingLinkInbox(link.id, "REVOKED")
        data.pendingRequests().get(markerId(link.id))?.let { data.pendingRequests().upsert(it.copy(status = "CANCELLED")) }
        if (notifyCounterparty) emitLinkRevoke(self, removed.counterpartyOf(self), removed, nowMs)
        if (self == removed.childId) {
            if (wasVerified) {
                // Review B-02: for an adult the end of a link is bookkeeping; none of its sharing depends on a guardian.
                if (age.state != AgeState.ADULT) applyChildLinkRemovalFallout(self, removed, nowMs)
            } else {
                // Audit 2026-12 (5): the approval asked for this link ends with it.
                retireGuardianAddFor(self, removed.parentId, removed.id, nowMs)
            }
            cancelQueuedRequestMessages(emptySet(), recipient = removed.parentId)
        } else {
            // guardian side: its own undecided rows for this child are void
            items(ConsentRole.GUARDIAN_IN)
                .filter { it.request.childId == removed.childId && it.status == ConsentStatus.PENDING }
                .forEach { setStatus(it.requestId, ConsentStatus.REVOKED) }
            // Review B-V05 + audit 2026-12 (8): one hook, fired once the last verified link to this child is gone.
            val stillLinked = links().any { it.id != removed.id && it.parentId == self && it.childId == removed.childId && it.status == FamilyLinkStatus.VERIFIED }
            if (wasVerified && !stillLinked) onChildLinkEnded(removed.childId)
        }
        return removed
    }

    private fun applyChildLinkRemovalFallout(self: String, removed: FamilyLink, nowMs: Long) {
        val all = links().map { if (it.id == removed.id) removed else it }
        // Raw records: an approval whose signer contact is currently absent must be revoked too (audit 2026-12),
        // otherwise it becomes effective again once that contact is re-added.
        val records = rawChildRecords()
        val affected = FamilyLinkPolicy.consentsAffectedByLinkRemoval(removed, all, records)
        val raw = items(ConsentRole.CHILD_OUT).associateBy { it.requestId }
        for (rec in affected) {
            val item = raw[rec.request.requestId] ?: continue
            val wasApproved = item.status == ConsentStatus.APPROVED
            setStatus(item.requestId, ConsentStatus.REVOKED)
            if (!wasApproved) continue
            when (item.subject) {
                ConsentSubject.SHARE_GRANT -> revokeGrantHook(item.subjectId, nowMs, RevocationReason.GUARDIAN_LINK_REMOVED)
                ConsentSubject.CIRCLE_MEMBERSHIP -> leaveCircleForced(self, item.subjectId, nowMs, RevocationReason.GUARDIAN_LINK_REMOVED)
                ConsentSubject.GUARDIAN_ADD -> Unit
            }
        }
        cancelQueuedRequestMessages(affected.filter { it.status == ConsentStatus.PENDING }.map { it.request.requestId }.toSet())
    }

    private companion object {
        const val REEMIT_PAUSE_MS = 60L * 60 * 1000
        const val MAX_REFUSED_SENDS = 3

        /** How many ended links with one child are said again at once ([remindOfEndedLink]); the newest ones. */
        const val MAX_ENDED_LINK_REMINDERS = 3
        const val UNUSED_DECISION_WINDOW_MS = 30L * 24 * 3600 * 1000

        /** Audit 2026-12-23 (10, finding 28): open consent questions one child's phone can have with this guardian. */
        const val MAX_PENDING_REQUESTS_PER_CHILD = 50
    }
}

/** Audit 2026-12 (8): open inbound family-link requests kept per author. */
internal const val MAX_OPEN_INBOUND_LINKS_PER_AUTHOR = 3

/**
 * Audit 2026-12 (8): id prefixes of the non-family-link rows in pending_request. A family-link request with such an
 * id is refused, so it can never overwrite or pose as one of them ("circle-invite-" also covers "circle-invite-snap-").
 * With the rows of batch 2: an invitation to a circle that waits for an adult ([CircleInvitations.rowId]) and the
 * notice about new members of a child's circle on the guardian's phone ([CircleGuardianNotices.rowId]).
 */
internal val RESERVED_PENDING_PREFIXES = listOf(
    "circle-invite-", "circle-proposal-", "grant-replace-", "gadd-await-", "handover-", "circle-join-", "circle-members-",
)
