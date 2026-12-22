package app.pulse4.android.di

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.Settings
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Odebrání kontaktu: zprávy, které mají protistraně říct, aby smazala přijatá data nebo že rodinná vazba skončila,
 * musí po odebrání ještě odejít a jejich potvrzení se musí dát přijmout. Kontakt sám už žádná data nedostává
 * a žádná se od něj nepřijímají.
 */
class ContactRemovalTest {
    private val phones = SharePhones()
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()
    private val now = System.currentTimeMillis()

    @AfterTest
    fun tearDown() {
        phones.close()
        openDbs.forEach { (db, f) ->
            runCatching { db.close() }
            f.delete()
            File("${f.absolutePath}-wal").delete()
            File("${f.absolutePath}-shm").delete()
        }
        openDbs.clear()
    }

    // ---- Sdílená data (žádosti o odebrání) ----

    private fun SharePhone.shareOneDayWith(recipient: String): LocalDate {
        val day = today.minusDays(1)
        putWeights(weight("w1", day, 61.0))
        val grant = ShareGrant("g1", self, setOf(recipient), setOf(Field.WEIGHT), scope = TimeScope.from(today.minusDays(30)), createdAtMs = 1)
        assertTrue(share.saveGrantWithPolicy(grant).isSuccess)
        assertEquals(1, share.planAndEnqueue(now))
        return day
    }

    @Test
    fun `deleting a contact keeps the removal requests of its revoked grant deliverable`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.shareOneDayWith("bob")
        alice.ackAllTo("bob", now)

        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        val removals = alice.rowsTo("bob", day.toString()).filter { it.kind == Kinds.PROJECTION_REMOVE }
        assertTrue(removals.isNotEmpty(), "the revocation queued a removal for the delivered day")
        assertTrue(removals.any { it.state == DeliveryState.QUEUED.name }, "every removal request was cancelled: ${removals.map { it.state }}")
        assertEquals(null, alice.db.contacts().get("bob"), "the contact itself is gone")
        assertTrue(alice.droppedKeys.isEmpty(), "without the key the removal request cannot be encrypted")
        assertTrue(PendingContactRemovals.contains(alice.settings.getRaw(PendingContactRemovals.KEY), "bob"))
    }

    @Test
    fun `the removed contact's confirmation is accepted and then its key is dropped`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        val day = alice.shareOneDayWith("bob")
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(listOf(day.toString()), bob.receivedFrom("alice"))

        alice.share.deleteContact("bob", now + 1_000).getOrThrow()
        // Skutečný příjem na obou stranách: Bob odebrání provede a Alice přijme jeho potvrzení, ač už není kontakt.
        assertTrue(exchange(alice, bob, now + 2_000).all { it is Outcome.Applied })

        assertTrue(bob.receivedFrom("alice").isEmpty(), "Bob's app still holds the day")
        assertTrue(alice.rowsTo("bob").filter { it.kind == Kinds.PROJECTION_REMOVE }.all { it.state == DeliveryState.ACKED.name })
        alice.share.planAndEnqueue(now + 3_000)
        assertEquals(listOf("bob"), alice.droppedKeys, "everything was confirmed, the key is no longer needed")
        assertTrue(!PendingContactRemovals.contains(alice.settings.getRaw(PendingContactRemovals.KEY), "bob"))
    }

    @Test
    fun `a removed contact can confirm but can no longer deliver data`() {
        val alice = phones.phone("alice", "bob")
        alice.shareOneDayWith("bob")
        alice.ackAllTo("bob", now)
        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        val data = MessageBuilder("bob").build("alice", Kinds.PROJECTION_UPSERT, "daily", "2026-01-01", 1, "{}", now + 2_000)
        val outcome = alice.receiver.receive("bob", Wire.encode(data), now + 2_000)

        assertEquals(RejectReason.UNKNOWN_CONTACT, (outcome as Outcome.Rejected).reason)
        assertEquals(null, outcome.ack, "a removed contact gets no answer to its data")
        assertTrue(alice.receivedFrom("bob").isEmpty())
    }

    @Test
    fun `a removed contact that never answers is forgotten after two weeks`() {
        val alice = phones.phone("alice", "bob")
        alice.shareOneDayWith("bob")
        alice.ackAllTo("bob", now)
        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        val dayMs = 86_400_000L
        alice.share.planAndEnqueue(now + 13 * dayMs)
        assertTrue(alice.droppedKeys.isEmpty(), "the removal request may still be delivered")

        alice.share.planAndEnqueue(now + 15 * dayMs)
        assertEquals(listOf("bob"), alice.droppedKeys)
        assertTrue(alice.openTo("bob").isEmpty(), "nothing stays queued for an identity whose key is gone")
        assertEquals(0, alice.share.planAndEnqueue(now + 16 * dayMs), "nothing is created for it any more")
    }

    @Test
    fun `a contact without anything to clean up loses its key at once`() {
        val alice = phones.phone("alice", "bob")

        alice.share.deleteContact("bob", now).getOrThrow()

        assertEquals(listOf("bob"), alice.droppedKeys)
        assertTrue(PendingContactRemovals.decode(alice.settings.getRaw(PendingContactRemovals.KEY)).isEmpty())
    }

    @Test
    fun `deleting the same contact a second time keeps the key and the clean-up of the first`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.shareOneDayWith("bob")
        alice.ackAllTo("bob", now)
        alice.share.deleteContact("bob", now + 1_000).getOrThrow()
        val firstCleanUp = PendingContactRemovals.decode(alice.settings.getRaw(PendingContactRemovals.KEY))

        // "Odebrat" tapped twice before the dialog went away, or the bin tapped again before the list caught up.
        alice.share.deleteContact("bob", now + 1_500).getOrThrow()

        assertTrue(alice.droppedKeys.isEmpty(), "the second deletion dropped the key the removal request still needs")
        assertEquals(firstCleanUp, PendingContactRemovals.decode(alice.settings.getRaw(PendingContactRemovals.KEY)))
        assertTrue(
            alice.rowsTo("bob", day.toString()).any { it.kind == Kinds.PROJECTION_REMOVE && it.state == DeliveryState.QUEUED.name },
            "the removal request no longer waits: ${alice.rowsTo("bob").map { it.kind to it.state }}",
        )
        // The clean-up still ends as usual once the removed contact has confirmed.
        alice.ackAllTo("bob", now + 2_000)
        alice.share.planAndEnqueue(now + 3_000)
        assertEquals(listOf("bob"), alice.droppedKeys)
    }

    @Test
    fun `pairing again during the clean-up keeps the key and still delivers the removal`() {
        val alice = phones.phone("alice", "bob")
        val day = alice.shareOneDayWith("bob")
        alice.ackAllTo("bob", now)
        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        alice.pairWith("bob", verifiedAtMs = now + 2_000)
        alice.share.planAndEnqueue(now + 3_000)

        assertTrue(alice.droppedKeys.isEmpty(), "the contact is paired again, its key must stay")
        assertTrue(PendingContactRemovals.decode(alice.settings.getRaw(PendingContactRemovals.KEY)).isEmpty())
        assertTrue(alice.openTo("bob").any { it.kind == Kinds.PROJECTION_REMOVE && it.objectId == day.toString() })
        assertTrue(alice.openTo("bob").none { it.kind == Kinds.PROJECTION_UPSERT }, "the old grant was revoked, nothing new is shared")
    }

    // ---- Rodinná vazba a souhlas zástupce (skutečné klíče a podpisy) ----

    private fun newDb(): AppDatabase {
        val dbFile = File.createTempFile("pulse4-contact-removal-", ".db").also { it.delete() }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        val db = Room.databaseBuilder(ctx, AppDatabase::class.java, dbFile.absolutePath)
            .setDriver(TestJdbcSqliteDriver())
            .allowMainThreadQueries()
            .build()
        openDbs += db to dbFile
        return db
    }

    private inner class Party(val name: String, seed: Int) {
        val priv = ByteArray(32) { (it + seed).toByte() }
        val pubB64: String
        val id: String

        init {
            val edPub = Ed25519PrivateKeyParameters(priv, 0).generatePublicKey()
            val xPub = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(priv), 0).generatePublicKey()
            pubB64 = Base64.getEncoder().encodeToString(xPub.encoded + edPub.encoded)
            id = ServiceMigrations.deriveDeliveryHashes(pubB64).first
        }

        val db = newDb()
        val outbox = OutboxManager(RoomOutboxStore(db))
        val share = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(Settings(db)),
            outbox = outbox,
            sentLedger = RoomSentLedger(db),
            recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = { id },
            signDetached = { E2eeCrypto.signDetached(priv, it) },
        )
        val receiver = Receiver(
            selfId = id,
            store = RoomReceiverStore(db),
            handlers = BuiltInHandlers.all() + buildGuardianConsentHandlers(share) + buildAdminHandoverHandlers(RoomPulseDataAccess(db), share),
            ackSink = AckSink { from, ack -> outbox.onAck(from, ack) },
            builder = MessageBuilder(id),
        )

        fun contact() = ContactRow(id, name, pubB64, "fp-$name", 1L)
        fun knows(vararg others: Party) = others.forEach { db.contacts().upsert(it.contact()) }
    }

    /** Doručení přes skutečný příjem; potvrzení se vrací přímo do fronty odesílatele. */
    private fun deliver(from: Party, to: Party, at: Long): List<Outcome> =
        from.outbox.due(at).filter { it.recipient == to.id }.map { item ->
            val out = to.receiver.receive(from.id, item.wire, at)
            out.ack?.let { ack -> from.outbox.onAck(to.id, Wire.json.decodeFromString(Ack.serializer(), ack.payload)) }
            out
        }

    private val today get() = LocalDate.now(ZoneId.systemDefault())

    private fun grant(owner: Party, id: String, recipients: Set<String>) = ShareGrant(
        id = id, ownerId = owner.id, recipients = recipients, fields = setOf(Field.SLEEP_DURATION),
        scope = TimeScope.continuousFrom(today.minusDays(5)), createdAtMs = now,
    )

    private fun link(child: Party, guardian: Party): FamilyLink {
        child.knows(guardian)
        guardian.knows(child)
        assertTrue(child.share.declareAge(AgeState.MINOR, now))
        val l = child.share.sendChildFamilyLinkRequest(guardian.contact(), now).getOrThrow()
        deliver(child, guardian, now)
        assertNotNull(guardian.share.respondFamilyLink(l.id, true, now + 1))
        deliver(guardian, child, now + 1)
        return l
    }

    @Test
    fun `a guardian who deletes the child's contact still tells the child that the family link ended`() {
        val child = Party("child", 1)
        val guardian = Party("guardian", 2)
        val l = link(child, guardian)
        assertEquals(FamilyLinkStatus.VERIFIED, child.share.familyLinks().single { it.id == l.id }.status)

        val summary = guardian.share.deleteContact(child.id, now + 30).getOrThrow()
        assertEquals(1, summary.revokedLinks)
        val revoke = guardian.db.outbox().all().single { it.kind == Kinds.FAMILY_LINK_REVOKE && it.recipient == child.id }
        assertEquals(DeliveryState.QUEUED.name, revoke.state, "the message that ends the link was cancelled in the same call")

        deliver(guardian, child, now + 31)

        assertEquals(
            FamilyLinkStatus.REVOKED, child.share.familyLinks().single { it.id == l.id }.status,
            "the child still believes it has a verified guardian",
        )
    }

    @Test
    fun `deleting a contact withdraws the pending first request to share with it`() {
        val child = Party("child", 1)
        val guardian = Party("guardian", 2)
        val coach = Party("coach", 3)
        link(child, guardian)
        child.knows(coach)
        val request = child.share.saveGrantWithPolicy(grant(child, "g1", recipients = setOf(coach.id)))
        assertTrue(request.exceptionOrNull() is ConsentPendingException, "expected a pending guardian request, got $request")
        deliver(child, guardian, now + 1)

        child.share.deleteContact(coach.id, now + 5).getOrThrow()

        val afterDelete = child.share.consent.items(ConsentRole.CHILD_OUT).filter { it.subject == ConsentSubject.SHARE_GRANT }.map { it.status }
        assertEquals(listOf(ConsentStatus.SUPERSEDED), afterDelete)
        // Rodič žádost, kterou už dostal, schválí až potom.
        guardian.share.pendingGuardianInboxNow().forEach { guardian.share.decideConsent(it.requestId, true, now + 10) }
        deliver(guardian, child, now + 11)
        val g = child.share.grants().firstOrNull { it.id == "g1" }
        assertTrue(
            g == null || !g.active || coach.id !in g.recipients,
            "the late approval created grant g1 with the deleted contact as recipient",
        )
    }
}
