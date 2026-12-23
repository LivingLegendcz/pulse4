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
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.Wire
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Secrets of one test phone, in memory; [failReplaceOnce] simulates a crash while the identity secret is written. */
internal class MemoryIdentitySecrets(seed: ByteArray) : IdentitySecrets {
    var current: ByteArray? = seed
    var pending: ByteArray? = null
    var takeover: ByteArray? = null
    var failReplaceOnce = false
    var replaced = 0

    override fun seed() = current?.copyOf()
    override fun pendingSeed() = pending?.copyOf()
    override fun putPendingSeed(seed: ByteArray) { pending = seed.copyOf() }
    override fun deletePendingSeed() { pending = null }
    override fun takeoverSeed() = takeover?.copyOf()
    override fun putTakeoverSeed(seed: ByteArray) { takeover = seed.copyOf() }
    override fun deleteTakeoverSeed() { takeover = null }
    override fun replaceIdentity(seed: ByteArray) {
        if (failReplaceOnce) {
            failReplaceOnce = false
            error("crash while writing the identity")
        }
        current = seed.copyOf()
        replaced++
    }
}

/**
 * Phones whose identity can change (review I-01 / G-01 / B-05): real Room databases, real Ed25519 identities, the real
 * Receiver with the production handler set including the identity handlers. A phone that switched its identity gets
 * a new receiver, as a restart of the app would give it.
 */
internal abstract class IdentityWorld {
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()
    protected val now = System.currentTimeMillis()

    /** How long the notices of a rotation wait before they leave; `0` sends them at once (the app waits two minutes). */
    protected var rotationCancelWindowMs = 0L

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
        val dbFile = File.createTempFile("pulse4-identity-", ".db").also { it.delete() }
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

    protected inner class Phone(val name: String, seed: Int) {
        val db = newDb()
        val settings = Settings(db)
        val outbox = OutboxManager(RoomOutboxStore(db))
        val secrets = MemoryIdentitySecrets(ByteArray(IdentityKeys.SEED_BYTES) { (it * 7 + seed).toByte() })
        var keys: IdentityKeys = IdentityKeys.of(checkNotNull(secrets.seed()))
            private set
        val id: String get() = keys.id
        val droppedKeys = mutableListOf<String>()
        val share: ShareService = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = outbox,
            sentLedger = RoomSentLedger(db),
            recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = { id },
            signDetached = { keys.sign(it) },
            ownPublicKey = { keys.publicKeyB64 },
            identityMaintenance = { self, nowMs -> identity.maintenance(self, nowMs) },
            identitySuspended = { IdentityTransfer.suspended(settings::getRaw) },
        )
        val identity: IdentityService = IdentityService(
            db = db,
            settings = settings,
            share = share,
            outbox = outbox,
            selfId = { id },
            selfPublicKey = { keys.publicKeyB64 },
            signWithOwnKey = { keys.sign(it) },
            secrets = secrets,
            dropContactKey = { droppedKeys += it },
            handedOver = { IdentityTransfer.handedOverAtMs(settings::getRaw) != null },
            familyMaintenance = { self, nowMs -> family.maintenance(self, nowMs) },
            cancelWindowMs = { rotationCancelWindowMs },
            onContactRotated = { contact ->
                rotatedContacts += contact
                noticeFailure?.let { throw it }
            },
        )
        val transfer = IdentityTransfer(db, settings, secrets)

        /** `SystemClock.elapsedRealtime()` of this phone; tests move it together with the wall clock. */
        var realtimeMs = 0L

        /** What this phone would have shown as a system notification. */
        val notices = mutableListOf<Pair<FamilyNoticeKind, String>>()

        /** Contacts whose signed change of key this phone followed (also a system notification). */
        val rotatedContacts = mutableListOf<String>()

        /** A notifier that breaks: thrown by the notification hooks after they recorded the call. */
        var noticeFailure: RuntimeException? = null

        /** The waiting periods for new successions and majority claims (a debug build can shorten them). */
        var windows = FamilyWindows()
        val family: FamilyContinuityService = FamilyContinuityService(
            db = db,
            settings = settings,
            share = share,
            identity = identity,
            selfId = { id },
            realtime = { realtimeMs },
            onIncoming = { kind, other ->
                notices += kind to other
                noticeFailure?.let { throw it }
            },
            windows = { windows },
        )
        var receiver: Receiver = receiver()
            private set

        private fun receiver() = Receiver(
            selfId = id,
            store = RoomReceiverStore(db),
            handlers = BuiltInHandlers.all() + buildGuardianConsentHandlers(share) +
                buildAdminHandoverHandlers(RoomPulseDataAccess(db), share) + buildIdentityHandlers({ identity }, { family }),
            ackSink = AckSink { from, ack -> outbox.onAck(from, ack) },
            builder = MessageBuilder(id),
        )

        /**
         * The app starts again: a requested switch or a takeover from a backup is carried out (as in
         * `ServiceMigrations.runOnce`) and the phone runs under its identity secret.
         */
        fun restart(at: Long): Boolean {
            val switched = IdentityService.completePendingSwitch(db, settings, secrets, at)
            val takenOver = IdentityTransfer.completePendingTakeover(db, settings, secrets, at)
            keys = IdentityKeys.of(checkNotNull(secrets.seed()))
            receiver = receiver()
            return switched || takenOver
        }

        /** The backup service of this phone, with its identity secrets (fast key derivation for tests). */
        fun backups(at: Long) = BackupService(
            dbProvider = { db }, selfId = { id }, settings = { settings }, iterations = BACKUP_ITERATIONS, nowMs = { at },
            identitySecrets = { secrets },
        )

        fun contact() = ContactRow(id, name, keys.publicKeyB64, "fp-$name", 1L)
        fun knows(vararg others: Phone) = others.forEach { db.contacts().upsert(it.contact()) }
    }

    /** Delivers everything [from] has queued for [to] (as [to] is known now), with the acks going back. */
    protected fun deliver(from: Phone, to: Phone, at: Long, recipient: String = to.id): List<Outcome> =
        from.outbox.due(at).filter { it.recipient == recipient }.map { item ->
            val out = to.receiver.receive(from.id, item.wire, at)
            out.ack?.let { ack -> from.outbox.onAck(to.id, Wire.json.decodeFromString(Ack.serializer(), ack.payload)) }
            out
        }

    /**
     * Like [deliver], with the ACKs travelling back through [from]'s receiver as they do between real phones: an ACK
     * taken that way leaves a receipt, which is how a phone knows that it heard from the other one (audit 10, 4 and 27).
     */
    protected fun exchange(from: Phone, to: Phone, at: Long, recipient: String = to.id): List<Outcome> =
        from.outbox.due(at).filter { it.recipient == recipient }.map { item ->
            val out = to.receiver.receive(from.id, item.wire, at)
            out.ack?.let { ack -> from.receiver.receive(to.id, Wire.encode(ack), at) }
            out
        }

    /**
     * Audit 10 (4, 27): a waiting period on [child]'s phone is over. The phone sends its last call, [guardian]'s
     * phone answers it, the phone sees the answer, and the short settle time passes. Returns the wall time of the
     * run that may end the wait: a period ends a guardian's power only after the phone heard from that guardian again.
     */
    protected fun heardAfterPeriod(child: Phone, guardian: Phone, at: Long, settleMs: Long = 2 * 3_600_000L): Long {
        child.family.maintenance(child.id, at)
        exchange(child, guardian, at + 1)
        child.family.maintenance(child.id, at + 2)
        child.realtimeMs += settleMs
        return at + settleMs
    }

    /**
     * [member] joins the circle [admin] invited it to, and the admin learns it. A circle from before the signed admin
     * history (any id that is not bound to its founder) is never taken without the user's word (sixth audit, 2).
     */
    protected fun joinInvited(member: Phone, admin: Phone, at: Long) {
        val invitation = member.share.circleInvitations().single()
        assertEquals(admin.id, invitation.inviterId)
        member.share.acceptCircleInvitation(invitation.id, at).getOrThrow()
        assertTrue(deliver(member, admin, at).all { it is Outcome.Applied })
        // The admin notes the answer in the circle and sends the circle on, the member confirms once more where it
        // stands: the two talk until nothing is left, and the member ends with the admin's copy.
        var rounds = 0
        while (deliver(admin, member, at).size + deliver(member, admin, at).size > 0) check(++rounds < SETTLE_ROUNDS) { "the circle never settles" }
        assertEquals(admin.share.groups().getValue(invitation.circleId), member.share.groups().getValue(invitation.circleId))
    }

    protected val today: LocalDate get() = LocalDate.now(ZoneId.systemDefault())

    protected companion object {
        const val BACKUP_ITERATIONS = 10_000
        const val SETTLE_ROUNDS = 8
        val BACKUP_PASS = "correct horse battery".toCharArray()
    }

    protected fun grant(owner: Phone, id: String, recipients: Set<String>, groupId: String? = null) = ShareGrant(
        id = id, ownerId = owner.id, recipients = recipients, fields = setOf(Field.SLEEP_DURATION),
        scope = TimeScope.continuousFrom(today.minusDays(5)), groupId = groupId, createdAtMs = now,
    )

    protected fun link(child: Phone, guardian: Phone, at: Long = now): FamilyLink {
        child.knows(guardian); guardian.knows(child)
        if (child.share.ageState() != AgeState.MINOR) assertTrue(child.share.declareAge(AgeState.MINOR, at))
        val l = child.share.sendChildFamilyLinkRequest(guardian.contact(), at).getOrThrow()
        deliver(child, guardian, at)
        assertNotNull(guardian.share.respondFamilyLink(l.id, true, at + 1))
        deliver(guardian, child, at + 1)
        return l
    }

    /** A further guardian: it accepts the link and [approver] (an existing guardian) approves the `GUARDIAN_ADD`. */
    protected fun addGuardian(child: Phone, guardian: Phone, approver: Phone, at: Long): FamilyLink {
        child.knows(guardian); guardian.knows(child)
        val l = child.share.sendChildFamilyLinkRequest(guardian.contact(), at).getOrThrow()
        deliver(child, guardian, at)
        assertNotNull(guardian.share.respondFamilyLink(l.id, true, at + 1))
        deliver(guardian, child, at + 1)
        approveAll(child, approver, at + 2)
        return l
    }

    protected fun approveAll(child: Phone, guardian: Phone, at: Long) {
        deliver(child, guardian, at)
        guardian.share.pendingGuardianInboxNow().forEach { assertTrue(guardian.share.decideConsent(it.requestId, true, at + 1).isSuccess) }
        deliver(guardian, child, at + 2)
    }
}
