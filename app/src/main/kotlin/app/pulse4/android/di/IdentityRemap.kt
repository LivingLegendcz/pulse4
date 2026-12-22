package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.SettingRow
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfileRecord
import app.pulse4.sharing.Group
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
 * Review I-01 / G-01 / B-05: replaces an identity id by another everywhere this device keeps it, in one transaction.
 *
 * Tables and settings keys covered, in the order of [STEPS]:
 * - `contact`: the old row is merged into the new id (key of the new identity, display name of the old row, the
 *   earlier verification time); a new row is created from the old one when the new identity was not paired yet.
 * - `share_grant`: owner and recipients (every id in the grant JSON).
 * - `grp`: every id in the circle JSON (owner, admin and admins, members, invited, a pending admin handover, the
 *   stored author `_receivedFrom`, and any map keyed by member id); with [GroupRemap.ADMINISTERED] only circles this
 *   device administers, which are returned for a broadcast with a higher version.
 * - `family_link`: parent/child columns and every id in the link JSON (only with [RemapScope.familyLinks]).
 * - `pending_request`: from/to columns and every id in the JSON (family requests only with family links).
 * - `plan_revision`, `proposal`: owner, author and athlete ids in the plan JSON.
 * - `outbox`: open messages to the old id are addressed to the new one and queued again; their payload ids are
 *   remapped unless the payload is signed (guardian consent and identity messages stay as they are). With the own
 *   identity the author changes too and signed messages of the old key are cancelled. Projection messages are
 *   cancelled when the ledger is reset (the planner sends them again).
 * - `received_object`, `received_tombstone`: author (the higher version wins on a clash) and ids in the payload.
 * - `receipt`: author and the author-scoped receipt key.
 * - `delivered_key`, `sent_projection`: recipient; with [LedgerRemap.MOVE_AND_RESET] shared rows are marked RESET.
 * - `setting`: `childRecipientIdentity`, `share.recipientSilence`, `share.snapshotServed`, `consent.pendingRevokes`,
 *   `consent.legacyCircleBindings` (with groups), `share.planner.state` (with [LedgerRemap.MOVE]), `ageProfile.v2`
 *   guardian lock and `family.child_withings_uid.<id>` (with family links).
 * - `guardian_consent`: never rewritten; the caller records an [app.pulse4.sharing.IdentityAlias] with the old key.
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
    ) {
        val administered = ArrayList<AdministeredChange>()
        val changedGrants = LinkedHashSet<String>()
        val settingKeys = LinkedHashSet<String>()
        fun json(raw: String): String = JsonIds.remap(raw, change.replacements)
    }

    internal fun interface Step {
        fun run(ctx: Ctx): Int
    }

    fun apply(change: IdentityChange, scope: RemapScope, selfId: String, nowMs: Long): RemapReport {
        val ctx = Ctx(db, change, scope, selfId, nowMs)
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
        private val FAMILY_REQUEST_KINDS = setOf("GUARDIAN_LINK_AWAITING_ADD", "FAMILY_LINK")
        const val CHILD_RECIPIENT_KEY = "childRecipientIdentity"
        const val WITHINGS_CHILD_PREFIX = "family.child_withings_uid."
        val JSON_SETTING_KEYS = listOf("share.recipientSilence", "share.snapshotServed", "consent.pendingRevokes") +
            FamilyContinuityService.REMAPPED_KEYS
        const val LEGACY_CIRCLE_BINDINGS_KEY = "consent.legacyCircleBindings"
        const val AGE_PROFILE_KEY = "ageProfile.v2"
        const val PLANNER_STATE_KEY = "share.planner.state"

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

        /** Rewrites one circle; `false` when it does not name the old identity or the scope leaves it alone. */
        private fun remapGroup(c: Ctx, row: GroupRow): Boolean {
            val json = c.json(row.json)
            val group = if (json == row.json) null else decodeGroup(json)
            val selfAdmin = group != null &&
                (c.selfId in group.effectiveAdmins || (c.scope.ownIdentity && c.change.newId in group.effectiveAdmins))
            if (group == null || (c.scope.groups == GroupRemap.ADMINISTERED && !selfAdmin)) return false
            c.db.grants().upsertGroup(row.copy(json = json))
            val before = decodeGroup(row.json)
            if (selfAdmin && !group.dissolved && before != null) c.administered += AdministeredChange(before, group)
            return true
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
            for (row in c.db.pendingRequests().allNow()) {
                if (!c.scope.familyLinks && row.kind in FAMILY_REQUEST_KINDS) continue
                val json = c.json(row.json)
                val from = if (row.fromId == c.change.oldId) c.change.newId else row.fromId
                val to = if (row.toId == c.change.oldId) c.change.newId else row.toId
                if (json != row.json || from != row.fromId || to != row.toId) {
                    c.db.pendingRequests().upsert(row.copy(fromId = from, toId = to, json = json))
                    n++
                }
            }
            return n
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
            val updated = c.db.outbox().openRows().filter { it.state in OPEN }.mapNotNull { remapOutboxRow(c, it) }
            updated.forEach { c.db.outbox().update(it) }
            return updated.size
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
            fun write(key: String, value: String) { s.put(SettingRow(key, value)); c.settingKeys += key; n++ }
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
    }
}

/** Exact replacement of string values and object keys in a JSON document; text that is not JSON stays unchanged. */
internal object JsonIds {
    private val parser = Json { ignoreUnknownKeys = true }

    fun remap(raw: String, replacements: Map<String, String>): String {
        val element = if (replacements.keys.none { raw.contains(it) }) null else runCatchingCancellable { parser.parseToJsonElement(raw) }.getOrNull()
        val out = element?.let { walk(it, replacements) }
        return if (out == null || out == element) raw else out.toString()
    }

    private fun walk(e: JsonElement, r: Map<String, String>): JsonElement = when (e) {
        is JsonObject -> JsonObject(LinkedHashMap<String, JsonElement>().also { m -> e.forEach { (k, v) -> m[r[k] ?: k] = walk(v, r) } })
        is JsonArray -> JsonArray(e.map { walk(it, r) })
        is JsonPrimitive -> if (e.isString) r[e.content]?.let(::JsonPrimitive) ?: e else e
    }
}
