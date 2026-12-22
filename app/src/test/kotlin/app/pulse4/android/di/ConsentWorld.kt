package app.pulse4.android.di

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.Settings
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.Wire
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Several devices for consent and circle tests: real Room databases, real Ed25519 identities, the real Receiver
 * and the production handler set (as ServiceLocator wires it, minus plan and weight handlers).
 */
abstract class ConsentWorld {
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()
    protected val now = System.currentTimeMillis()

    @AfterTest
    fun closeDatabases() {
        openDbs.forEach { (db, f) ->
            runCatching { db.close() }
            f.delete()
            File("${f.absolutePath}-wal").delete()
            File("${f.absolutePath}-shm").delete()
        }
        openDbs.clear()
    }

    private fun newDb(): AppDatabase {
        val dbFile = File.createTempFile("pulse4-consent-", ".db").also { it.delete() }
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

    protected inner class Party(val name: String, seed: Int) {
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
        val settings = Settings(db)
        val outbox = OutboxManager(RoomOutboxStore(db))
        val removedContacts = mutableListOf<String>()
        val endedChildLinks = mutableListOf<String>()

        /** Runs in the middle of a share run, after the planner read grants and circles (a test stops the run there). */
        var duringPlan: () -> Unit = {}
        val share = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = outbox,
            sentLedger = RoomSentLedger(db),
            recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = { id },
            signDetached = { E2eeCrypto.signDetached(priv, it) },
            onRemoveContact = { removedContacts += it },
            onChildLinkEnded = { endedChildLinks += it },
            ownerBodyView = { observations, _, _ -> duringPlan(); observations },
            ownPublicKey = { pubB64 },
        )
        val receiver = Receiver(
            selfId = id,
            store = RoomReceiverStore(db),
            handlers = BuiltInHandlers.all() + buildGuardianConsentHandlers(share) +
                buildAdminHandoverHandlers(RoomPulseDataAccess(db), share),
            ackSink = AckSink { from, ack -> outbox.onAck(from, ack) },
            builder = MessageBuilder(id),
        )

        fun contact() = ContactRow(id, name, pubB64, "fp-$name", 1L)
        fun knows(vararg others: Party) = others.forEach { db.contacts().upsert(it.contact()) }
        fun group(id: String): Group? = share.groups()[id]

        /**
         * Sixth audit (2): the user taps "Připojit se" on every circle invitation that waits. The circles of these
         * tests have plain ids, like circles from releases before the signed history, so an adult is asked before
         * the phone takes one. Returns how many were joined.
         */
        fun joinInvited(at: Long = now): Int = share.circleInvitations().count { share.acceptCircleInvitation(it.id, at).isSuccess }
    }

    /** Delivers everything [from] has queued for [to], with the acks going back. */
    protected fun deliver(from: Party, to: Party, at: Long): List<Outcome> =
        from.outbox.due(at).filter { it.recipient == to.id }.map { item ->
            val out = to.receiver.receive(from.id, item.wire, at)
            out.ack?.let { ack -> from.outbox.onAck(to.id, Wire.json.decodeFromString(Ack.serializer(), ack.payload)) }
            out
        }

    /**
     * Delivers between all [parties] until nothing is queued any more. Adults confirm the circle invitations they
     * get on the way ([Party.joinInvited]).
     */
    protected fun settle(at: Long, vararg parties: Party) {
        repeat(8) { round ->
            var moved = false
            for (a in parties) for (b in parties) if (a !== b && deliver(a, b, at + round).isNotEmpty()) moved = true
            for (p in parties) if (p.joinInvited(at + round) > 0) moved = true
            if (!moved) return
        }
    }

    protected val today: LocalDate get() = LocalDate.now(ZoneId.systemDefault())

    protected fun grant(owner: Party, id: String, recipients: Set<String> = setOf("coach"), groupId: String? = null) = ShareGrant(
        id = id, ownerId = owner.id, recipients = recipients, fields = setOf(Field.SLEEP_DURATION),
        scope = TimeScope.continuousFrom(today.minusDays(5)), groupId = groupId, createdAtMs = now,
    )

    protected fun requestApproval(owner: Party, g: ShareGrant) {
        val r = owner.share.saveGrantWithPolicy(g)
        assertTrue(r.exceptionOrNull() is ConsentPendingException, "expected a pending guardian request, got $r")
    }

    protected fun link(child: Party, guardian: Party, at: Long = now): FamilyLink {
        child.knows(guardian); guardian.knows(child)
        if (child.share.ageState() != AgeState.MINOR) assertTrue(child.share.declareAge(AgeState.MINOR, at))
        val l = child.share.sendChildFamilyLinkRequest(guardian.contact(), at).getOrThrow()
        deliver(child, guardian, at)
        assertNotNull(guardian.share.respondFamilyLink(l.id, true, at + 1))
        deliver(guardian, child, at + 1)
        return l
    }

    protected fun approveAll(child: Party, guardian: Party, at: Long) {
        deliver(child, guardian, at)
        guardian.share.pendingGuardianInboxNow().forEach { assertTrue(guardian.share.decideConsent(it.requestId, true, at + 1).isSuccess) }
        deliver(guardian, child, at + 2)
    }

    /** A message as releases up to 0.2.15 send it: the whole circle, no change next to it. */
    protected fun send(from: Party, to: Party, kind: String, g: Group, at: Long): Outcome =
        to.receiver.receive(
            from.id,
            Wire.encode(MessageBuilder(from.id).build(to.id, kind, "group", g.id, g.version, Wire.json.encodeToString(Group.serializer(), g), at)),
            at,
        )

    protected fun membership(from: Party, to: Party, g: Group, at: Long): Outcome = send(from, to, Kinds.MEMBERSHIP_UPDATE, g, at)

    protected fun circlePermission(guardian: Party): String =
        guardian.share.consent.items(ConsentRole.GUARDIAN_IN)
            .single { it.subject == ConsentSubject.CIRCLE_MEMBERSHIP && it.status == ConsentStatus.APPROVED }.permissionId

    /** The child joins circle c1 of [admin] with its guardian's approval; returns the approved copy. */
    protected fun joinApproved(child: Party, guardian: Party, admin: Party, members: Set<String>): Group {
        val v1 = Group("c1", "Fotbal", admin.id, admin.id, members + admin.id + child.id, 1L, admins = setOf(admin.id))
        assertTrue(membership(admin, child, v1, now) is Outcome.Applied)
        val invite = child.share.circleInvites().single()
        child.share.requestCircleMembership(invite.group, MembershipAction.JOIN, now + 1, inviterId = admin.id).getOrThrow()
        approveAll(child, guardian, now + 2)
        assertEquals(1L, child.share.groups().getValue("c1").version)
        return v1
    }
}
