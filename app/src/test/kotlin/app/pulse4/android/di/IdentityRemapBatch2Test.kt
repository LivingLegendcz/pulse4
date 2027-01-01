package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleCharterStore
import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.GrantRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.PendingRequestRow
import app.pulse4.android.data.PlanRevisionRow
import app.pulse4.android.data.ProposalRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.ReceivedTombstoneRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.StoredCircleCharter
import app.pulse4.android.data.groupJsonAuthor
import app.pulse4.android.data.groupJsonOp
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.android.data.groupRowWithOp
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.AdminHandover
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleCharters
import app.pulse4.sharing.CircleHistory
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.CapabilityExchange
import app.pulse4.sync.CircleWire
import app.pulse4.sync.ContactHelloPayload
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MemberKey
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.PeerCapabilities
import app.pulse4.sync.PeerCapabilityBook
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import java.time.LocalDate
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/**
 * Review I-01 at the integration of batch 2: what the other areas of the batch keep on the phone (circles with their
 * causal counts, parked invitations, the signed admin history, keys an admin passed on, capabilities of contacts,
 * messages that wait for a contact's update, plans and proposals) follows a changed identity, or is left alone on
 * purpose. The identities here are real: a key an admin passed on moves only to the identity it derives to.
 */
class IdentityRemapBatch2Test {
    private val self = "5e1f".padEnd(32, '0')
    private val other = "07e4".padEnd(32, '0')
    private val oldKeys = IdentityKeys.of(ByteArray(IdentityKeys.SEED_BYTES) { (it + 1).toByte() })
    private val newKeys = IdentityKeys.of(ByteArray(IdentityKeys.SEED_BYTES) { (it + 101).toByte() })
    private val thirdKeys = IdentityKeys.of(ByteArray(IdentityKeys.SEED_BYTES) { (it + 201).toByte() })
    private val old = oldKeys.id
    private val new = newKeys.id
    private val now = 1_800_000_000_000L
    private val signed = IdentityChange(old, new, oldKeys.publicKeyB64, newKeys.publicKeyB64)
    private val lenient = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun group(db: AppDatabase, id: String): Group = Wire.json.decodeFromString(Group.serializer(), db.grants().group(id)!!.json)

    private fun signedRecord(circleId: String, draft: CharterRecord, keys: IdentityKeys): CharterRecord =
        draft.copy(sig = Base64.getEncoder().encodeToString(keys.sign(draft.canonical(circleId))))

    /** A circle the old identity founded, with its signed first record. */
    private fun founded(): Pair<Group, CircleCharter> {
        val nonce = "0f".repeat(16)
        val id = CircleIds.derive(old, nonce)
        val charter = CircleCharter(mapOf(old to oldKeys.publicKeyB64), listOf(signedRecord(id, CircleCharters.genesis(old, nonce, now), oldKeys)))
        return Group(id, "Swim", old, old, setOf(old, self), 1L, admins = setOf(old)) to charter
    }

    private fun outboxRow(
        eventId: String,
        recipient: String,
        kind: String,
        payload: String,
        author: String = self,
        state: DeliveryState = DeliveryState.QUEUED,
        lastError: String? = "boom",
    ): OutboxRow {
        val msg = MessageBuilder(author) { eventId }.build(recipient, kind, "obj", "o-$eventId", 3L, payload, now)
        return OutboxRow(eventId, recipient, kind, "obj", "o-$eventId", 3L, null, Wire.encode(msg), now, state.name, 2, now + 9_999, lastError)
    }

    /** A message its recipient's app did not understand: it waits until that app is updated (review I-09). */
    private fun waiting(eventId: String, recipient: String, kind: String, payload: String, author: String = self) =
        outboxRow(eventId, recipient, kind, payload, author, DeliveryState.REJECTED_BY_PEER, "UNKNOWN_SCHEMA")

    // ------------------------------------------------------------------ circles

    @Test
    fun `in a circle's history the old identity leaves and the new one goes on with the longer history`() = withJdbcRoomDb { db ->
        val circle = Group(
            id = "c-hist", name = "Run", ownerId = other, adminId = other, members = setOf(other, old, self), version = 5L,
            admins = setOf(other, old), pendingAdminHandover = AdminHandover(old, other, 1L, 2L),
            // The new identity sat in the circle on its own before: both ids have a history.
            removals = mapOf(old to 3, new to 1, other to 2), demotions = mapOf(old to 1, new to 4),
            adminClaim = AdminClaim(claimantId = old, claimedAtMs = 10L, effectiveAtMs = 20L, keptBy = old),
        )
        val waitingMember = Group("c-invited", "Kids", other, other, setOf(other, old, self), 2L, admins = setOf(other), invited = setOf(old))
        db.grants().upsertGroup(groupRowWithAuthor(circle, old))
        db.grants().upsertGroup(groupRowWithAuthor(waitingMember, other))

        IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        val after = group(db, "c-hist")
        assertEquals(setOf(other, new, self), after.members)
        assertEquals(setOf(other, new), after.admins)
        assertEquals(mapOf(old to 4, new to 3, other to 2), after.removals, "a plain renaming would let the shorter history of the new id win")
        assertEquals(mapOf(old to 2, new to 4), after.demotions)
        assertEquals(7 to 9, after.causalLength(new) to after.roleLength(new), "a copy from before the member's third removal cannot bring it back")
        assertEquals(8 to 4, after.causalLength(old) to after.roleLength(old), "the old identity left and lost the role, for every copy that still lists it")
        assertEquals(AdminHandover(new, other, 1L, 2L), after.pendingAdminHandover)
        assertEquals(AdminClaim(new, 10L, 20L, keptBy = new), after.adminClaim)
        assertEquals(new, groupJsonAuthor(db.grants().group("c-hist")!!.json), "the copy still says who it came from")
        val invited = group(db, "c-invited")
        assertEquals(setOf(new) to mapOf(old to 1), invited.invited to invited.removals)
        assertEquals(emptyMap(), invited.demotions, "a plain member had no role to lose")
        assertEquals(other, groupJsonAuthor(db.grants().group("c-invited")!!.json))
    }

    @Test
    fun `a device that could not follow the change takes the old identity out when the admin's copy arrives`() = withJdbcRoomDb { db ->
        // The admin confirmed the new identity in person: nobody else in the circle can check that.
        val before = Group("c-crdt", "Run", self, self, setOf(self, old, other), 4L, admins = setOf(self, old))
        db.grants().upsertGroup(groupRowWithOp(before, null))
        db.contacts().upsert(ContactRow(old, "Anna", oldKeys.publicKeyB64, "fp", 1L))
        db.contacts().upsert(ContactRow(new, "Anna", newKeys.publicKeyB64, "fp2", 2L))

        val report = IdentityRemap(db).apply(signed, RemapScope.IN_PERSON, self, now)

        val sent = report.administered.single().after.copy(version = 5L)
        val atMember = CircleMerge.merge(stored = before, storedFromPeer = true, incoming = sent, op = CircleMerge.between(before, sent)).group
        assertEquals(setOf(self, new, other), atMember.members, "without the mark of its leaving the old identity would stay next to the new one for good")
        assertEquals(setOf(self, new), atMember.effectiveAdmins)
        // Whatever the order: a copy from before the change that comes late brings the old identity back nowhere.
        assertEquals(setOf(self, new, other), CircleHistory.join(sent, before).members)
        assertEquals(setOf(self, new, other), CircleHistory.join(before, sent).members)
        assertEquals(setOf(self, new), CircleHistory.join(before, sent).effectiveAdmins)
    }

    @Test
    fun `an identity that had left a circle before keeps its mark and hands nothing to the new one`() = withJdbcRoomDb { db ->
        // This phone removed the old identity itself; the change that says so still waits to be sent.
        val was = Group("c-left", "Run", self, self, setOf(self, old, other), 4L, admins = setOf(self))
        val now2 = was.copy(members = setOf(self, other), version = 5L, removals = mapOf(old to 1))
        val row = groupRowWithOp(now2, CircleMerge.between(was, now2))
        db.grants().upsertGroup(row)

        val report = IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        assertEquals(row.json, db.grants().group("c-left")!!.json, "the removal of the old identity is told as it happened")
        assertEquals(emptyList(), report.administered, "and nothing is sent about a circle that did not change")
    }

    @Test
    fun `a circle this phone saved itself forgets the change it was saved with`() = withJdbcRoomDb { db ->
        val base = Group("c-own", "Mine", self, self, setOf(self, other), 3L, admins = setOf(self))
        val mine = base.copy(members = base.members + old, version = 4L)
        db.grants().upsertGroup(groupRowWithOp(mine, CircleMerge.between(base, mine)))
        val plain = Group("c-plain", "Plain", self, self, setOf(self, old), 2L, admins = setOf(self))
        db.grants().upsertGroup(groupRowWithOp(plain, null))
        assertEquals(setOf(old), groupJsonOp(db.grants().group("c-own")!!.json)?.addedMembers, "precondition: the change names the old id")

        val report = IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        val after = group(db, "c-own")
        assertEquals(setOf(self, other, new), after.members)
        val row = db.grants().group("c-own")!!
        assertEquals(CircleMerge.unchanged(after), groupJsonOp(row.json), "sent again, the old change would add a member that no longer exists")
        assertNull(groupJsonAuthor(row.json), "it stays a copy of this phone")
        assertNull(groupJsonOp(db.grants().group("c-plain")!!.json))
        assertEquals(setOf(self, new), group(db, "c-plain").members)
        assertEquals(setOf("c-own", "c-plain"), report.administered.mapTo(HashSet()) { it.after.id })
        assertEquals(setOf(self, other, old), report.administered.single { it.after.id == "c-own" }.before.members)
    }

    // ------------------------------------------------------------------ waiting rows

    @Test
    fun `an invitation to a circle moves to the id of its inviter's new identity with its signed history untouched`() = withJdbcRoomDb { db ->
        val (circle, charter) = founded()
        val parked = ParkedInvitation(
            group = circle, charter = charter,
            keys = mapOf(other to MemberKey("b3RoZXI=", "Bob"), old to MemberKey(oldKeys.publicKeyB64, "Anna")), keysFrom = old,
        )
        val oldRow = CircleInvitations.rowId(circle.id, old)
        db.pendingRequests().upsert(
            PendingRequestRow(oldRow, CircleInvitations.KIND, old, self, "PENDING", 5L, lenient.encodeToString(ParkedInvitation.serializer(), parked)),
        )

        IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        assertNull(db.pendingRequests().get(oldRow))
        val row = assertNotNull(db.pendingRequests().get(CircleInvitations.rowId(circle.id, new)), "a later copy from the new identity finds its invitation")
        assertEquals(listOf(new, self, "PENDING"), listOf(row.fromId, row.toId, row.status))
        val moved = lenient.decodeFromString(ParkedInvitation.serializer(), row.json)
        assertEquals(new, moved.group.adminId)
        assertEquals(setOf(new, self), moved.group.members)
        assertEquals(new, moved.keysFrom)
        assertEquals(MemberKey(newKeys.publicKeyB64, "Anna"), moved.keys[new], "a passed-on key is bound to its identity: both change together")
        // The history is signed by the old key about the old id. Renamed, no record would pass its signature.
        assertEquals(charter, moved.charter)
        assertEquals(old, CircleCharters.evaluate(circle.id, moved.charter, CharterSignatures()).founder)
    }

    @Test
    fun `an invitation that moves onto another one keeps the one that still waits or else the newer one`() = withJdbcRoomDb { db ->
        fun put(circleId: String, from: String, status: String, at: Long, mark: String) = db.pendingRequests().upsert(
            PendingRequestRow(CircleInvitations.rowId(circleId, from), CircleInvitations.KIND, from, self, status, at, """{"mark":"$mark","from":"$from"}"""),
        )
        // The new identity sent its own copy before this phone learned that it is the old one.
        put("c1-a", old, "REJECTED", 5L, "declined-old"); put("c1-a", new, "PENDING", 3L, "waiting-new")
        put("c1-b", old, "PENDING", 5L, "waiting-old"); put("c1-b", new, "REJECTED", 9L, "declined-new")
        put("c1-c", old, "REJECTED", 5L, "older"); put("c1-c", new, "REJECTED", 9L, "newer")
        put("c1-d", old, "ACCEPTED", 9L, "newer"); put("c1-d", new, "REJECTED", 5L, "older")

        IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        fun kept(circleId: String) = db.pendingRequests().get(CircleInvitations.rowId(circleId, new))!!
        assertEquals(emptyList(), db.pendingRequests().allNow().filter { it.id.endsWith("|$old") || it.fromId == old })
        assertEquals("PENDING" to true, kept("c1-a").status to kept("c1-a").json.contains("waiting-new"))
        assertEquals("PENDING" to true, kept("c1-b").status to kept("c1-b").json.contains("waiting-old"))
        assertTrue(kept("c1-b").json.contains(new) && !kept("c1-b").json.contains(old))
        assertTrue(kept("c1-c").json.contains("newer"))
        assertEquals("ACCEPTED", kept("c1-d").status)
        assertEquals(4, db.pendingRequests().allNow().size)
    }

    @Test
    fun `a notice about a child's circle follows the child only when the family link does`() {
        val notice = CircleMembersNotice(circleId = "c-kid", circleName = "Kids", added = listOf(NoticedMember(other, "Bob")), memberCount = 3, sentAtMs = 7L)
        fun seed(db: AppDatabase) = db.pendingRequests().upsert(
            PendingRequestRow(
                CircleGuardianNotices.rowId(old, "c-kid"), CircleGuardianNotices.KIND, old, self, CircleGuardianNotices.UNSEEN, 7L,
                lenient.encodeToString(CircleMembersNotice.serializer(), notice),
            ),
        )
        withJdbcRoomDb { db ->
            seed(db)
            IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)
            assertNull(db.pendingRequests().get(CircleGuardianNotices.rowId(old, "c-kid")))
            val row = assertNotNull(db.pendingRequests().get(CircleGuardianNotices.rowId(new, "c-kid")), "the next notice of the child adds to this one")
            assertEquals(listOf(new, self, CircleGuardianNotices.UNSEEN), listOf(row.fromId, row.toId, row.status))
        }
        withJdbcRoomDb { db ->
            seed(db)
            db.contacts().upsert(ContactRow(old, "Kid", oldKeys.publicKeyB64, "fp", 1L))
            db.contacts().upsert(ContactRow(new, "Kid", newKeys.publicKeyB64, "fp2", 2L))
            IdentityRemap(db).apply(signed, RemapScope.IN_PERSON, self, now)
            assertEquals(old, db.pendingRequests().get(CircleGuardianNotices.rowId(old, "c-kid"))?.fromId, "it stays with the link it belongs to")
            assertNull(db.pendingRequests().get(CircleGuardianNotices.rowId(new, "c-kid")))
        }
    }

    @Test
    fun `the ids of waiting rows change only where they name the changed identity`() {
        assertEquals("circle-join-c1-x|$new", CircleInvitations.rowIdAfter(CircleInvitations.rowId("c1-x", old), old, new))
        assertEquals(CircleInvitations.rowId("c1-x", other), CircleInvitations.rowIdAfter(CircleInvitations.rowId("c1-x", other), old, new))
        assertEquals("p-$old", CircleInvitations.rowIdAfter("p-$old", old, new), "another kind of row keeps its id")
        assertEquals(CircleGuardianNotices.rowId(new, "c-$old"), CircleGuardianNotices.rowIdAfter(CircleGuardianNotices.rowId(old, "c-$old"), old, new))
        assertEquals(CircleGuardianNotices.rowId(other, "c1"), CircleGuardianNotices.rowIdAfter(CircleGuardianNotices.rowId(other, "c1"), old, new))
        // The kinds the app really writes: a link request used to be listed under a name no row has.
        assertEquals(setOf("GUARDIAN_LINK_AWAITING_ADD", "FAMILY_LINK_REQUEST", "CIRCLE_MEMBERS_NOTICE"), IdentityRemap.FAMILY_REQUEST_KINDS)
    }

    // ------------------------------------------------------------------ the queue

    @Test
    fun `a queued circle update names the new identity but carries the signed history as it was`() = withJdbcRoomDb { db ->
        val (circle, charter) = founded()
        val payload = CircleWire.encode(
            circle.copy(members = circle.members + other), CircleMerge.unchanged(circle),
            keys = mapOf(old to MemberKey(oldKeys.publicKeyB64, "Anna")), charter = charter,
        )
        db.outbox().insert(outboxRow("e-update", other, Kinds.MEMBERSHIP_UPDATE, payload))

        IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        val decoded = Wire.decode(db.outbox().find("e-update")!!.wire)!!
        assertEquals(Wire.hashOf(decoded.payload), decoded.envelope.contentHash)
        val sent = Wire.json.decodeFromString(Group.serializer(), decoded.payload)
        assertEquals(new, sent.adminId)
        assertEquals(mapOf(new to MemberKey(newKeys.publicKeyB64, "Anna")), CircleWire.readKeys(decoded.payload))
        assertEquals(charter, CircleWire.readCharter(decoded.payload))
        assertEquals(old, CircleCharters.evaluate(circle.id, CircleWire.readCharter(decoded.payload), CharterSignatures()).founder)
    }

    @Test
    fun `messages that wait for a contact's update follow the contact and keep waiting`() = withJdbcRoomDb { db ->
        db.outbox().insert(waiting("w-plan", old, Kinds.PLAN_REVISION, """{"ownerId":"$self"}"""))
        db.outbox().insert(waiting("w-data", old, Kinds.PROJECTION_UPSERT, """{"x":1}"""))
        db.outbox().insert(waiting("w-other", other, Kinds.PLAN_REVISION, """{"athleteId":"$old"}"""))
        db.outbox().insert(outboxRow("refused", old, Kinds.PLAN_REVISION, "{}", state = DeliveryState.REJECTED_BY_PEER, lastError = "NOT_PERMITTED"))

        IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        for (id in listOf("w-plan", "w-data")) {
            val row = db.outbox().find(id)!!
            assertEquals(listOf(new, DeliveryState.REJECTED_BY_PEER.name, "UNKNOWN_SCHEMA"), listOf(row.recipient, row.state, row.lastError), id)
            assertEquals(2 to now + 9_999, row.attempts to row.nextAttemptAtMs, "nothing is sent before the contact says it understands the kind")
            assertEquals(new, Wire.decode(row.wire)!!.envelope.recipient)
        }
        val toOther = db.outbox().find("w-other")!!
        assertEquals(other to DeliveryState.REJECTED_BY_PEER.name, toOther.recipient to toOther.state)
        assertTrue(Wire.decode(toOther.wire)!!.payload.contains(new))
        assertEquals(old, db.outbox().find("refused")!!.recipient, "a message refused for good is history and stays as it is")
        assertEquals(setOf("w-plan", "w-data", "w-other"), db.outbox().awaitingPeerUpgrade().mapTo(HashSet()) { it.eventId })
        // The new identity announces what its app understands: the message leaves to it.
        assertEquals(1, OutboxManager(RoomOutboxStore(db)).requeueRejectedByPeer(new, setOf(Kinds.PLAN_REVISION), now + 1))
        assertEquals(DeliveryState.QUEUED.name, db.outbox().find("w-plan")!!.state)
    }

    @Test
    fun `shared data that waits for a contact's update is dropped when the new identity may be another phone`() = withJdbcRoomDb { db ->
        db.contacts().upsert(ContactRow(old, "Anna", oldKeys.publicKeyB64, "fp", 1L))
        db.contacts().upsert(ContactRow(new, "Anna", newKeys.publicKeyB64, "fp2", 2L))
        db.outbox().insert(waiting("w-data", old, Kinds.PROJECTION_UPSERT, """{"x":1}"""))
        db.outbox().insert(waiting("w-plan", old, Kinds.PLAN_REVISION, """{"ownerId":"$self"}"""))

        IdentityRemap(db).apply(signed, RemapScope.IN_PERSON, self, now)

        assertEquals(DeliveryState.CANCELLED.name, db.outbox().find("w-data")!!.state, "the planner compares and sends the shared data again")
        val plan = db.outbox().find("w-plan")!!
        assertEquals(listOf(new, DeliveryState.REJECTED_BY_PEER.name, "UNKNOWN_SCHEMA"), listOf(plan.recipient, plan.state, plan.lastError))
    }

    @Test
    fun `the own rotation re-authors what waits in the queue including the greeting with the own key`() = withJdbcRoomDb { db ->
        val hello = Wire.json.encodeToString(ContactHelloPayload.serializer(), ContactHelloPayload(pub = oldKeys.publicKeyB64, name = "Me", t = "invite-token"))
        db.outbox().insert(outboxRow("hello", other, Kinds.CONTACT_HELLO, hello, author = old))
        db.outbox().insert(waiting("w-own", other, Kinds.PLAN_REVISION, """{"ownerId":"$old"}""", author = old))
        db.outbox().insert(waiting("w-signed", other, Kinds.GUARDIAN_CONSENT_REVOKED, """{"guardianId":"$old"}""", author = old))

        IdentityRemap(db).apply(signed, RemapScope.OWN, old, now)

        val greeting = Wire.decode(db.outbox().find("hello")!!.wire)!!
        assertEquals(new, greeting.envelope.author)
        val sent = Wire.json.decodeFromString(ContactHelloPayload.serializer(), greeting.payload)
        assertEquals(listOf(newKeys.publicKeyB64, "Me", "invite-token"), listOf(sent.pub, sent.name, sent.t), "a greeting with the old key would be refused: the key must be the sender's")
        assertEquals(DeliveryState.QUEUED.name, db.outbox().find("hello")!!.state)
        val own = db.outbox().find("w-own")!!
        assertEquals(DeliveryState.REJECTED_BY_PEER.name to "UNKNOWN_SCHEMA", own.state to own.lastError)
        val ownWire = Wire.decode(own.wire)!!
        assertEquals(new, ownWire.envelope.author)
        assertTrue(ownWire.payload.contains(new) && !ownWire.payload.contains(old))
        assertEquals(DeliveryState.CANCELLED.name, db.outbox().find("w-signed")!!.state, "what the old key signed cannot leave under the new one")
    }

    // ------------------------------------------------------------------ settings

    private fun memberKeys(db: AppDatabase): List<CircleMemberKey> = CircleMemberKeys.decode(db.settings().get(CircleMemberKeys.KEY))

    private fun putMemberKeys(db: AppDatabase, vararg keys: CircleMemberKey) =
        db.settings().put(SettingRow(CircleMemberKeys.KEY, CircleMemberKeys.encode(keys.toList())))

    private val passedOn = CircleMemberKey(old, oldKeys.publicKeyB64, "Anna", vouchedBy = other, circleId = "c1", learnedAtMs = 5L, unusedSinceMs = 7L)
    private val vouchedByOld = CircleMemberKey(thirdKeys.id, thirdKeys.publicKeyB64, "Tom", vouchedBy = old, circleId = "c1", learnedAtMs = 6L)

    @Test
    fun `a key an admin passed on follows a signed rotation with the new key`() = withJdbcRoomDb { db ->
        putMemberKeys(db, passedOn, vouchedByOld)

        val report = IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        assertEquals(
            listOf(passedOn.copy(identity = new, publicKeyB64 = newKeys.publicKeyB64), vouchedByOld.copy(vouchedBy = new)).sortedBy { it.identity },
            memberKeys(db).sortedBy { it.identity },
        )
        assertTrue(CircleMemberKeys.KEY in report.settingKeys, "the settings cache must not keep answering with the old key")
    }

    @Test
    fun `a key an admin passed on is dropped when nothing binds the new identity to a key`() {
        // No key at all, a key of somebody else, a contact that has its key from the pairing, an entry kept already.
        withJdbcRoomDb { db ->
            putMemberKeys(db, passedOn, vouchedByOld)
            IdentityRemap(db).apply(IdentityChange(old, new), RemapScope.SIGNED, self, now)
            assertEquals(listOf(vouchedByOld.copy(vouchedBy = new)), memberKeys(db))
        }
        withJdbcRoomDb { db ->
            putMemberKeys(db, passedOn)
            IdentityRemap(db).apply(IdentityChange(old, new, oldKeys.publicKeyB64, thirdKeys.publicKeyB64), RemapScope.SIGNED, self, now)
            assertEquals(emptyList(), memberKeys(db), "a key is never stored under an identity it does not derive to")
        }
        withJdbcRoomDb { db ->
            putMemberKeys(db, passedOn)
            db.contacts().upsert(ContactRow(new, "Anna", newKeys.publicKeyB64, "fp", 1L))
            IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)
            assertEquals(emptyList(), memberKeys(db), "a contact is reached by the key from its pairing")
        }
        withJdbcRoomDb { db ->
            val kept = CircleMemberKey(new, newKeys.publicKeyB64, "Anna new", vouchedBy = other, circleId = "c2", learnedAtMs = 9L)
            putMemberKeys(db, passedOn, kept)
            IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)
            assertEquals(listOf(kept), memberKeys(db))
        }
        withJdbcRoomDb { db ->
            putMemberKeys(db, passedOn)
            IdentityRemap(db).apply(signed, RemapScope.SIGNED, new, now)
            assertEquals(emptyList(), memberKeys(db), "this phone never keeps a passed-on key for itself")
        }
    }

    private fun book(db: AppDatabase) = PeerCapabilityBook(
        { db.settings().get(PeerCapabilityExchange.KEY) }, { db.settings().put(SettingRow(PeerCapabilityExchange.KEY, it)) },
    )
    private val ownCaps = CapabilityExchange.own(setOf(Kinds.PROJECTION_UPSERT))

    @Test
    fun `what a contact's app understands moves with a rotated key and is forgotten for a new phone`() {
        withJdbcRoomDb { db ->
            book(db).onReceived(old, PeerCapabilities(1, listOf("kind.a", Kinds.PLAN_REVISION)), 10L, ownCaps, now)
            book(db).onReceived(other, PeerCapabilities(1, listOf("kind.b")), 11L, ownCaps, now)
            val ownVersion = book(db).nextOwnVersion(500L)

            val report = IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

            assertEquals(true, book(db).supports(new, Kinds.PLAN_REVISION), "the same app runs behind the new key")
            assertNull(book(db).supports(old, Kinds.PLAN_REVISION))
            assertEquals(true, book(db).supports(other, "kind.b"))
            assertEquals(ownVersion + 1, book(db).nextOwnVersion(1L), "the rest of the record is kept")
            assertTrue(PeerCapabilityExchange.KEY in report.settingKeys)
        }
        withJdbcRoomDb { db ->
            // Both ids announced: the newer announcement stays, whichever id it came under.
            book(db).onReceived(old, PeerCapabilities(1, listOf("kind.old")), 10L, ownCaps, now)
            book(db).onReceived(new, PeerCapabilities(1, listOf("kind.new")), 20L, ownCaps, now)
            IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)
            assertEquals(listOf(true, false), listOf(book(db).supports(new, "kind.new"), book(db).supports(new, "kind.old")))
        }
        withJdbcRoomDb { db ->
            book(db).onReceived(old, PeerCapabilities(1, listOf("kind.old")), 30L, ownCaps, now)
            book(db).onReceived(new, PeerCapabilities(1, listOf("kind.new")), 20L, ownCaps, now)
            IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)
            assertEquals(listOf(false, true), listOf(book(db).supports(new, "kind.new"), book(db).supports(new, "kind.old")))
        }
        withJdbcRoomDb { db ->
            db.contacts().upsert(ContactRow(old, "Anna", oldKeys.publicKeyB64, "fp", 1L))
            db.contacts().upsert(ContactRow(new, "Anna", newKeys.publicKeyB64, "fp2", 2L))
            book(db).onReceived(old, PeerCapabilities(1, listOf("kind.old")), 10L, ownCaps, now)
            IdentityRemap(db).apply(signed, RemapScope.IN_PERSON, self, now)
            assertNull(book(db).supports(new, "kind.old"), "the new phone may run another version: the capabilities are exchanged again")
            assertNull(book(db).supports(old, "kind.old"))
        }
    }

    @Test
    fun `the signed admin history of a circle is never rewritten by a contact's change`() {
        val (circle, charter) = founded()
        val stored = CircleCharterStore.encode(mapOf(circle.id to StoredCircleCharter(charter.keys, charter.records)))
        for (scope in listOf(RemapScope.SIGNED, RemapScope.IN_PERSON)) {
            withJdbcRoomDb { db ->
                db.grants().upsertGroup(groupRowWithAuthor(circle, old))
                db.settings().put(SettingRow(CircleCharterStore.KEY, stored))
                if (scope == RemapScope.IN_PERSON) {
                    db.contacts().upsert(ContactRow(old, "Anna", oldKeys.publicKeyB64, "fp", 1L))
                    db.contacts().upsert(ContactRow(new, "Anna", newKeys.publicKeyB64, "fp2", 2L))
                }
                val report = IdentityRemap(db).apply(signed, scope, self, now)
                assertEquals(stored, db.settings().get(CircleCharterStore.KEY))
                assertTrue(CircleCharterStore.KEY !in report.settingKeys)
            }
        }
        // The own change without the keys (a caller that cannot sign) leaves it alone as well.
        withJdbcRoomDb { db ->
            db.grants().upsertGroup(groupRowWithOp(circle, null))
            db.settings().put(SettingRow(CircleCharterStore.KEY, stored))
            IdentityRemap(db).apply(signed, RemapScope.OWN, old, now)
            assertEquals(stored, db.settings().get(CircleCharterStore.KEY))
        }
    }

    @Test
    fun `settings that name people or circles and are left alone stay byte for byte`() {
        val values = IdentityRemap.NOT_REMAPPED_SETTING_KEYS.keys.associateWith { key -> """{"$old":["$old"],"key":"$key","pub":"${oldKeys.publicKeyB64}"}""" }
        for ((scope, me) in listOf(RemapScope.SIGNED to self, RemapScope.IN_PERSON to self, RemapScope.OWN to old)) {
            withJdbcRoomDb { db ->
                values.forEach { (key, value) -> db.settings().put(SettingRow(key, value)) }
                val report = IdentityRemap(db).apply(signed, scope, me, now)
                values.forEach { (key, value) -> assertEquals(value, db.settings().get(key), "$key with $scope") }
                assertEquals(emptySet(), report.settingKeys intersect values.keys)
            }
        }
    }

    @Test
    fun `every setting the areas of batch 2 added has a decided place in the remap`() {
        val rewritten = setOf("circles.memberKeys", "peer.capabilities", "circles.charters", "connection.contactMailboxes", "connection.contactServers", "circles.goals", "circles.sharing", "connection.introductions", "circles.praises")
        val leftAlone = setOf(
            "circles.ownTakeovers", "circles.keysSent", "circles.coAdminPromptDismissed", "consent.pendingRecipientChecks",
            "consent.pendingNarrowings", "consent.pendingNarrowingsContent", "consent.coGuardianEvidence",
            "pairing.invite", "pairing.requests", "circles.drafts", "circles.sharingChoice", "notify.requests.shown", "share.pendingContactRemovals",
            "identity.aliases", "identity.rotation", "identity.handedOverAtMs", "identity.moveBackupSavedAtMs", "identity.takeover",
        )
        assertEquals(rewritten, IdentityRemap.STRUCTURED_SETTING_KEYS.toSet())
        assertEquals(leftAlone, IdentityRemap.NOT_REMAPPED_SETTING_KEYS.keys)
        assertTrue(IdentityRemap.NOT_REMAPPED_SETTING_KEYS.values.all { it.isNotBlank() }, "each one says why")
        val walked = IdentityRemap.JSON_SETTING_KEYS.toSet() + setOf(
            IdentityRemap.CHILD_RECIPIENT_KEY, IdentityRemap.LEGACY_CIRCLE_BINDINGS_KEY, IdentityRemap.AGE_PROFILE_KEY, IdentityRemap.PLANNER_STATE_KEY,
        )
        assertEquals(emptySet(), rewritten intersect leftAlone)
        assertEquals(emptySet(), walked intersect (rewritten + leftAlone))
        assertTrue(IdentityRemap.STEPS.map { it.first }.containsAll(listOf("circle_key", "capability", "circle_charter", "contact_mailbox", "contact_server", "circle_goal", "circle_sharing", "introduction")))
        assertEquals(setOf("charter"), JsonIds.OPAQUE_KEYS, "the signed history is the only thing the walk through JSON steps over")
    }

    // ------------------------------------------------------------------ what is told by its author

    @Test
    fun `marks about a circle move with the identity they are about`() = withJdbcRoomDb { db ->
        // When its claim was first seen, that it kept its role late, that a takeover replaced it, its last answer.
        db.inbox().putTombstone(ReceivedTombstoneRow(old, BuiltInHandlers.CLAIM_SEEN_TYPE, "c1|10", 111L, now))
        db.inbox().putTombstone(ReceivedTombstoneRow(old, BuiltInHandlers.KEPT_LATE_TYPE, "c1|10", 222L, now))
        db.inbox().putTombstone(ReceivedTombstoneRow(old, BuiltInHandlers.REPLACED_TYPE, "c1", 333L, now))
        db.inbox().putTombstone(ReceivedTombstoneRow(old, CircleConsentGate.RESPONSE_TYPE, "c1", 444L, now))
        db.inbox().putTombstone(ReceivedTombstoneRow(new, CircleConsentGate.RESPONSE_TYPE, "c1", 555L, now))
        db.inbox().putTombstone(ReceivedTombstoneRow(old, CircleConsentGate.RESPONSE_TYPE, "c2", 777L, now))
        db.inbox().putTombstone(ReceivedTombstoneRow(new, CircleConsentGate.RESPONSE_TYPE, "c2", 666L, now))

        IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        assertEquals(111L, db.inbox().tombstoneVersion(new, BuiltInHandlers.CLAIM_SEEN_TYPE, "c1|10"), "the admins' time to answer does not start again")
        assertEquals(222L, db.inbox().tombstoneVersion(new, BuiltInHandlers.KEPT_LATE_TYPE, "c1|10"))
        assertEquals(333L, db.inbox().tombstoneVersion(new, BuiltInHandlers.REPLACED_TYPE, "c1"))
        assertEquals(555L, db.inbox().tombstoneVersion(new, CircleConsentGate.RESPONSE_TYPE, "c1"), "an older answer never undoes a newer one")
        assertEquals(777L, db.inbox().tombstoneVersion(new, CircleConsentGate.RESPONSE_TYPE, "c2"))
        assertEquals(emptyList(), db.identity().tombstonesOf(old))
    }

    @Test
    fun `plans, proposals and what was sent of them follow the identity`() = withJdbcRoomDb { db ->
        val planGrant = ShareGrant(
            id = "g-plan", ownerId = self, recipients = setOf(old), fields = emptySet<Field>(), planRights = mapOf("plan-aa" to PlanRight.PROPOSE),
            scope = TimeScope.from(LocalDate.of(2026, 1, 1)), createdAtMs = 1L,
        )
        db.grants().upsert(GrantRow(planGrant.id, false, Wire.json.encodeToString(ShareGrant.serializer(), planGrant)))
        db.plans().insertRevision(
            PlanRevisionRow("plan-aa", 2L, """{"planId":"plan-aa","ownerId":"$self","authorId":"$old","workouts":[{"id":"w1","athleteId":"$old"}]}"""),
        )
        db.plans().putProposal(ProposalRow("prop-1", "plan-aa", "PENDING", """{"id":"prop-1","planId":"plan-aa","authorId":"$old","_at":5}"""))
        val outgoing = OutgoingProposal(ownerId = old, proposal = ChangeProposal("prop-2", "plan-bb", 1L, self, emptyList(), 1L), eventId = "e1")
        db.plans().putProposal(ProposalRow("out:prop-2", "plan-bb", "OUTGOING", Wire.json.encodeToString(OutgoingProposal.serializer(), outgoing)))
        db.inbox().putSent(SentRow(old, "plan/plan-aa", 2L, "hash-plan"))
        db.inbox().putSent(SentRow(old, "decision/prop-1", 1L, "hash-decision"))
        db.inbox().putObject(ReceivedRow(old, "plan", "plan-bb", 4L, """{"revision":{"planId":"plan-bb","ownerId":"$old"}}"""))
        db.inbox().putObject(ReceivedRow(old, "decision", "prop-2", 1L, """{"proposalId":"prop-2","planId":"plan-bb"}"""))
        db.inbox().putObject(ReceivedRow(old, "proposal", "prop-1", 1L, """{"id":"prop-1","authorId":"$old"}"""))

        val report = IdentityRemap(db).apply(signed, RemapScope.SIGNED, self, now)

        val grant = Wire.json.decodeFromString(ShareGrant.serializer(), db.grants().get("g-plan")!!.json)
        assertEquals(setOf(new) to mapOf("plan-aa" to PlanRight.PROPOSE), grant.recipients to grant.planRights)
        assertTrue("g-plan" in report.changedGrantIds)
        val head = db.plans().head("plan-aa")!!.json
        assertTrue(head.contains(""""authorId":"$new"""") && head.contains(""""athleteId":"$new"""") && !head.contains(old))
        assertTrue(db.plans().proposal("prop-1")!!.json.contains(""""authorId":"$new""""))
        val sentProposal = Wire.json.decodeFromString(OutgoingProposal.serializer(), db.plans().proposal("out:prop-2")!!.json)
        assertEquals(new to "prop-2", sentProposal.ownerId to sentProposal.proposal.id)
        assertEquals("hash-plan", db.inbox().sent(new, "plan/plan-aa")?.contentHash, "the same phone still holds the copy of the plan")
        assertEquals("hash-decision", db.inbox().sent(new, "decision/prop-1")?.contentHash)
        assertNull(db.inbox().sent(old, "plan/plan-aa"))
        assertTrue(db.inbox().received(new, "plan", "plan-bb")!!.payload.contains(""""ownerId":"$new""""))
        assertNotNull(db.inbox().received(new, "decision", "prop-2"))
        assertNotNull(db.inbox().received(new, "proposal", "prop-1"))
        assertEquals(emptyList(), db.identity().receivedOf(old))
    }

    @Test
    fun `a plan sent to an identity confirmed in person is compared and sent again`() = withJdbcRoomDb { db ->
        db.contacts().upsert(ContactRow(old, "Anna", oldKeys.publicKeyB64, "fp", 1L))
        db.contacts().upsert(ContactRow(new, "Anna", newKeys.publicKeyB64, "fp2", 2L))
        db.inbox().putSent(SentRow(old, "plan/plan-aa", 2L, "hash-plan"))
        db.inbox().putSent(SentRow(old, "decision/prop-1", 1L, "hash-decision"))

        IdentityRemap(db).apply(signed, RemapScope.IN_PERSON, self, now)

        assertEquals(SentMarkers.RESET, db.inbox().sent(new, "plan/plan-aa")?.contentHash, "a new phone has no copy of the plan")
        assertNull(db.inbox().sent(old, "plan/plan-aa"))
        assertEquals(SentMarkers.RESET, db.inbox().sent(new, "decision/prop-1")?.contentHash, "nor of the decisions on its proposals")
    }
}
