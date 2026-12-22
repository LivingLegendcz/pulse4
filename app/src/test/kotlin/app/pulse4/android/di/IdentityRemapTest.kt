package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.DeliveredKeyRow
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.GrantRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.GuardianConsentRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.PlanRevisionRow
import app.pulse4.android.data.ReceiptRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.ReceivedTombstoneRow
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.AgeProfileRecord
import app.pulse4.sharing.AgeSource
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.ReceiptKey
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.Wire
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review I-01 / G-01: one id replaced by another everywhere this phone keeps it. */
class IdentityRemapTest {
    private val self = "5e1f".padEnd(32, '0')
    private val old = "01d0".padEnd(32, '0')
    private val new = "0e30".padEnd(32, '0')
    private val other = "07e4".padEnd(32, '0')
    private val oldKey = "b2xkLWtleQ=="
    private val newKey = "bmV3LWtleQ=="
    private val now = 1_800_000_000_000L
    private val change = IdentityChange(old, new, oldKey, newKey)

    private fun grant(id: String, recipients: Set<String>) = ShareGrant(
        id = id, ownerId = self, recipients = recipients, fields = setOf(Field.SLEEP_DURATION),
        scope = TimeScope.from(LocalDate.of(2026, 1, 1)), createdAtMs = 1L,
    )

    private fun outboxRow(eventId: String, recipient: String, kind: String, payload: String, author: String = self, state: DeliveryState = DeliveryState.QUEUED): OutboxRow {
        val msg = MessageBuilder(author) { eventId }.build(recipient, kind, "obj", "o-$eventId", 3L, payload, now)
        return OutboxRow(eventId, recipient, kind, "obj", "o-$eventId", 3L, null, Wire.encode(msg), now, state.name, 2, now + 9_999, "boom")
    }

    private fun seed(db: AppDatabase) {
        db.contacts().upsert(ContactRow(old, "Anna", oldKey, "fp-old", 100L))
        db.contacts().upsert(ContactRow(other, "Bob", "b3RoZXI=", "fp-other", 50L))
        db.grants().upsert(GrantRow("g-anna", false, Wire.json.encodeToString(ShareGrant.serializer(), grant("g-anna", setOf(old, other)))))
        db.grants().upsert(GrantRow("g-bob", false, Wire.json.encodeToString(ShareGrant.serializer(), grant("g-bob", setOf(other)))))
        val mine = Group("c-mine", "Mine", self, self, setOf(self, old, other), 4L, admins = setOf(self))
        val theirs = Group("c-theirs", "Theirs", old, old, setOf(old, self), 7L, admins = setOf(old))
        db.grants().upsertGroup(GroupRow(mine.id, mine.version, Wire.json.encodeToString(Group.serializer(), mine)))
        db.grants().upsertGroup(GroupRow(theirs.id, theirs.version, Wire.json.encodeToString(Group.serializer(), theirs)))
        val link = FamilyLink("fl", parentId = self, childId = old, status = FamilyLinkStatus.VERIFIED, childAgeProfile = AgeProfile.MINOR, createdAtMs = 1L, verifiedAtMs = 2L, initiatorId = old)
        db.familyLinks().upsert(FamilyLinkRow("fl", self, old, "VERIFIED", 2L, Wire.json.encodeToString(FamilyLink.serializer(), link)))
        db.pendingRequests().upsert(PendingRequestRow("p-circle", "CIRCLE_INVITE", old, self, "PENDING", 1L, """{"from":"$old"}"""))
        // The kind the app really writes for a request for a family link (`GuardianConsentService`).
        db.pendingRequests().upsert(PendingRequestRow("p-family", "FAMILY_LINK_REQUEST", old, self, "PENDING", 1L, """{"from":"$old"}"""))
        db.plans().insertRevision(PlanRevisionRow("plan-x", 1L, """{"planId":"plan-x","ownerId":"$old","authorId":"$old","n":1}"""))
        db.outbox().insert(outboxRow("e-data", old, Kinds.MEMBERSHIP_UPDATE, """{"members":["$old","$self"]}""", state = DeliveryState.STORED_IN_PROPAGATION))
        db.outbox().insert(outboxRow("e-proj", old, Kinds.PROJECTION_UPSERT, """{"x":1}"""))
        db.outbox().insert(outboxRow("e-signed", old, Kinds.GUARDIAN_CONSENT_APPROVED, """{"childId":"$old"}"""))
        db.outbox().insert(outboxRow("e-bob", other, Kinds.MEMBERSHIP_UPDATE, """{"members":["$old"]}"""))
        db.inbox().putObject(ReceivedRow(old, "daily", "2026-01-01", 5L, """{"ownerId":"$old"}"""))
        db.inbox().putObject(ReceivedRow(new, "daily", "2026-01-01", 9L, """{"ownerId":"$new","fresh":true}"""))
        db.inbox().putObject(ReceivedRow(old, "daily", "2026-01-02", 4L, """{"ownerId":"$old"}"""))
        db.inbox().putTombstone(ReceivedTombstoneRow(old, "activity", "a1", 3L, now))
        db.inbox().insertReceipt(ReceiptRow(ReceiptKey.of(old, "ev1"), "h", old, now))
        db.deliveredKeys().insert(DeliveredKeyRow("g-anna", old, "daily/2026-01-01"))
        db.inbox().putSent(SentRow(old, "daily/2026-01-01", 6L, "hash-6"))
        db.settings().put(SettingRow("childRecipientIdentity", old))
        db.settings().put(SettingRow("share.recipientSilence", """{"$old":{"since":1}}"""))
        db.settings().put(SettingRow("family.child_withings_uid.$old", "w-123"))
        db.settings().put(SettingRow("share.planner.state", """{"fingerprint":"f","contacts":{"$old":100,"$other":50}}"""))
        db.settings().put(
            SettingRow("ageProfile.v2", Wire.json.encodeToString(AgeProfileRecord.serializer(), AgeProfileRecord(AgeState.MINOR, AgeSource.LINK_ACCEPTED, 1L, old))),
        )
        db.guardianConsents().upsert(
            GuardianConsentRow("r1", "GUARDIAN_IN", old, "SHARE_GRANT", "g", null, 1L, "APPROVED", 1L, 2L, null, """{"childId":"$old"}""", null, null),
        )
    }

    @Test
    fun `a signed rotation moves every relationship to the new identity`() = withJdbcRoomDb { db ->
        seed(db)
        val report = IdentityRemap(db).apply(change, RemapScope.SIGNED, self, now)

        assertNull(db.contacts().get(old))
        val moved = db.contacts().get(new)!!
        assertEquals("Anna", moved.displayName)
        assertEquals(newKey, moved.publicKeyB64)
        assertEquals(100L, moved.verifiedAtMs)

        val g = Wire.json.decodeFromString(ShareGrant.serializer(), db.grants().get("g-anna")!!.json)
        assertEquals(setOf(new, other), g.recipients)
        assertEquals(setOf("g-anna"), report.changedGrantIds)

        val theirs = Wire.json.decodeFromString(Group.serializer(), db.grants().group("c-theirs")!!.json)
        assertEquals(new, theirs.adminId)
        assertEquals(setOf(new, self), theirs.members)
        assertEquals(listOf("c-mine"), report.administeredGroups.map { it.id }, "only circles this phone administers are re-broadcast")

        val link = db.familyLinks().get("fl")!!
        assertEquals(new, link.childId)
        assertEquals(new, Wire.json.decodeFromString(FamilyLink.serializer(), link.json).initiatorId)
        assertEquals(new, db.pendingRequests().get("p-family")!!.fromId)
        assertTrue(db.plans().head("plan-x")!!.json.contains(""""ownerId":"$new""""))

        // Open messages to the old identity leave again to the new one, with their payload and hash updated.
        val data = db.outbox().find("e-data")!!
        assertEquals(new, data.recipient)
        assertEquals(DeliveryState.QUEUED.name, data.state)
        assertEquals(0, data.attempts)
        val decoded = Wire.decode(data.wire)!!
        assertEquals(new, decoded.envelope.recipient)
        assertEquals(Wire.hashOf(decoded.payload), decoded.envelope.contentHash)
        assertTrue(decoded.payload.contains(new) && !decoded.payload.contains(old))
        val projection = db.outbox().find("e-proj")!!
        assertEquals(new to DeliveryState.QUEUED.name, projection.recipient to projection.state, "shared data on its way follows the identity")
        assertEquals(old, db.outbox().find("e-signed")!!.recipient, "a signed payload is never rewritten")
        assertEquals(other, db.outbox().find("e-bob")!!.recipient)
        assertTrue(Wire.decode(db.outbox().find("e-bob")!!.wire)!!.payload.contains(new))

        // Received data: merged by version, tombstones and receipts follow the author.
        assertEquals(9L, db.inbox().received(new, "daily", "2026-01-01")!!.version)
        assertEquals(4L, db.inbox().received(new, "daily", "2026-01-02")!!.version)
        assertNull(db.inbox().received(old, "daily", "2026-01-02"))
        assertEquals(3L, db.inbox().tombstoneVersion(new, "activity", "a1"))
        assertNull(db.inbox().tombstoneVersion(old, "activity", "a1"))
        assertNotNull(db.inbox().receiptHashBy(ReceiptKey.of(new, "ev1"), new))

        // The ledger and the delivered keys follow as they are: the rotated identity still holds what was sent to it,
        // and the planner does not mistake the new id for a new pairing.
        val sent = db.inbox().sent(new, "daily/2026-01-01")!!
        assertEquals(6L, sent.version)
        assertEquals("hash-6", sent.contentHash)
        assertTrue(db.settings().get("share.planner.state")!!.contains("\"$new\":100"))
        assertTrue("share.planner.state" in report.settingKeys)
        assertEquals(listOf(new), db.deliveredKeys().forGrant("g-anna").map { it.recipient })

        assertEquals(new, db.settings().get("childRecipientIdentity"))
        assertTrue(db.settings().get("share.recipientSilence")!!.contains(new))
        assertEquals("w-123", db.settings().get("family.child_withings_uid.$new"))
        assertNull(db.settings().get("family.child_withings_uid.$old"))
        val age = Wire.json.decodeFromString(AgeProfileRecord.serializer(), db.settings().get("ageProfile.v2")!!)
        assertEquals(new, age.lockedByGuardianId)

        val consent = db.guardianConsents().get("r1")!!
        assertEquals(old, consent.peerId, "signed consent records are never rewritten")
        assertTrue(consent.requestJson.contains(old))
    }

    @Test
    fun `an in-person confirmation leaves family links and circles of others alone`() = withJdbcRoomDb { db ->
        seed(db)
        db.contacts().upsert(ContactRow(new, "Anna (new phone)", newKey, "fp-new", 900L))
        IdentityRemap(db).apply(IdentityChange(old, new), RemapScope.IN_PERSON, self, now)

        val merged = db.contacts().get(new)!!
        assertEquals("Anna", merged.displayName, "the name the user gave the contact stays")
        assertEquals(100L, merged.verifiedAtMs)
        assertEquals(old, db.familyLinks().get("fl")!!.childId)
        assertEquals(old, db.pendingRequests().get("p-family")!!.fromId)
        assertEquals(new, db.pendingRequests().get("p-circle")!!.fromId)
        val theirs = Wire.json.decodeFromString(Group.serializer(), db.grants().group("c-theirs")!!.json)
        assertEquals(old, theirs.adminId, "a circle of someone else changes only through its admin")
        val mine = Wire.json.decodeFromString(Group.serializer(), db.grants().group("c-mine")!!.json)
        assertEquals(setOf(self, new, other), mine.members)
        assertEquals("w-123", db.settings().get("family.child_withings_uid.$old"))
        // A new phone lost what was shared with the old one: everything is compared and sent again.
        assertEquals(SentMarkers.RESET, db.inbox().sent(new, "daily/2026-01-01")!!.contentHash)
        assertEquals(DeliveryState.CANCELLED.name, db.outbox().find("e-proj")!!.state, "the planner sends projections again")
        assertTrue(db.settings().get("share.planner.state")!!.contains("\"$old\":100"), "the new id counts as a new pairing")
    }

    @Test
    fun `the own rotation changes the author of queued messages and drops what the old key signed`() = withJdbcRoomDb { db ->
        db.outbox().insert(outboxRow("own-data", other, Kinds.MEMBERSHIP_UPDATE, """{"members":["$old"]}""", author = old, state = DeliveryState.HANDED_TO_TRANSPORT))
        db.outbox().insert(outboxRow("own-signed", other, Kinds.GUARDIAN_CONSENT_REVOKED, """{"guardianId":"$old"}""", author = old))
        val ownGroup = Group("c", "C", old, old, setOf(old, other), 2L, admins = setOf(old))
        db.grants().upsertGroup(GroupRow("c", 2L, Wire.json.encodeToString(Group.serializer(), ownGroup)))

        val report = IdentityRemap(db).apply(change, RemapScope.OWN, old, now)

        val data = db.outbox().find("own-data")!!
        assertEquals(DeliveryState.QUEUED.name, data.state)
        assertEquals(new, Wire.decode(data.wire)!!.envelope.author)
        assertEquals(DeliveryState.CANCELLED.name, db.outbox().find("own-signed")!!.state)
        assertEquals(listOf("c"), report.administeredGroups.map { it.id })
    }

    @Test
    fun `rows kept under both identities are merged and do not stop the change`() = withJdbcRoomDb { db ->
        seed(db)
        // The new identity was paired on its own before the change: it is a contact, sits in the same circle and grant,
        // and the same event was taken from both identities (the person sent their queue again from the new one).
        db.contacts().upsert(ContactRow(new, "", newKey, "fp-new", 200L))
        db.grants().upsert(GrantRow("g-both", false, Wire.json.encodeToString(ShareGrant.serializer(), grant("g-both", setOf(old, new)))))
        val both = Group("c-both", "Both", self, self, setOf(self, old, new), 2L, admins = setOf(self))
        db.grants().upsertGroup(GroupRow(both.id, both.version, Wire.json.encodeToString(Group.serializer(), both)))
        db.inbox().insertReceipt(ReceiptRow(ReceiptKey.of(new, "ev1"), "h", new, now + 1))
        db.deliveredKeys().insert(DeliveredKeyRow("g-anna", new, "daily/2026-01-01"))
        db.settings().put(SettingRow("share.recipientSilence", """{"$old":{"since":1},"$new":{"since":2}}"""))

        IdentityRemap(db).apply(change, RemapScope.IN_PERSON, self, now)

        val contact = assertNotNull(db.contacts().get(new))
        assertEquals("Anna" to 100L, contact.displayName to contact.verifiedAtMs, "the name of the old contact and the earlier pairing stay")
        assertNull(db.contacts().get(old))
        val grant = Wire.json.decodeFromString(ShareGrant.serializer(), db.grants().allNow().single { it.id == "g-both" }.json)
        assertEquals(setOf(new), grant.recipients)
        val circle = Wire.json.decodeFromString(Group.serializer(), db.grants().groupsNow().single { it.id == "c-both" }.json)
        assertEquals(setOf(self, new), circle.members)
        assertNull(db.inbox().receiptHashBy(ReceiptKey.of(old, "ev1"), old))
        assertNotNull(db.inbox().receiptHashBy(ReceiptKey.of(new, "ev1"), new))
        assertEquals(listOf(new), db.deliveredKeys().forGrant("g-anna").map { it.recipient })
        assertTrue(old !in db.settings().get("share.recipientSilence").orEmpty())
    }

    @Test
    fun `json remap replaces exact ids and keys only`() {
        val raw = """{"a":"$old","plan":"plan-${old.take(8)}","map":{"$old":1},"list":["$old","x"],"n":12}"""
        val out = JsonIds.remap(raw, mapOf(old to new))
        assertEquals("""{"a":"$new","plan":"plan-${old.take(8)}","map":{"$new":1},"list":["$new","x"],"n":12}""", out)
        assertEquals("not json $old", JsonIds.remap("not json $old", mapOf(old to new)))
    }
}
