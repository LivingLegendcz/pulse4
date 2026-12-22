package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.notify.RecordingPoster
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.ContactHello
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingRequest
import app.pulse4.sync.PairingRequests
import app.pulse4.sync.StrangerMessage
import app.pulse4.sync.Wire
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * H2-01, the trust side of pairing requests: anyone who knows this phone's address and key from the network can send
 * it a self-signed hello. Such a sender must not be able to flood the list, push out a genuine request, raise
 * notifications, or bring a handled request back by replaying it; and a forged code must not touch the transport.
 * The real service over a real settings table and queue; the transport is two recording lambdas.
 */
class PairingRequestTrustTest {
    private val t0 = 1_765_000_000_000L
    private val minute = 60_000L

    private class Phone(db: AppDatabase, seed: Int = 1) {
        val pub: String = pub(seed)
        val id: String = addressOf(pub)
        val settings = Settings(db)
        val outbox = OutboxManager(RoomOutboxStore(db))
        val contacts = db.contacts()
        val registered = mutableListOf<String>()
        val unregistered = mutableListOf<String>()
        val changes = mutableListOf<Pair<PairingRequests.Change, PairingRequest>>()
        private var invites = 0
        val pairing = ContactPairingService(
            contactDao = { db.contacts() },
            settings = settings,
            outbox = outbox,
            self = { PairingSelf(id, pub, "Já") },
            registerKey = { registered += it; addressOf(it) },
            unregisterKey = { unregistered += it },
            onRequestChanged = { change, request -> changes += change to request },
            addressOf = ::addressOf,
            newInvite = { "invitation-number-%02d".format(++invites) },
        )
    }

    private fun hello(seed: Int, invite: String? = null, sentAtMs: Long = t0, name: String = "Osoba $seed") =
        StrangerMessage.Hello(addressOf(pub(seed)), pub(seed), name, invite, sentAtMs)

    @Test
    fun `a flood of hellos from strangers cannot push out or outshout a request made with this phone's code`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        me.pairing.onUnknownSender(hello(50, invite = me.pairing.invite.value), t0)
        assertEquals(listOf(PairingRequests.Change.NEW_REQUEST), me.changes.map { it.first })

        // Fresh identities cost nothing; each sends a correctly signed hello, slowly enough to pass the rate limit.
        repeat(200) { i -> me.pairing.onUnknownSender(hello(1_000 + i), t0 + (i + 1) * 4_000L) }

        val list = me.pairing.requests.value
        assertTrue(list.pending.single { it.address == addressOf(pub(50)) }.invited, "the genuine request was pushed out: $list")
        assertEquals(PairingRequests.MAX_UNINVITED, list.pending.count { !it.invited })
        assertTrue(list.requests.size <= PairingRequests.MAX_REQUESTS + PairingRequests.MAX_UNINVITED + PairingRequests.MAX_TRACES)
        // What the notifier announces and the banner counts: only the invited request.
        val poster = RecordingPoster()
        val notifier = IncomingRequestNotifier(me.settings, poster)
        notifier.registerSource(setOf(RequestKind.PAIRING)) {
            list.pending.filter { it.invited }.map { IncomingRequest(RequestKind.PAIRING, it.address) }
        }
        notifier.reconcile()
        assertEquals(1, poster.posted.size)
    }

    @Test
    fun `a burst from strangers is cut off by the rate limit but a hello with the invitation still gets in`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        repeat(500) { i -> me.pairing.onUnknownSender(hello(1_000 + i), t0 + i) }
        assertEquals(ContactPairingService.MAX_RECORDS_PER_MINUTE, me.changes.size, "writes per minute are bounded")

        me.pairing.onUnknownSender(hello(50, invite = me.pairing.invite.value), t0 + 600)

        assertTrue(me.pairing.requests.value.pending.any { it.address == addressOf(pub(50)) && it.invited })
    }

    @Test
    fun `a hello that was accepted cannot be replayed into a new request after the contact is removed`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val peer = addressOf(pub(7))
        val first = hello(7, invite = me.pairing.invite.value, sentAtMs = t0)
        me.pairing.onUnknownSender(first, t0)
        assertIs<PairingOutcome.Saved>(me.pairing.accept(peer, t0 + 1))
        assertNotNull(me.contacts.get(peer))

        // The user removes the contact; somebody who captured the old hello delivers it again.
        me.contacts.delete(peer)
        me.pairing.onUnknownSender(first, t0 + 10 * minute)
        assertTrue(me.pairing.requests.value.requests.isEmpty(), "a replayed hello made a request: ${me.pairing.requests.value}")

        // The former contact really scans the code again: that is a new hello and a new request.
        me.pairing.onUnknownSender(hello(7, invite = me.pairing.invite.value, sentAtMs = t0 + 11 * minute), t0 + 11 * minute)
        assertEquals(listOf(peer), me.pairing.requests.value.pending.map { it.address })
    }

    @Test
    fun `a hello received from a contact is remembered so that it cannot ask again once the contact is removed`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val peer = addressOf(pub(7))
        me.contacts.upsert(ContactRow(peer, "Petr", pub(7), Pairing.fingerprint(pub(7)), t0))
        val item = ContactHello.message(peer, pub(7), "Petr", me.id, t0, me.pairing.invite.value)
        val wire = assertNotNull(Wire.decode(item.wire))
        val handler = me.pairing.handlers().getValue(Kinds.CONTACT_HELLO)
        assertEquals(HandlerResult.Applied, handler.handle(wire.envelope, wire.payload, RoomReceiverStore(db), t0 + 1))
        me.pairing.afterReceive(t0 + 1)

        me.contacts.delete(peer)
        // The transport still knows the key (clean-up after removal) and hands the refused message over.
        me.pairing.onRefusedHello(peer, item.wire.toString(Charsets.UTF_8), t0 + 5 * minute)

        assertTrue(me.pairing.requests.value.requests.isEmpty(), "the old hello came back: ${me.pairing.requests.value}")
    }

    @Test
    fun `declining a request made with this phone's code replaces the code`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val before = me.pairing.invite.value
        me.pairing.onUnknownSender(hello(7, invite = before), t0)
        me.pairing.onUnknownSender(hello(8), t0 + 1)

        // Declining a hello that did not use the code changes nothing about the code.
        me.pairing.decline(addressOf(pub(8)))
        assertEquals(before, me.pairing.invite.value)

        me.pairing.decline(addressOf(pub(7)))
        val after = me.pairing.invite.value
        assertNotEquals(before, after)
        assertEquals(after, me.settings.getRaw(ContactPairingService.KEY_INVITE))

        // Whoever misused the old code gets no precedence with it any more, from any address.
        me.pairing.onUnknownSender(hello(9, invite = before), t0 + 2)
        assertEquals(false, me.pairing.requests.value.pending.single { it.address == addressOf(pub(9)) }.invited)
        me.pairing.onUnknownSender(hello(10, invite = after), t0 + 3)
        assertTrue(me.pairing.requests.value.pending.single { it.address == addressOf(pub(10)) }.invited)
        // The declined sender stays hidden.
        me.pairing.onUnknownSender(hello(7, invite = after, sentAtMs = t0 + 5), t0 + 5 * minute)
        assertTrue(me.pairing.requests.value.requests.none { it.address == addressOf(pub(7)) })
    }

    @Test
    fun `removing a contact silences what its phone keeps sending and ends its knowledge of the code`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val peer = addressOf(pub(7))
        val oldCode = me.pairing.invite.value
        assertIs<PairingOutcome.Saved>(me.pairing.saveContact(pub(7), null, "Petr", nowMs = t0))

        // What deleting a contact does on the pairing side: the row is gone and the service is told.
        me.contacts.delete(peer)
        me.pairing.onContactRemoved(peer, t0 + minute)
        me.changes.clear()

        // The removed phone does not know and keeps sharing. That is no "unknown phone, scan its code" prompt.
        me.pairing.onUnknownSender(StrangerMessage.Unknown(peer, Kinds.PROJECTION_UPSERT), t0 + 2 * minute)
        me.pairing.onUnknownSender(StrangerMessage.Unknown(peer, Kinds.FAMILY_LINK_REQUEST), t0 + 24 * 60 * minute)
        assertTrue(me.pairing.requests.value.requests.isEmpty(), "a removed contact came back as a trace: ${me.pairing.requests.value}")
        assertTrue(me.changes.isEmpty(), "nothing to announce: ${me.changes}")
        // A phone the user never knew is still reported.
        me.pairing.onUnknownSender(StrangerMessage.Unknown(addressOf(pub(8)), Kinds.PROJECTION_UPSERT), t0 + 25 * 60 * minute)
        assertEquals(listOf(addressOf(pub(8))), me.pairing.requests.value.traces.map { it.address })
        me.pairing.dismiss(addressOf(pub(8)), t0 + 25 * 60 * minute)

        // The removed contact still holds the code it once scanned: asking with it no longer counts as invited.
        assertNotEquals(oldCode, me.pairing.invite.value)
        assertEquals(me.pairing.invite.value, me.settings.getRaw(ContactPairingService.KEY_INVITE))
        me.pairing.onUnknownSender(hello(7, invite = oldCode, sentAtMs = t0 + 26 * 60 * minute), t0 + 26 * 60 * minute)
        val again = me.pairing.requests.value.pending.single()
        assertEquals(peer, again.address)
        assertEquals(false, again.invited)

        // The silence is stored (a restart keeps it) and ends when the user pairs with that phone again.
        val onDisk = PairingRequests.decode(me.settings.getRaw(ContactPairingService.KEY))
        assertEquals(setOf(peer, addressOf(pub(8))), onDisk.muted.map { it.address }.toSet())
        assertIs<PairingOutcome.Saved>(me.pairing.accept(peer, t0 + 27 * 60 * minute))
        assertEquals(listOf(addressOf(pub(8))), me.pairing.requests.value.muted.map { it.address })
    }

    @Test
    fun `a hidden trace does not come back with the next message from that phone`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val stranger = addressOf(pub(9))
        me.pairing.onUnknownSender(StrangerMessage.Unknown(stranger, Kinds.PROJECTION_UPSERT), t0)
        assertEquals(1, me.pairing.requests.value.traces.size)

        me.pairing.dismiss(stranger, t0 + minute)
        me.pairing.onUnknownSender(StrangerMessage.Unknown(stranger, Kinds.PROJECTION_UPSERT), t0 + 10 * minute)

        assertTrue(me.pairing.requests.value.requests.isEmpty(), "the hidden trace is back: ${me.pairing.requests.value}")
        // Its owner can still ask properly, with the key the address comes from.
        me.pairing.onUnknownSender(hello(9, sentAtMs = t0 + 11 * minute), t0 + 11 * minute)
        assertEquals(listOf(stranger), me.pairing.requests.value.pending.map { it.address })
    }

    @Test
    fun `deleting a contact reaches the pairing service`() {
        // ShareService gets its app wiring in the constructor that takes the ServiceLocator, which a JVM test cannot
        // build; the two ends are pinned in the source instead, so that a merge cannot drop the call unnoticed.
        val root = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.first { java.io.File(it, "settings.gradle.kts").exists() }
        val services = java.io.File(root, "app/src/main/kotlin/app/pulse4/android/di/Services.kt").readText()
        val wiring = services.substringAfter("onRemoveContact = { id ->").substringBefore("onDropContactKey =")
        assertTrue("sl.contactPairing.onContactRemoved(id)" in wiring, "contact removal no longer tells the pairing service")
        val delete = services.substringAfter("fun deleteContact(").substringBefore("private class ContactSweep")
        assertTrue("onRemoveContact(identity)" in delete, "deleteContact no longer runs the removal callback")
    }

    @Test
    fun `the invitation of the own code survives a restart and stays on the phone`(): Unit = withJdbcRoomDb { db ->
        val first = Phone(db).pairing.invite.value
        assertNotNull(Pairing.cleanInvite(first), "the invitation must fit the code format: $first")

        assertEquals(first, Phone(db).pairing.invite.value, "a new process must show the same code")
        val local = listOf(ContactPairingService.KEY, ContactPairingService.KEY_INVITE, IncomingRequestNotifier.KEY_SHOWN)
        assertTrue(local.none { it in BackupContent.preferenceKeys }, "pairing state must not travel in a settings backup")
    }

    @Test
    fun `a code whose address does not belong to its key never reaches the transport`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val victim = addressOf(pub(7))

        // A forged code: the attacker's key under the address of somebody the phone still holds a key for.
        assertIs<PairingOutcome.AddressMismatch>(me.pairing.saveContact(pub(66), victim, "Podvrh", nowMs = t0))

        assertTrue(me.registered.isEmpty(), "the forged key was registered: ${me.registered}")
        assertTrue(me.unregistered.isEmpty(), "a key was dropped from the transport: ${me.unregistered}")
        assertNull(me.contacts.get(victim))
        assertTrue(me.outbox.due(t0 + 1).isEmpty(), "a refused code sends nothing")
        assertIs<PairingOutcome.AddressMismatch>(me.pairing.saveContact("not base64 at all", null, "X", nowMs = t0))
    }

    @Test
    fun `a name from a code is stored without control characters`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val saved = assertIs<PairingOutcome.Saved>(me.pairing.saveContact(pub(7), null, "Petr\n\u0007 Novák\t ", nowMs = t0))
        assertEquals("Petr Novák", saved.name)
        assertEquals("Petr Novák", me.contacts.get(saved.address)?.displayName)
    }

    @Test
    fun `a hello from a contact releases what waits for it after the receive transaction and not on every hello`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        val peer = addressOf(pub(7))
        fun queueAndBackOff(id: String, at: Long) {
            val m = MessageBuilder(me.id) { id }.build(peer, Kinds.FAMILY_LINK_REQUEST, "family_link", id, 1, "{}", at)
            me.outbox.enqueue(OutboxItem(id, peer, m.envelope.kind, "family_link", id, 1, null, Wire.encode(m), at))
            me.outbox.markAttempt(id, at, waitMs = 6 * 60 * minute)
        }
        fun helloFromPeer(at: Long) {
            val wire = assertNotNull(Wire.decode(ContactHello.message(peer, pub(7), "Petr", me.id, at).wire))
            val handler = me.pairing.handlers().getValue(Kinds.CONTACT_HELLO)
            assertEquals(HandlerResult.Applied, handler.handle(wire.envelope, wire.payload, RoomReceiverStore(db), at))
        }
        // This phone saved the contact a moment ago (which already tried what was waiting); the item was refused
        // again because the other side did not know this phone yet.
        assertIs<PairingOutcome.Saved>(me.pairing.saveContact(pub(7), null, "Petr", nowMs = t0 - 1))
        queueAndBackOff("l-1", t0)
        assertTrue(me.outbox.due(t0 + 1).none { it.eventId == "l-1" }, "precondition: the item waits for its retry slot")

        fun waitingDue(at: Long) = me.outbox.due(at).filter { it.kind == Kinds.FAMILY_LINK_REQUEST }.map { it.eventId }

        helloFromPeer(t0 + 1)
        assertTrue(waitingDue(t0 + 1).isEmpty(), "the queue must not be touched inside the receive transaction")
        me.pairing.afterReceive(t0 + 1)
        assertEquals(listOf("l-1"), waitingDue(t0 + 2), "the first hello of the other side releases what waits for it")

        // The contact keeps sending hellos: nothing is pushed out again within five minutes.
        me.outbox.markAttempt("l-1", t0 + 2, waitMs = 6 * 60 * minute)
        helloFromPeer(t0 + minute)
        me.pairing.afterReceive(t0 + minute)
        assertTrue(waitingDue(t0 + minute + 1).isEmpty(), "a repeated hello forced another resend")

        helloFromPeer(t0 + ContactPairingService.RESEND_MIN_INTERVAL_MS + 2)
        me.pairing.afterReceive(t0 + ContactPairingService.RESEND_MIN_INTERVAL_MS + 2)
        assertEquals(listOf("l-1"), waitingDue(t0 + ContactPairingService.RESEND_MIN_INTERVAL_MS + 3))
    }

    @Test
    fun `saving the same contact twice leaves one hello in the queue`(): Unit = withJdbcRoomDb { db ->
        val me = Phone(db)
        assertIs<PairingOutcome.Saved>(me.pairing.saveContact(pub(7), null, "Petr", "their-invitation-0001", t0))
        assertIs<PairingOutcome.Saved>(me.pairing.saveContact(pub(7), null, "Petr", "their-invitation-0001", t0 + 5))

        val hellos = me.outbox.due(t0 + 6).filter { it.kind == Kinds.CONTACT_HELLO }
        assertEquals(1, hellos.size, "one hello per tap piled up: ${hellos.map { it.eventId }}")
        assertEquals("their-invitation-0001", ContactHello.parse(assertNotNull(Wire.decode(hellos.single().wire)).payload)?.t)
    }

    private companion object {
        /** A different 64-byte key for every seed (the seed fills the first bytes whole). */
        fun pub(seed: Int): String = Base64.getEncoder().encodeToString(ByteArray(64) { ((seed ushr (8 * (it % 4))) + it * 7).toByte() })
        fun addressOf(pub: String): String = runCatching { Wire.sha256Hex(Base64.getDecoder().decode(pub)).take(32) }
            .getOrElse { throw IllegalArgumentException("not a key") }
    }
}
