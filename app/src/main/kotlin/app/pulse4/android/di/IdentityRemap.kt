package app.pulse4.android.di

import app.pulse4.android.data.AgeProfileManager
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleCharterStore
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.IdentityAliasStore
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.groupJsonAuthor
import app.pulse4.android.data.groupJsonOp
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.android.data.groupRowWithOp
import app.pulse4.android.notify.FAMILY_LINK_ROW
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.android.ui.CircleDrafts
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfileRecord
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.Pairing
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.Wire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One identity replaced by another; the keys are known for a signed rotation, for the own identity and after pairing. */
internal data class IdentityChange(
    val oldId: String,
    val newId: String,
    val oldPublicKeyB64: String? = null,
    val newPublicKeyB64: String? = null,
) {
    init {
        require(oldId.isNotBlank() && newId.isNotBlank() && oldId != newId) { "Invalid identity change" }
    }

    /** Exact string replacements inside stored JSON: the id, and the public key where a structure keeps it. */
    val replacements: Map<String, String> = buildMap {
        put(oldId, newId)
        if (!oldPublicKeyB64.isNullOrBlank() && !newPublicKeyB64.isNullOrBlank()) put(oldPublicKeyB64, newPublicKeyB64)
    }
}

/** What happens to the circles that name the old id. */
internal enum class GroupRemap {
    /** Every circle (all members apply the same signed change, so the copies stay equal). */
    ALL,

    /** Only circles this device administers; the caller broadcasts them with a higher version. */
    ADMINISTERED,

    NONE,
}

/** What happens to the evidence of what was sent to the old id. */
internal enum class LedgerRemap {
    /** Moved to the new id and marked for resending: the new identity may have lost its copy (a new phone). */
    MOVE_AND_RESET,

    /**
     * Moved as it is: the new identity holds what the old one held (a key rotated on the same phone). The planner's
     * record of when the contact was paired moves too, so the planner does not take the new id for a new pairing.
     */
    MOVE,
}

/** The reach of one remap. Guardian consent rows are never part of it (they are signed). */
internal data class RemapScope(
    val groups: GroupRemap = GroupRemap.ALL,
    val familyLinks: Boolean = true,
    val ledger: LedgerRemap = LedgerRemap.MOVE_AND_RESET,
    /** The changed identity is this device's own: also the author of queued messages changes. */
    val ownIdentity: Boolean = false,
) {
    companion object {
        /** A verified signed rotation of a contact: everything moves, both sides apply the same change. */
        val SIGNED = RemapScope(ledger = LedgerRemap.MOVE)

        /** This device's own rotation: everything moves, nothing needs to be sent again. */
        val OWN = RemapScope(ledger = LedgerRemap.MOVE, ownIdentity = true)

        /** "This is the new identity of X", confirmed in person: family links stay, only own circles change. */
        val IN_PERSON = RemapScope(groups = GroupRemap.ADMINISTERED, familyLinks = false)
    }
}

/** A circle this device administers, before and after the remap (the caller broadcasts it with a higher version). */
internal data class AdministeredChange(val before: Group, val after: Group)

/**
 * Counts per table, the circles this device administers that changed, the grants that changed and the settings keys
 * written directly in the database (the caller drops them from the [app.pulse4.android.data.Settings] cache).
 */
internal data class RemapReport(
    val counts: Map<String, Int>,
    val administered: List<AdministeredChange>,
    val changedGrantIds: Set<String>,
    val settingKeys: Set<String> = emptySet(),
) {
    val administeredGroups: List<Group> get() = administered.map { it.after }
    val total: Int get() = counts.values.sum()
}

/**
 * The keys of this device's own change of identity ([RemapScope.ownIdentity]): what only the old key can still sign
 * (the hand-over of an admin role in a circle's signed history, [CircleCharterHandover]) and what the new one signs.
 */
internal class RemapSigners(val old: (ByteArray) -> ByteArray, val new: (ByteArray) -> ByteArray)

/**
 * Review I-01 / G-01 / B-05: replaces an identity id by another everywhere this device keeps it, in one transaction.
 *
 * Tables and settings keys covered, in the order of [STEPS]:
 * - `contact`: the old row is merged into the new id (key of the new identity, display name of the old row, the
 *   earlier verification time); a new row is created from the old one when the new identity was not paired yet.
 * - `share_grant`: owner and recipients (every id in the grant JSON).
 * - `grp`: every id in the circle JSON (owner, admin and admins, members, invited, a pending admin handover, an
 *   admin claim and the stored author `_receivedFrom`). In the circle's history (review B-03) the old identity
 *   leaves once more where it was a member or an admin, and the new one goes on with the counts of removals and
 *   demotions the old one had, so that devices which could not follow the change still take the old identity out
 *   when the admin's copy reaches them. A change recorded with a local copy (`_op`) becomes "nothing changed",
 *   because it describes a copy that no longer exists. With [GroupRemap.ADMINISTERED] only circles this device
 *   administers, which are returned for a broadcast with a higher version.
 * - `family_link`: parent/child columns and every id in the link JSON (only with [RemapScope.familyLinks]).
 * - `pending_request`: from/to columns and every id in the JSON (requests and notices of a family link only with
 *   family links); a row whose id names the identity (an invitation to a circle, a notice about a child's circle)
 *   moves to the id of the new identity.
 * - `plan_revision`, `proposal`: owner, author and athlete ids in the plan JSON.
 * - `outbox`: open messages to the old id are addressed to the new one and queued again; their payload ids are
 *   remapped unless the payload is signed (guardian consent and identity messages stay as they are). With the own
 *   identity the author changes too and signed messages of the old key are cancelled. Projection messages are
 *   cancelled when the ledger is reset (the planner sends them again). Messages that wait for the recipient's app
 *   to be updated (review I-09) follow the same rules and keep waiting.
 * - `received_object`, `received_tombstone`: author (the higher version wins on a clash) and ids in the payload.
 * - `receipt`: author and the author-scoped receipt key.
 * - `delivered_key`, `sent_projection`: recipient; with [LedgerRemap.MOVE_AND_RESET] shared rows are marked RESET.
 * - `setting`: `childRecipientIdentity`, `share.recipientSilence`, `share.snapshotServed`, `consent.pendingRevokes`,
 *   `consent.legacyCircleBindings` (with groups), `share.planner.state` (with [LedgerRemap.MOVE]), `ageProfile.v2`
 *   guardian lock and `family.child_withings_uid.<id>` (with family links).
 * - `circles.memberKeys` ([CircleMemberKeys]): the key an admin passed on for the old identity moves to the new one
 *   when the change names its new key (a signed rotation); otherwise it is dropped and an admin passes the new
 *   key on. The admin that vouched for a key follows its new id.
 * - `peer.capabilities` (review I-09): what the old identity announced moves with it when the app behind it stays
 *   the same ([LedgerRemap.MOVE]); otherwise it is forgotten and exchanged again.
 * - `connection.contactMailboxes`: the mailboxes of the old identity move when the app behind it stays the same,
 *   otherwise they are forgotten; the own list is sent to the new identity again ([ContactMailboxService.remap]).
 * - `connection.contactServers`: the relay server agreed with the old identity stays agreed with the new one, an open
 *   offer ends ([ContactServerService.remap]).
 * - `connection.introductions`: an open introduction of the old identity ends, the rest follows ([IntroductionService.remap]).
 * - `circles.goals`, `circles.sharing`: the admin who set a circle's goal or what it asks for follows its new id and
 *   the new identity gets it again ([CircleNoteType.remap]).
 * - `circles.praises`: praise given to the old identity stays given to the new one; what is still on its way follows
 *   through the outbox ([PraiseService.remap]).
 * - `circles.charters` (sixth audit, 2): signed, never rewritten. With the own identity the old key signs the role
 *   over to the new identity ([CircleCharterHandover]); it is the last thing only that key can do.
 * - `guardian_consent`: never rewritten; the caller records an [app.pulse4.sharing.IdentityAlias] with the old key.
 *
 * A signed circle history that travels inside other JSON (a parked invitation, a queued membership update) is never
 * rewritten either ([JsonIds.OPAQUE_KEYS]). Settings that name people but are left alone on purpose are listed in
 * [NOT_REMAPPED_SETTING_KEYS] with the reason; so are the notes about sharing that hold grant ids only (which
 * recipients to check again, which narrowed sharing still has to be cleaned up).
 *
 * Further steps (e.g. new circle tables) are added to [STEPS]; each gets the same [Ctx].
 */
internal class IdentityRemap(private val db: AppDatabase) {
    internal class Ctx(
        val db: AppDatabase,
        val change: IdentityChange,
        val scope: RemapScope,
        val selfId: String,
        val nowMs: Long,
        val signers: RemapSigners? = null,
    ) {
        val administered = ArrayList<AdministeredChange>()
        val changedGrants = LinkedHashSet<String>()
        val settingKeys = LinkedHashSet<String>()
        fun json(raw: String): String = JsonIds.remap(raw, change.replacements)

        fun after(id: String): String = if (id == change.oldId) change.newId else id

        fun writeSetting(key: String, value: String) {
            db.settings().put(SettingRow(key, value))
            settingKeys += key
        }
    }

    internal fun interface Step {
        fun run(ctx: Ctx): Int
    }

    /**
     * [signers] only with this device's own change ([RemapScope.ownIdentity]): without them the signed history of
     * the circles it administers cannot be handed over to the new identity.
     */
    fun apply(change: IdentityChange, scope: RemapScope, selfId: String, nowMs: Long, signers: RemapSigners? = null): RemapReport {
        val ctx = Ctx(db, change, scope, selfId, nowMs, signers)
        val counts = LinkedHashMap<String, Int>()
        db.runInTransaction {
            for ((name, step) in STEPS) counts[name] = step.run(ctx)
        }
        return RemapReport(counts, ctx.administered.toList(), ctx.changedGrants.toSet(), ctx.settingKeys.toSet())
    }

    /** One function per remapped table ([STEPS]). */
    @Suppress("TooManyFunctions")
    internal companion object {
        private val SIGNED_PREFIXES = listOf("guardian.", "identity.")
        private val OPEN = setOf(
            DeliveryState.QUEUED.name, DeliveryState.HANDED_TO_TRANSPORT.name, DeliveryState.STORED_IN_PROPAGATION.name,
        )

        /**
         * `pending_request` rows that belong to a family link: they stay with the link when it stays
         * ([RemapScope.familyLinks]). The request for a link, the marker of a link that waits for a guardian's
         * approval, and what a child told its guardian about a circle.
         */
        val FAMILY_REQUEST_KINDS = setOf("GUARDIAN_LINK_AWAITING_ADD", FAMILY_LINK_ROW, CircleGuardianNotices.KIND)
        const val CHILD_RECIPIENT_KEY = "childRecipientIdentity"
        const val WITHINGS_CHILD_PREFIX = "family.child_withings_uid."
        val JSON_SETTING_KEYS = listOf("share.recipientSilence", "share.snapshotServed", "consent.pendingRevokes") +
            FamilyContinuityService.REMAPPED_KEYS
        const val LEGACY_CIRCLE_BINDINGS_KEY = "consent.legacyCircleBindings"
        const val AGE_PROFILE_KEY = "ageProfile.v2"
        const val PLANNER_STATE_KEY = "share.planner.state"

        /** Settings a step of its own rewrites (not through the generic JSON walk of [JSON_SETTING_KEYS]). */
        val STRUCTURED_SETTING_KEYS = listOf(
            CircleMemberKeys.KEY, PeerCapabilityExchange.KEY, CircleCharterStore.KEY, ContactMailboxService.KEY, ContactServerService.KEY,
            CircleGoalService.KEY, CircleSharingService.KEY, IntroductionService.KEY, PraiseService.KEY,
        )

        /**
         * Settings that name people or circles and are left alone on purpose, each with the reason. A setting that
         * holds an identity belongs here, to [STRUCTURED_SETTING_KEYS] or to the keys the settings step walks
         * through; `IdentityRemapBatch2Test` lists them by name and checks that the ones here stay as they are.
         */
        val NOT_REMAPPED_SETTING_KEYS: Map<String, String> = mapOf(
            IncomingRequestNotifier.KEY_SHOWN to "the labels must match the notifications that are posted: the old one is " +
                "taken down and the request is announced under its new label",
            ContactPairingService.KEY to "requests of people who are no contacts; nobody who is no contact can announce a new key",
            ContactPairingService.KEY_INVITE to "a random token of this phone's own pairing code, no identity in it",
            CircleKeyring.KEYS_SENT_KEY to "digests by circle id; a changed member changes the digest and the keys go out again",
            CircleSuccessionService.TAKEOVERS_KEY to "dates by circle id, no identity",
            CircleSuccessionService.PROMPT_DISMISSED_KEY to "circle ids only",
            CircleDrafts.KEY to "dialog and circle ids only",
            CircleSharingService.LOCAL_KEY to "circle ids and this user's own choice of data only",
            RecipientRecheck.KEY to "grant ids only",
            "consent.pendingNarrowings" to "grant ids only",
            "consent.pendingNarrowingsContent" to "grant ids only",
            AgeProfileManager.KEY_CO_GUARDIAN_EVIDENCE to "signed decisions by request id and public keys by the id that derives from " +
                "them; like the consent rows they belong to, what was signed is never rewritten",
            PendingContactRemovals.KEY to "contacts that were removed and are being cleaned up; they are no contacts any more, " +
                "and what is still queued for them follows through the outbox",
            IdentityAliasStore.KEY to "the record of the changes themselves; the caller adds to it",
            IdentityService.ROTATION_KEY to "the record of this phone's own rotation, which names both ids on purpose",
            IdentityTransfer.KEY_HANDED_OVER to "a date", IdentityTransfer.KEY_MOVE_SAVED to "a date",
            IdentityTransfer.KEY_TAKEOVER to "what a restore prepared for the next start, read once",
        )

        fun isSigned(kind: String): Boolean = SIGNED_PREFIXES.any { kind.startsWith(it) }

        val STEPS: List<Pair<String, Step>> = listOf(
            "contact" to Step(::contacts),
            "share_grant" to Step(::grants),
            "grp" to Step(::groups),
            "family_link" to Step(::familyLinks),
            "pending_request" to Step(::pendingRequests),
            "plan" to Step(::plans),
            "outbox" to Step(::outbox),
            "received" to Step(::received),
            "receipt" to Step(::receipts),
            "ledger" to Step(::ledger),
            "setting" to Step(::settings),
            "circle_key" to Step(::circleKeys),
            "capability" to Step(::capabilities),
            "circle_charter" to Step(::charters),
            "contact_mailbox" to Step(::contactMailboxes),
            "contact_server" to Step(::contactServers),
            "introduction" to Step(::introductions),
            "circle_goal" to Step { noteOf(it, CircleGoalService.TYPE) },
            "circle_sharing" to Step { noteOf(it, CircleSharingService.TYPE) },
            "praise" to Step(::praises),
        )

        private fun contacts(c: Ctx): Int {
            val dao = c.db.contacts()
            val old = dao.get(c.change.oldId)
            val existing = dao.get(c.change.newId)
            val key = existing?.publicKeyB64 ?: c.change.newPublicKeyB64
            if (old == null || key == null) return 0
            val merged = ContactRow(
                identity = c.change.newId,
                displayName = old.displayName.ifBlank { existing?.displayName.orEmpty() },
                publicKeyB64 = key,
                fingerprint = existing?.fingerprint ?: runCatchingCancellable { Pairing.fingerprint(key) }.getOrDefault(old.fingerprint),
                verifiedAtMs = listOfNotNull(old.verifiedAtMs, existing?.verifiedAtMs).filter { it > 0 }.minOrNull() ?: old.verifiedAtMs,
            )
            dao.upsert(merged)
            dao.delete(c.change.oldId)
            return 1
        }

        private fun grants(c: Ctx): Int {
            var n = 0
            for (row in c.db.grants().allNow()) {
                val json = c.json(row.json)
                if (json != row.json) {
                    c.db.grants().upsert(row.copy(json = json))
                    c.changedGrants += row.id
                    n++
                }
            }
            return n
        }

        private fun groups(c: Ctx): Int =
            if (c.scope.groups == GroupRemap.NONE) 0 else c.db.grants().groupsNow().count { remapGroup(c, it) }

        /**
         * Rewrites one circle; `false` when it does not name the old identity, nothing of it changes or the scope
         * leaves it alone.
         */
        private fun remapGroup(c: Ctx, row: GroupRow): Boolean {
            val json = c.json(row.json)
            val before = if (json == row.json) null else decodeGroup(row.json)
            val renamed = if (before == null) null else decodeGroup(json)
            if (before == null || renamed == null) return false
            val old = c.change.oldId
            val group = renamed.copy(
                removals = causalCounts(c, before.removals, held = old in before.members),
                demotions = causalCounts(c, before.demotions, held = old in before.effectiveAdmins),
            )
            // Where the old identity is named only by the mark that it left, or by the change this device made last
            // (it removed that member), nothing changes: both describe what happened to the old identity.
            val changed = group != before || groupJsonAuthor(json) != groupJsonAuthor(row.json)
            val selfAdmin = c.selfId in group.effectiveAdmins || (c.scope.ownIdentity && c.change.newId in group.effectiveAdmins)
            val rewritten = changed && (selfAdmin || c.scope.groups != GroupRemap.ADMINISTERED)
            if (rewritten) {
                c.db.grants().upsertGroup(remappedGroupRow(row, json, group))
                if (selfAdmin && !group.dissolved) c.administered += AdministeredChange(before, group)
            }
            return rewritten
        }

        /**
         * [Group.removals] or [Group.demotions] after the change. Members and admins of a circle are merged by their
         * causal length (review B-03): a copy that knows nothing about an identity loses against a copy that lists
         * it. So the old identity cannot just be renamed away. Where it [held] the place (it was a member, or an
         * admin), it leaves it once more, as when an admin removes a member, and the new identity goes on with the
         * history the old one had (or with its own, where that is longer: it sat in the circle by itself before).
         *
         * Every device that applies the change gets the same counts, so their copies stay equal. A device that
         * could not apply it (it never got the notice, or the change was confirmed in person on the admin's phone
         * only) takes the old identity out when the admin's copy arrives, instead of keeping it next to the new one
         * for good, and a copy from before the change that arrives late brings the old identity back nowhere.
         * Where the old identity held nothing, the counts stay: its mark is not handed to the new identity.
         */
        private fun causalCounts(c: Ctx, counts: Map<String, Int>, held: Boolean): Map<String, Int> {
            if (!held) return counts
            val left = counts[c.change.oldId] ?: 0
            val merged = LinkedHashMap(counts)
            merged[c.change.oldId] = left + 1
            maxOf(left, counts[c.change.newId] ?: 0).takeIf { it > 0 }?.let { merged[c.change.newId] = it }
            return merged
        }

        /**
         * The stored row of the remapped circle: a peer's copy keeps its (remapped) author; a copy this device saved
         * itself keeps being one, with a change that changes nothing. The change it was saved with names a base
         * copy by its digest ([app.pulse4.sharing.CircleOp.baseDigest]) that no device has any more once the ids
         * moved, and sending it again could re-add or remove a member under a stale id.
         */
        private fun remappedGroupRow(row: GroupRow, json: String, group: Group): GroupRow {
            val author = groupJsonAuthor(json)
            return when {
                !author.isNullOrBlank() -> groupRowWithAuthor(group, author)
                groupJsonOp(row.json) != null -> groupRowWithOp(group, CircleMerge.unchanged(group))
                else -> groupRowWithOp(group, null)
            }
        }

        private fun decodeGroup(json: String): Group? =
            runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), json) }.getOrNull()

        private fun familyLinks(c: Ctx): Int {
            if (!c.scope.familyLinks) return 0
            var n = 0
            for (row in c.db.familyLinks().allNow()) {
                val json = c.json(row.json)
                val parent = if (row.parentId == c.change.oldId) c.change.newId else row.parentId
                val child = if (row.childId == c.change.oldId) c.change.newId else row.childId
                if (json != row.json || parent != row.parentId || child != row.childId) {
                    c.db.familyLinks().upsert(row.copy(parentId = parent, childId = child, json = json))
                    n++
                }
            }
            return n
        }

        private fun pendingRequests(c: Ctx): Int {
            var n = 0
            val dao = c.db.pendingRequests()
            for (row in dao.allNow()) {
                val left = !c.scope.familyLinks && row.kind in FAMILY_REQUEST_KINDS
                val moved = if (left) row else row.copy(id = pendingRequestId(c, row), fromId = c.after(row.fromId), toId = c.after(row.toId), json = c.json(row.json))
                if (moved == row) continue
                if (moved.id == row.id) {
                    dao.upsert(moved)
                } else {
                    // The id names the identity: the row moves. A row the new identity already has there stays
                    // when it is the one that still waits for the user, or the newer of two that do not.
                    val existing = dao.get(moved.id)
                    if (existing == null || supersedes(moved, existing)) dao.upsert(moved)
                    dao.delete(row.id)
                }
                n++
            }
            return n
        }

        /** The id of a `pending_request` row after the change, for the kinds whose id names an identity. */
        private fun pendingRequestId(c: Ctx, row: PendingRequestRow): String = when (row.kind) {
            CircleInvitations.KIND -> CircleInvitations.rowIdAfter(row.id, c.change.oldId, c.change.newId)
            CircleGuardianNotices.KIND -> CircleGuardianNotices.rowIdAfter(row.id, c.change.oldId, c.change.newId)
            else -> row.id
        }

        private val WAITING_STATUSES = setOf("PENDING", CircleGuardianNotices.UNSEEN)

        /** Does the moved row [a] replace the row [b] that already sits under its new id? */
        private fun supersedes(a: PendingRequestRow, b: PendingRequestRow): Boolean {
            val aWaits = a.status in WAITING_STATUSES
            val bWaits = b.status in WAITING_STATUSES
            return if (aWaits != bWaits) aWaits else a.createdAtMs > b.createdAtMs
        }

        private fun plans(c: Ctx): Int {
            var n = 0
            for (row in c.db.plans().allRevisions()) {
                val json = c.json(row.json)
                if (json != row.json) { c.db.plans().replaceRevision(row.copy(json = json)); n++ }
            }
            for (row in c.db.plans().allProposalsNow()) {
                val json = c.json(row.json)
                if (json != row.json) { c.db.plans().putProposal(row.copy(json = json)); n++ }
            }
            return n
        }

        private fun outbox(c: Ctx): Int {
            val updated = c.db.outbox().openRows().filter { it.state in OPEN }.mapNotNull { remapOutboxRow(c, it) } +
                c.db.outbox().awaitingPeerUpgrade().mapNotNull { remapWaitingRow(c, it) }
            updated.forEach { c.db.outbox().update(it) }
            return updated.size
        }

        /**
         * Review I-09: a message the recipient's app did not understand waits until that app is updated
         * ([app.pulse4.sync.OutboxManager.requeueRejectedByPeer] looks for it by recipient and sends it as it is).
         * It follows the identities like an open message, but keeps waiting: its recipient still has to say that
         * it understands the kind. Without this it would wait for an identity that no longer exists, or leave
         * later under an author its recipient has stopped listening to.
         */
        private fun remapWaitingRow(c: Ctx, row: OutboxRow): OutboxRow? {
            val moved = remapOutboxRow(c, row.copy(state = DeliveryState.QUEUED.name)) ?: return null
            return if (moved.state == DeliveryState.CANCELLED.name) {
                moved
            } else {
                moved.copy(state = row.state, attempts = row.attempts, nextAttemptAtMs = row.nextAttemptAtMs, lastError = row.lastError)
            }
        }

        /** The open message after the change, `null` when it stays as it is. */
        private fun remapOutboxRow(c: Ctx, row: OutboxRow): OutboxRow? {
            val toOld = row.recipient == c.change.oldId
            val fromOld = c.scope.ownIdentity
            val signed = isSigned(row.kind)
            val projection = row.kind == Kinds.PROJECTION_UPSERT || row.kind == Kinds.PROJECTION_REMOVE
            return when {
                // A message to someone else that is still waiting only gets the ids in its payload updated.
                !toOld && !fromOld -> if (row.state == DeliveryState.QUEUED.name && !signed) rewritePayload(c, row) else null
                signed && fromOld -> row.copy(state = DeliveryState.CANCELLED.name, lastError = "identity changed")
                signed -> null
                toOld && c.scope.ledger == LedgerRemap.MOVE_AND_RESET && projection ->
                    row.copy(state = DeliveryState.CANCELLED.name, lastError = "identity changed")
                else -> readdress(c, row, toOld, fromOld)
            }
        }

        private fun rewritePayload(c: Ctx, row: OutboxRow): OutboxRow? {
            val decoded = Wire.decode(row.wire)
            val payload = decoded?.let { c.json(it.payload) }
            if (decoded == null || payload == null || payload == decoded.payload) return null
            val env = decoded.envelope.copy(contentHash = Wire.hashOf(payload))
            return row.copy(wire = Wire.encode(decoded.copy(envelope = env, payload = payload)))
        }

        private fun readdress(c: Ctx, row: OutboxRow, toOld: Boolean, fromOld: Boolean): OutboxRow? {
            val decoded = Wire.decode(row.wire) ?: return null
            val e = decoded.envelope
            val payload = c.json(decoded.payload)
            val env = e.copy(
                author = if (fromOld && e.author == c.change.oldId) c.change.newId else e.author,
                recipient = if (toOld) c.change.newId else e.recipient,
                contentHash = if (payload != decoded.payload) Wire.hashOf(payload) else e.contentHash,
            )
            // Both a new address and a new author mean the message has to leave again: a copy that left under the old
            // author is dropped by peers that already know the new identity, and the moved receipts make the second
            // delivery a duplicate where the first one arrived.
            return if (env == e && payload == decoded.payload) {
                null
            } else {
                row.copy(
                    recipient = env.recipient,
                    wire = Wire.encode(decoded.copy(envelope = env, payload = payload)),
                    state = DeliveryState.QUEUED.name,
                    attempts = 0,
                    nextAttemptAtMs = c.nowMs,
                    lastError = null,
                )
            }
        }

        private fun received(c: Ctx): Int {
            var n = 0
            val inbox = c.db.inbox()
            val dao = c.db.identity()
            for (row in dao.receivedOf(c.change.oldId)) {
                val moved = row.copy(author = c.change.newId, payload = c.json(row.payload))
                val existing = inbox.received(c.change.newId, row.objectType, row.objectId)
                if (existing == null || row.version > existing.version) inbox.putObject(moved)
                inbox.removeObject(row.author, row.objectType, row.objectId)
                n++
            }
            for (t in dao.tombstonesOf(c.change.oldId)) {
                val existing = inbox.tombstoneVersion(c.change.newId, t.objectType, t.objectId)
                if (existing == null || t.version > existing) inbox.putTombstone(t.copy(author = c.change.newId))
                n++
            }
            dao.deleteTombstonesOf(c.change.oldId)
            if (c.scope.ownIdentity) {
                // Payloads of others may name this device (circles, plans): keep them consistent with the new id.
                for (row in inbox.allReceivedNow()) {
                    val json = c.json(row.payload)
                    if (json != row.payload) { inbox.putObject(row.copy(payload = json)); n++ }
                }
            }
            return n
        }

        private fun receipts(c: Ctx): Int {
            c.db.inbox().updateReceiptAuthor(c.change.oldId, c.change.newId)
            return 0
        }

        private fun ledger(c: Ctx): Int {
            var n = 0
            val keys = c.db.deliveredKeys()
            keys.renameRecipient(c.change.oldId, c.change.newId)
            keys.deleteForRecipient(c.change.oldId)
            val inbox = c.db.inbox()
            val dao = c.db.identity()
            for (row in dao.sentTo(c.change.oldId)) {
                val existing = inbox.sent(c.change.newId, row.objectKey)
                if (existing == null || row.version > existing.version) inbox.putSent(row.copy(recipient = c.change.newId))
                n++
            }
            dao.deleteSentTo(c.change.oldId)
            if (n > 0 && c.scope.ledger == LedgerRemap.MOVE_AND_RESET) c.db.sharePlan().markRecipient(c.change.newId, SentMarkers.RESET)
            return n
        }

        private fun settings(c: Ctx): Int {
            val s = c.db.settings()
            var n = 0
            fun write(key: String, value: String) { c.writeSetting(key, value); n++ }
            if (s.get(CHILD_RECIPIENT_KEY) == c.change.oldId) write(CHILD_RECIPIENT_KEY, c.change.newId)
            val jsonKeys = JSON_SETTING_KEYS +
                (if (c.scope.groups == GroupRemap.ALL) listOf(LEGACY_CIRCLE_BINDINGS_KEY) else emptyList()) +
                (if (c.scope.ledger == LedgerRemap.MOVE) listOf(PLANNER_STATE_KEY) else emptyList())
            for (key in jsonKeys) {
                val raw = s.get(key) ?: continue
                val json = c.json(raw)
                if (json != raw) write(key, json)
            }
            if (c.scope.familyLinks) {
                s.get(AGE_PROFILE_KEY)?.let { raw ->
                    val record = runCatchingCancellable { Wire.json.decodeFromString(AgeProfileRecord.serializer(), raw) }.getOrNull()
                    if (record?.lockedByGuardianId == c.change.oldId) {
                        write(AGE_PROFILE_KEY, Wire.json.encodeToString(AgeProfileRecord.serializer(), record.copy(lockedByGuardianId = c.change.newId)))
                    }
                }
                s.get(WITHINGS_CHILD_PREFIX + c.change.oldId)?.let { uid ->
                    write(WITHINGS_CHILD_PREFIX + c.change.newId, uid)
                    c.db.backup().deleteSettings(listOf(WITHINGS_CHILD_PREFIX + c.change.oldId))
                    c.settingKeys += WITHINGS_CHILD_PREFIX + c.change.oldId
                }
            }
            return n
        }

        /**
         * Review H2-V01: `circles.memberKeys`, the keys of circle members this device never paired with. A key is
         * bound to its identity, so the entry of the old identity cannot stay. When the change names the key of the
         * new identity (a signed rotation: the same member under a new key) and that identity is neither a contact
         * nor kept already, the entry moves to it with the new key; in every other case it is dropped and an admin
         * of the shared circle passes the new key on. The admin that vouched for an entry follows its new id.
         */
        private fun circleKeys(c: Ctx): Int {
            val before = CircleMemberKeys.decode(c.db.settings().get(CircleMemberKeys.KEY))
            val taken = before.mapTo(HashSet()) { it.identity }
            // The key the entry moves to: the one the change names, when it is that identity's and nobody keeps it yet.
            val newKey = c.change.newPublicKeyB64?.takeIf { IdentityKeys.idOfKey(it) == c.change.newId }
                ?.takeIf { c.change.newId != c.selfId && c.change.newId !in taken && c.db.contacts().get(c.change.newId) == null }
            val after = before.mapNotNull { e ->
                val entry = when {
                    e.identity != c.change.oldId -> e
                    newKey != null -> e.copy(identity = c.change.newId, publicKeyB64 = newKey)
                    else -> null
                }
                entry?.copy(vouchedBy = c.after(entry.vouchedBy))
            }
            if (after == before) return 0
            c.writeSetting(CircleMemberKeys.KEY, CircleMemberKeys.encode(after))
            return 1
        }

        /**
         * Review I-09: `peer.capabilities`, what each contact's app understands and which of this app's capabilities
         * it has seen. With [LedgerRemap.MOVE] the same app keeps running behind the new id, so its entry moves
         * (the newer announcement stays when both ids had one). Otherwise the new identity may sit on another phone
         * with another version of the app: the entry of the old one is forgotten and the capabilities are exchanged
         * again; until then messages are sent as before the exchange existed.
         */
        private fun capabilities(c: Ctx): Int {
            val state = c.db.settings().get(PeerCapabilityExchange.KEY)
                ?.let { raw -> runCatchingCancellable { parser.parseToJsonElement(raw) as? JsonObject }.getOrNull() }
            val peers = state?.get(PEERS_KEY) as? JsonObject
            val old = peers?.get(c.change.oldId)
            if (state == null || peers == null || old == null) return 0
            val kept = peers[c.change.newId]
            val moved = if (c.scope.ledger == LedgerRemap.MOVE && versionOf(old) >= versionOf(kept)) old else kept
            val next = LinkedHashMap<String, JsonElement>(peers).apply {
                remove(c.change.oldId)
                if (moved != null) put(c.change.newId, moved)
            }
            c.writeSetting(PeerCapabilityExchange.KEY, JsonObject(state + (PEERS_KEY to JsonObject(next))).toString())
            return 1
        }

        /** `connection.contactMailboxes`: see [ContactMailboxService.remap]. */
        private fun contactMailboxes(c: Ctx): Int {
            val next = ContactMailboxService.remap(
                raw = c.db.settings().get(ContactMailboxService.KEY), oldId = c.change.oldId, newId = c.change.newId,
                sameApp = c.scope.ledger == LedgerRemap.MOVE, own = c.scope.ownIdentity,
            ) ?: return 0
            c.writeSetting(ContactMailboxService.KEY, next)
            return 1
        }

        /** `connection.contactServers`: see [ContactServerService.remap]. */
        private fun contactServers(c: Ctx): Int {
            val raw = c.db.settings().get(ContactServerService.KEY)
            val next = ContactServerService.remap(raw, c.change.oldId, c.change.newId, own = c.scope.ownIdentity) ?: return 0
            c.writeSetting(ContactServerService.KEY, next)
            return 1
        }

        /** `connection.introductions`: see [IntroductionService.remap]. */
        private fun introductions(c: Ctx): Int {
            val raw = c.db.settings().get(IntroductionService.KEY)
            val next = IntroductionService.remap(raw, c.change.oldId, c.change.newId, own = c.scope.ownIdentity) ?: return 0
            c.writeSetting(IntroductionService.KEY, next)
            return 1
        }

        /** `circles.praises`: see [PraiseService.remap]. */
        private fun praises(c: Ctx): Int {
            val next = PraiseService.remap(c.db.settings().get(PraiseService.KEY), c.change.oldId, c.change.newId) ?: return 0
            c.writeSetting(PraiseService.KEY, next)
            return 1
        }

        /** `circles.goals` and `circles.sharing`: see [CircleNoteType.remap]. */
        private fun noteOf(c: Ctx, type: CircleNoteType<*>): Int {
            val next = type.remap(c.db.settings().get(type.key), c.change.oldId, c.change.newId, own = c.scope.ownIdentity) ?: return 0
            c.writeSetting(type.key, next)
            return 1
        }

        private val parser = Json { ignoreUnknownKeys = true }
        private const val PEERS_KEY = "peers"
        private const val VERSION_KEY = "version"

        /** The version of one stored announcement; an entry without one is older than any. */
        private fun versionOf(peer: JsonElement?): Long =
            ((peer as? JsonObject)?.get(VERSION_KEY) as? JsonPrimitive)?.content?.toLongOrNull() ?: if (peer == null) Long.MIN_VALUE else 0L

        /**
         * Sixth audit (2): `circles.charters`. The records are signed and are never rewritten: on every device the
         * history keeps saying what the old identity signed. Only this device's own change adds to it, while the
         * old key is still there ([RemapSigners]): see [CircleCharterHandover].
         */
        private fun charters(c: Ctx): Int {
            val signers = c.signers?.takeIf { c.scope.ownIdentity } ?: return 0
            val groups = c.db.grants().groupsNow().mapNotNull { decodeGroup(it.json) }
            val raw = c.db.settings().get(CircleCharterStore.KEY)
            val next = CircleCharterHandover.apply(raw, groups, c.change, signers, CharterSignatures(), c.nowMs)
            if (next != null) c.writeSetting(CircleCharterStore.KEY, next)
            return if (next == null) 0 else 1
        }
    }
}

/**
 * Exact replacement of string values and object keys in a JSON document; text that is not JSON stays unchanged.
 * What sits under one of [OPAQUE_KEYS] is signed and is copied as it is.
 */
internal object JsonIds {
    private val parser = Json { ignoreUnknownKeys = true }

    /**
     * Object keys whose value is never rewritten: the signed admin history of a circle (sixth audit, 2), as it
     * travels in a membership update and waits in a parked invitation. A renamed signer or subject would make
     * every record fail its signature, and the history would prove nothing any more.
     */
    val OPAQUE_KEYS: Set<String> = setOf(CircleWire.CHARTER_KEY)

    fun remap(raw: String, replacements: Map<String, String>): String {
        val element = if (replacements.keys.none { raw.contains(it) }) null else runCatchingCancellable { parser.parseToJsonElement(raw) }.getOrNull()
        val out = element?.let { walk(it, replacements) }
        return if (out == null || out == element) raw else out.toString()
    }

    private fun walk(e: JsonElement, r: Map<String, String>): JsonElement = when (e) {
        is JsonObject -> JsonObject(
            LinkedHashMap<String, JsonElement>().also { m -> e.forEach { (k, v) -> m[r[k] ?: k] = if (k in OPAQUE_KEYS) v else walk(v, r) } },
        )
        is JsonArray -> JsonArray(e.map { walk(it, r) })
        is JsonPrimitive -> if (e.isString) r[e.content]?.let(::JsonPrimitive) ?: e else e
    }
}
