package app.pulse4.android.di

import app.pulse4.android.data.AgeProfileManager
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleCharterStore
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.DeliveredKeyRow
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.GrantRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.GuardianConsentRow
import app.pulse4.android.data.IdentityAliasStore
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.ProposalRow
import app.pulse4.android.data.ReceiptRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.ReceivedTombstoneRow
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.Settings
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.android.ui.CircleDrafts
import app.pulse4.backup.ArchiveWriter
import app.pulse4.backup.BackupException
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor

/**
 * Review G-01: the optional identity part of a `.p4bk` backup, for moving to a new phone. Without it a backup carries
 * only data and a restored phone is a new identity (the default, unchanged). With it the archive also carries the
 * private identity seed and everything bound to the identity: contacts, sharing, circles, family links, guardian
 * approvals, the age declaration, what was received and sent, and messages still on their way. The birth date and the
 * Reticulum ratchets never go into it.
 *
 * Older versions of the app ignore these entries (unknown entries are skipped), so such an archive restores there as
 * an ordinary data backup.
 */
internal object IdentityBackupContent {
    const val SCHEMA = 1
    const val BUNDLE = "identity.json"
    const val PREFIX = "identity/"
    const val CONTACTS = "identity/contacts.jsonl"
    const val GRANTS = "identity/grants.jsonl"
    const val GROUPS = "identity/groups.jsonl"
    const val FAMILY_LINKS = "identity/family_links.jsonl"
    const val PENDING_REQUESTS = "identity/pending_requests.jsonl"
    const val CONSENTS = "identity/consents.jsonl"
    const val PROPOSALS = "identity/proposals.jsonl"
    const val RECEIVED = "identity/received.jsonl"
    const val TOMBSTONES = "identity/tombstones.jsonl"
    const val SENT = "identity/sent.jsonl"
    const val DELIVERED = "identity/delivered.jsonl"
    const val OUTBOX = "identity/outbox.jsonl"
    const val RECEIPTS = "identity/receipts.jsonl"
    const val SETTINGS = "identity/settings.jsonl"

    /** Tables the identity part carries, with the line of each row (a test compares the columns with Room's schema). */
    val tables: Map<String, SerialDescriptor> = mapOf(
        "contact" to ContactLine.serializer().descriptor,
        "share_grant" to GrantLine.serializer().descriptor,
        "grp" to GroupLine.serializer().descriptor,
        "family_link" to FamilyLinkLine.serializer().descriptor,
        "pending_request" to PendingRequestLine.serializer().descriptor,
        "guardian_consent" to ConsentLine.serializer().descriptor,
        "proposal" to ProposalLine.serializer().descriptor,
        "received_object" to ReceivedLine.serializer().descriptor,
        "received_tombstone" to TombstoneLine.serializer().descriptor,
        "sent_projection" to SentLine.serializer().descriptor,
        "delivered_key" to DeliveredLine.serializer().descriptor,
        "outbox" to OutboxLine.serializer().descriptor,
        "receipt" to ReceiptLine.serializer().descriptor,
    )

    /**
     * Settings bound to the identity. They move with it and on the new phone replace what is there (the phone is
     * clean, see [IdentityTransfer.takeoverCheck]). Not here: the birth date (never leaves the phone), device and
     * network settings, tokens.
     *
     * With the circles of the identity go what they cannot work without on another phone: the signed admin
     * histories (sixth audit, 2: without them an admin could neither prove its role to a new member nor sign a
     * change), the keys of members the identity never paired with (review H2-V01: an admin sends them again only
     * when they change, so the new phone would not reach those members), the dates of its own takeovers and the
     * dismissed co-admin prompts (review B-13), and the grants whose queued messages still have to be checked
     * against their recipients (sixth audit, 31: the queue moves too).
     *
     * The clean-up a narrowed sharing still owes moves as well (audit 2026-12, 7 and 8): the grant, the queue and
     * the record of what was sent move, so the new phone has to cancel and take back what the narrower terms no
     * longer cover, exactly like a revocation that was not finished (`consent.pendingRevokes`).
     *
     * Deliberately not here, although they name people or circles ([deviceBoundSettingKeys]): they describe this
     * phone, not the identity.
     */
    val settingKeys: List<String> = listOf(
        AgeProfileManager.KEY_AGE_V2,
        AgeProfileManager.KEY_GRANDFATHERED,
        AgeProfileManager.KEY_GRANDFATHERED_CIRCLES,
        AgeProfileManager.KEY_LEGACY_CIRCLE_BINDINGS,
        AgeProfileManager.KEY_EVER_VERIFIED,
        AgeProfileManager.KEY_RELEASE_NONCES,
        AgeProfileManager.KEY_CO_GUARDIAN_EVIDENCE,
        "consent.pendingRevokes",
        "consent.pendingNarrowings",
        "consent.pendingNarrowingsContent",
        IdentityAliasStore.KEY,
        IdentityRemap.CHILD_RECIPIENT_KEY,
        IdentityRemap.PLANNER_STATE_KEY,
        "share.recipientSilence",
        "share.snapshotServed",
        PendingContactRemovals.KEY,
        Settings.KEY_OWN_PLAN_ID,
        FamilyContinuityService.KEY_PROMPT_DISMISSED,
        FamilyContinuityService.KEY_PROMPT_SNOOZED_UNTIL,
        CircleCharterStore.KEY,
        CircleMemberKeys.KEY,
        ContactMailboxService.KEY,
        ContactServerService.KEY,
        IntroductionService.KEY,
        CircleGoalService.KEY,
        CircleSharingService.KEY,
        CircleSharingService.LOCAL_KEY,
        PraiseService.KEY,
        CircleSuccessionService.TAKEOVERS_KEY,
        CircleSuccessionService.PROMPT_DISMISSED_KEY,
        RecipientRecheck.KEY,
    ) + FamilyContinuityService.REMAPPED_KEYS

    /**
     * Settings about people, circles or the identity that stay on the phone that wrote them, in no part of any
     * backup, each with the reason. `BackupIdentityTest` lists them by name and keeps this list, [settingKeys]
     * and the data backup's list apart.
     */
    val deviceBoundSettingKeys: Map<String, String> = mapOf(
        IncomingRequestNotifier.KEY_SHOWN to "which notifications this phone has posted",
        ContactPairingService.KEY to "pairing requests that arrived at this phone and wait for its user",
        ContactPairingService.KEY_INVITE to "the token of the pairing code this phone shows; the new phone makes its own",
        CircleDrafts.KEY to "which circle a dialog that was open on this phone has made",
        CircleKeyring.KEYS_SENT_KEY to "what this phone sent; the new phone sends the member keys once more",
        PeerCapabilityExchange.KEY to "what the contacts' apps understand; exchanged again, the new phone may run another version",
        IdentityService.ROTATION_KEY to "a rotation in progress blocks the backup; a finished one is history of this phone",
        IdentityTransfer.KEY_HANDED_OVER to "what this phone did with its identity",
        IdentityTransfer.KEY_MOVE_SAVED to "what this phone did with a backup",
        IdentityTransfer.KEY_TAKEOVER to "what this phone took over",
        Settings.KEY_RELAY_SERVERS to "how this phone connects; the user chooses servers on the new phone",
        Settings.KEY_MAILBOXES to "how this phone connects; the contacts are told when the new phone has other mailboxes",
    )

    /** Settings whose key names a contact (a guardian's Withings user of each child). */
    val settingPrefixes: List<String> = listOf(IdentityRemap.WITHINGS_CHILD_PREFIX)

    fun isIdentitySetting(key: String): Boolean = key in settingKeys || settingPrefixes.any { key.startsWith(it) }

    fun handles(name: String): Boolean = name == BUNDLE || name.startsWith(PREFIX)
}

/** `identity.json`: who the identity is and its private seed. */
@Serializable
internal data class IdentityBundle(
    val schema: Int = IdentityBackupContent.SCHEMA,
    val identityId: String,
    val publicKeyB64: String,
    /** 32-byte Ed25519 seed of the Reticulum identity, base64. */
    val seedB64: String,
    val createdAtMs: Long,
    val displayName: String? = null,
    val counts: Map<String, Int> = emptyMap(),
    /** [IdentityExport.MOVE]: the phone that wrote it stopped using the identity at that moment. */
    val handedOver: Boolean = false,
)

/** What an archive's identity part says about itself, read without writing anything. */
data class IdentitySummary(
    val identityId: String,
    val displayName: String?,
    val createdAtMs: Long,
    val contacts: Int,
    val familyLinks: Int,
    /** The old phone stopped using the identity when it wrote the backup; otherwise a takeover needs it confirmed gone. */
    val handedOver: Boolean,
)

@Serializable
internal data class ContactLine(val identity: String, val displayName: String, val publicKeyB64: String, val fingerprint: String, val verifiedAtMs: Long) {
    fun toRow() = ContactRow(identity, displayName, publicKeyB64, fingerprint, verifiedAtMs)
}

@Serializable
internal data class GrantLine(val id: String, val revoked: Boolean, val json: String) {
    fun toRow() = GrantRow(id, revoked, json)
}

@Serializable
internal data class GroupLine(val id: String, val version: Long, val json: String) {
    fun toRow() = GroupRow(id, version, json)
}

@Serializable
internal data class FamilyLinkLine(val id: String, val parentId: String, val childId: String, val status: String, val version: Long, val json: String) {
    fun toRow() = FamilyLinkRow(id, parentId, childId, status, version, json)
}

@Serializable
internal data class PendingRequestLine(
    val id: String, val kind: String, val fromId: String, val toId: String, val status: String, val createdAtMs: Long, val json: String,
) {
    fun toRow() = PendingRequestRow(id, kind, fromId, toId, status, createdAtMs, json)
}

@Serializable
internal data class ConsentLine(
    val requestId: String, val role: String, val peerId: String, val subject: String, val subjectId: String, val linkId: String? = null,
    val permissionVersion: Long, val status: String, val createdAtMs: Long, val expiresAtMs: Long, val decidedAtMs: Long? = null,
    val requestJson: String, val proposedGrantJson: String? = null, val decisionJson: String? = null,
) {
    fun toRow() = GuardianConsentRow(
        requestId, role, peerId, subject, subjectId, linkId, permissionVersion, status, createdAtMs, expiresAtMs, decidedAtMs,
        requestJson, proposedGrantJson, decisionJson,
    )
}

@Serializable
internal data class ProposalLine(val id: String, val planId: String, val status: String, val json: String) {
    fun toRow() = ProposalRow(id, planId, status, json)
}

@Serializable
internal data class ReceivedLine(val author: String, val objectType: String, val objectId: String, val version: Long, val payload: String) {
    fun toRow() = ReceivedRow(author, objectType, objectId, version, payload)
}

@Serializable
internal data class TombstoneLine(val author: String, val objectType: String, val objectId: String, val version: Long, val removedAtMs: Long) {
    fun toRow() = ReceivedTombstoneRow(author, objectType, objectId, version, removedAtMs)
}

@Serializable
internal data class SentLine(val recipient: String, val objectKey: String, val version: Long, val contentHash: String) {
    fun toRow() = SentRow(recipient, objectKey, version, contentHash)
}

@Serializable
internal data class DeliveredLine(val grantId: String, val recipient: String, val objectKey: String) {
    fun toRow() = DeliveredKeyRow(grantId, recipient, objectKey)
}

/** A message still on its way; [wire] is the signed message, base64. */
@Serializable
internal data class OutboxLine(
    val eventId: String, val recipient: String, val kind: String, val objectType: String, val objectId: String, val objectVersion: Long,
    val grantId: String? = null, val wire: String, val createdAtMs: Long, val state: String, val attempts: Int, val nextAttemptAtMs: Long,
    val lastError: String? = null,
) {
    fun toRow() = OutboxRow(
        eventId, recipient, kind, objectType, objectId, objectVersion, grantId, Base64.getDecoder().decode(wire), createdAtMs, state,
        attempts, nextAttemptAtMs, lastError,
    )
}

@Serializable
internal data class ReceiptLine(val eventId: String, val contentHash: String, val author: String, val appliedAtMs: Long) {
    fun toRow() = ReceiptRow(eventId, contentHash, author, appliedAtMs)
}

/** Writes the identity part: [IdentityBackupContent.BUNDLE] first, then the tables page by page and the settings. */
internal class IdentityBackupWriter(
    private val db: AppDatabase,
    private val seed: ByteArray,
    private val nowMs: Long,
    private val handedOver: Boolean,
) {
    private val dao = db.identity()
    private val json = BackupContent.json

    fun write(archive: ArchiveWriter) {
        val keys = IdentityKeys.of(seed)
        val bundle = IdentityBundle(
            identityId = keys.id, publicKeyB64 = keys.publicKeyB64, seedB64 = Base64.getEncoder().encodeToString(seed), createdAtMs = nowMs,
            displayName = db.settings().get("displayName"),
            counts = mapOf(COUNT_CONTACTS to dao.contactCount(), COUNT_FAMILY_LINKS to dao.familyLinkCount()),
            handedOver = handedOver,
        )
        archive.entry(IdentityBackupContent.BUNDLE, json.encodeToString(IdentityBundle.serializer(), bundle).toByteArray(Charsets.UTF_8))
        writeRelationships(archive)
        writeExchange(archive)
        archive.entry(IdentityBackupContent.SETTINGS) { out ->
            val rows = db.backup().settings(IdentityBackupContent.settingKeys) +
                IdentityBackupContent.settingPrefixes.flatMap { dao.settingsWithPrefix(it) }
            rows.forEach { out.line(SettingLine.serializer(), SettingLine(it.key, it.value)) }
        }
    }

    /** Contacts, sharing, circles, family links, link requests, guardian approvals and plan proposals. */
    private fun writeRelationships(archive: ArchiveWriter) {
        archive.entry(IdentityBackupContent.CONTACTS) { out ->
            pages(ROWS, { dao.contactsAfter(it, ROWS) }, { it.identity }) {
                out.line(ContactLine.serializer(), ContactLine(it.identity, it.displayName, it.publicKeyB64, it.fingerprint, it.verifiedAtMs))
            }
        }
        archive.entry(IdentityBackupContent.GRANTS) { out ->
            pages(ROWS, { dao.grantsAfter(it, ROWS) }, { it.id }) { out.line(GrantLine.serializer(), GrantLine(it.id, it.revoked, it.json)) }
        }
        archive.entry(IdentityBackupContent.GROUPS) { out ->
            pages(ROWS, { dao.groupsAfter(it, ROWS) }, { it.id }) { out.line(GroupLine.serializer(), GroupLine(it.id, it.version, it.json)) }
        }
        archive.entry(IdentityBackupContent.FAMILY_LINKS) { out ->
            pages(ROWS, { dao.familyLinksAfter(it, ROWS) }, { it.id }) {
                out.line(FamilyLinkLine.serializer(), FamilyLinkLine(it.id, it.parentId, it.childId, it.status, it.version, it.json))
            }
        }
        archive.entry(IdentityBackupContent.PENDING_REQUESTS) { out ->
            pages(ROWS, { dao.pendingRequestsAfter(it, ROWS) }, { it.id }) {
                out.line(PendingRequestLine.serializer(), PendingRequestLine(it.id, it.kind, it.fromId, it.toId, it.status, it.createdAtMs, it.json))
            }
        }
        archive.entry(IdentityBackupContent.CONSENTS) { out ->
            pages(ROWS, { dao.consentsAfter(it, ROWS) }, { it.requestId }) { r ->
                out.line(
                    ConsentLine.serializer(),
                    ConsentLine(
                        r.requestId, r.role, r.peerId, r.subject, r.subjectId, r.linkId, r.permissionVersion, r.status, r.createdAtMs,
                        r.expiresAtMs, r.decidedAtMs, r.requestJson, r.proposedGrantJson, r.decisionJson,
                    ),
                )
            }
        }
        archive.entry(IdentityBackupContent.PROPOSALS) { out ->
            pages(ROWS, { dao.proposalsAfter(it, ROWS) }, { it.id }) { out.line(ProposalLine.serializer(), ProposalLine(it.id, it.planId, it.status, it.json)) }
        }
    }

    /** What was received and sent: data of others, the ledgers, messages not delivered yet and the receipts. */
    private fun writeExchange(archive: ArchiveWriter) {
        archive.entry(IdentityBackupContent.RECEIVED, ::writeReceived)
        archive.entry(IdentityBackupContent.TOMBSTONES, ::writeTombstones)
        archive.entry(IdentityBackupContent.SENT, ::writeSent)
        archive.entry(IdentityBackupContent.DELIVERED, ::writeDelivered)
        archive.entry(IdentityBackupContent.OUTBOX) { out ->
            pages(LARGE_ROWS, { dao.openOutboxAfter(it, LARGE_ROWS) }, { it.eventId }) { r ->
                out.line(
                    OutboxLine.serializer(),
                    OutboxLine(
                        r.eventId, r.recipient, r.kind, r.objectType, r.objectId, r.objectVersion, r.grantId,
                        Base64.getEncoder().encodeToString(r.wire), r.createdAtMs, r.state, r.attempts, r.nextAttemptAtMs, r.lastError,
                    ),
                )
            }
        }
        archive.entry(IdentityBackupContent.RECEIPTS) { out ->
            pages(ROWS, { dao.receiptsAfter(it, ROWS) }, { it.eventId }) {
                out.line(ReceiptLine.serializer(), ReceiptLine(it.eventId, it.contentHash, it.author, it.appliedAtMs))
            }
        }
    }

    private fun writeReceived(out: OutputStream) {
        var last: ReceivedRow? = null
        do {
            val page = dao.receivedAfter(last?.author.orEmpty(), last?.objectType.orEmpty(), last?.objectId.orEmpty(), LARGE_ROWS)
            page.forEach { out.line(ReceivedLine.serializer(), ReceivedLine(it.author, it.objectType, it.objectId, it.version, it.payload)) }
            last = page.lastOrNull() ?: last
        } while (page.size == LARGE_ROWS)
    }

    private fun writeTombstones(out: OutputStream) {
        var last: ReceivedTombstoneRow? = null
        do {
            val page = dao.tombstonesAfter(last?.author.orEmpty(), last?.objectType.orEmpty(), last?.objectId.orEmpty(), ROWS)
            page.forEach { out.line(TombstoneLine.serializer(), TombstoneLine(it.author, it.objectType, it.objectId, it.version, it.removedAtMs)) }
            last = page.lastOrNull() ?: last
        } while (page.size == ROWS)
    }

    private fun writeSent(out: OutputStream) {
        var last: SentRow? = null
        do {
            val page = dao.sentAfter(last?.recipient.orEmpty(), last?.objectKey.orEmpty(), ROWS)
            page.forEach { out.line(SentLine.serializer(), SentLine(it.recipient, it.objectKey, it.version, it.contentHash)) }
            last = page.lastOrNull() ?: last
        } while (page.size == ROWS)
    }

    private fun writeDelivered(out: OutputStream) {
        var last: DeliveredKeyRow? = null
        do {
            val page = dao.deliveredKeysAfter(last?.grantId.orEmpty(), last?.recipient.orEmpty(), last?.objectKey.orEmpty(), ROWS)
            page.forEach { out.line(DeliveredLine.serializer(), DeliveredLine(it.grantId, it.recipient, it.objectKey)) }
            last = page.lastOrNull() ?: last
        } while (page.size == ROWS)
    }

    private inline fun <T> pages(size: Int, fetch: (after: String) -> List<T>, key: (T) -> String, each: (T) -> Unit) {
        var after = ""
        do {
            val page = fetch(after)
            page.forEach(each)
            page.lastOrNull()?.let { after = key(it) }
        } while (page.size == size)
    }

    private fun <T> OutputStream.line(serializer: SerializationStrategy<T>, value: T) {
        write(json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8))
        write('\n'.code)
    }

    internal companion object {
        private const val ROWS = 500
        private const val LARGE_ROWS = 50
        const val COUNT_CONTACTS = "contacts"
        const val COUNT_FAMILY_LINKS = "familyLinks"
    }
}

/**
 * Reads the identity part during a restore. Without a takeover only [IdentityBackupContent.BUNDLE] is looked at (to
 * report it); with one, every row is inserted (never over a local row, the phone is clean anyway) and the identity's
 * settings replace the local ones: this phone's own (an age chosen at the first start, say) are dropped first, so a
 * key the identity never had does not survive. Runs inside the restore's transaction.
 */
internal class IdentityBackupReader(private val db: AppDatabase, private val takeOver: Boolean) {
    private val dao = db.identity()
    var bundle: IdentityBundle? = null
        private set
    var inserted = 0
        private set

    /** How each entry of the identity part is put back; inserts never replace a local row. */
    private val readers: Map<String, (InputStream) -> Unit> = mapOf(
        IdentityBackupContent.CONTACTS to { d -> lines(d, ContactLine.serializer()) { dao.insertContact(it.toRow()) } },
        IdentityBackupContent.GRANTS to { d -> lines(d, GrantLine.serializer()) { dao.insertGrant(it.toRow()) } },
        IdentityBackupContent.GROUPS to { d -> lines(d, GroupLine.serializer()) { dao.insertGroup(it.toRow()) } },
        IdentityBackupContent.FAMILY_LINKS to { d -> lines(d, FamilyLinkLine.serializer()) { dao.insertFamilyLink(it.toRow()) } },
        IdentityBackupContent.PENDING_REQUESTS to { d -> lines(d, PendingRequestLine.serializer()) { dao.insertPendingRequest(it.toRow()) } },
        IdentityBackupContent.CONSENTS to { d -> lines(d, ConsentLine.serializer()) { dao.insertConsent(it.toRow()) } },
        IdentityBackupContent.PROPOSALS to { d -> lines(d, ProposalLine.serializer()) { dao.insertProposal(it.toRow()) } },
        IdentityBackupContent.RECEIVED to { d -> lines(d, ReceivedLine.serializer()) { dao.insertReceived(it.toRow()) } },
        IdentityBackupContent.TOMBSTONES to { d -> lines(d, TombstoneLine.serializer()) { dao.insertTombstone(it.toRow()) } },
        IdentityBackupContent.SENT to { d -> lines(d, SentLine.serializer()) { dao.insertSent(it.toRow()) } },
        IdentityBackupContent.DELIVERED to { d -> lines(d, DeliveredLine.serializer()) { dao.insertDeliveredKey(it.toRow()) } },
        IdentityBackupContent.OUTBOX to { d -> lines(d, OutboxLine.serializer()) { dao.insertOutbox(it.toRow()) } },
        IdentityBackupContent.RECEIPTS to { d -> lines(d, ReceiptLine.serializer()) { dao.insertReceipt(it.toRow()) } },
        IdentityBackupContent.SETTINGS to { d -> lines(d, SettingLine.serializer(), ::putSetting) },
    )

    fun entry(name: String, data: InputStream) {
        when {
            name == IdentityBackupContent.BUNDLE -> readBundle(data)
            !takeOver -> Unit
            bundle == null -> throw BackupException(tr(
                "Část zálohy s identitou je poškozená (chybí její popis)",
                "The identity part of the backup is damaged (its description is missing)",
            ))
            else -> readers[name]?.invoke(data)
        }
    }

    private fun readBundle(data: InputStream) {
        bundle = decodeBackupItem(IdentityBundle.serializer(), data.readBytes().toString(Charsets.UTF_8))
            ?.takeIf { it.schema <= IdentityBackupContent.SCHEMA }
            ?: throw BackupException(tr(
                "Část zálohy s identitou je poškozená nebo z novější verze aplikace",
                "The identity part of the backup is damaged or from a newer app version",
            ))
        if (takeOver) dropLocalIdentitySettings()
    }

    /** Only the settings that belong to the identity; anything else in the part is skipped. */
    private fun putSetting(line: SettingLine): Long {
        if (!IdentityBackupContent.isIdentitySetting(line.key)) return -1L
        db.settings().put(SettingRow(line.key, line.value))
        return 0L
    }

    private fun dropLocalIdentitySettings() {
        IdentityBackupContent.settingKeys.forEach { dao.deleteSetting(it) }
        IdentityBackupContent.settingPrefixes.forEach { dao.deleteSettingsWithPrefix(it) }
    }

    private fun <T> lines(data: InputStream, serializer: DeserializationStrategy<T>, insert: (T) -> Long) {
        data.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val item = decodeBackupItem(serializer, line) ?: throw BackupException(tr("Část zálohy s identitou je poškozená", "The identity part of the backup is damaged"))
            if (insert(item) >= 0) inserted++
        }
    }

    /**
     * Audit 2026-12-22 (9, finding 31): the age record of a takeover agrees with the restored family links. An identity
     * that a verified guardian link still supervises stays MINOR, whatever the age entry of the archive says: the
     * archive is a file its owner can change, and the way out of a supervision is the guardian's release. The links
     * themselves come from the same file; a guardian's phone keeps its own copy and notices a link the child dropped.
     */
    fun enforceAgeInvariant(nowMs: Long) {
        val self = bundle?.identityId ?: return
        val guardian = db.familyLinks().allNow().asSequence()
            .mapNotNull { row ->
                runCatchingCancellable { app.pulse4.sync.Wire.json.decodeFromString(app.pulse4.sharing.FamilyLink.serializer(), row.json) }.getOrNull()
            }
            .firstOrNull {
                it.childId == self && it.status == app.pulse4.sharing.FamilyLinkStatus.VERIFIED &&
                    it.childAgeProfile == app.pulse4.sharing.AgeProfile.MINOR
            } ?: return
        val current = db.settings().get(AgeProfileManager.KEY_AGE_V2)
            ?.let { runCatchingCancellable { app.pulse4.sync.Wire.json.decodeFromString(app.pulse4.sharing.AgeProfileRecord.serializer(), it) }.getOrNull() }
        if (current?.state != app.pulse4.sharing.AgeState.MINOR) {
            val record = app.pulse4.sharing.AgeProfileRecord(
                state = app.pulse4.sharing.AgeState.MINOR,
                source = app.pulse4.sharing.AgeSource.LINK_ACCEPTED,
                atMs = nowMs,
                lockedByGuardianId = guardian.parentId,
            )
            db.settings().put(SettingRow(AgeProfileManager.KEY_AGE_V2, app.pulse4.sync.Wire.json.encodeToString(app.pulse4.sharing.AgeProfileRecord.serializer(), record)))
        }
        db.settings().put(SettingRow(AgeProfileManager.KEY_EVER_VERIFIED, "1"))
    }

    /** The checked identity of a takeover: the seed has to belong to the identity the part names. */
    fun takenOver(): Pair<IdentityBundle, ByteArray> {
        val b = bundle ?: throw BackupException(tr("Záloha neobsahuje identitu", "The backup does not contain an identity"))
        val seed = runCatchingCancellable { Base64.getDecoder().decode(b.seedB64) }.getOrNull()?.takeIf { it.size == IdentityKeys.SEED_BYTES }
        val keys = seed?.let { IdentityKeys.of(it) }?.takeIf { it.id == b.identityId && it.publicKeyB64 == b.publicKeyB64 }
        if (seed == null || keys == null) {
            throw BackupException(tr(
                "Klíč identity v záloze je poškozený nebo nepatří k identitě",
                "The identity key in the backup is damaged or does not belong to the identity",
            ))
        }
        return b to seed
    }
}
