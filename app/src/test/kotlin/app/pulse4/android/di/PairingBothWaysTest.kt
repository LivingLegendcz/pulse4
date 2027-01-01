package app.pulse4.android.di

import androidx.room.Room
import app.pulse4.android.TestDatabases
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.Settings
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.notify.RecordingPoster
import app.pulse4.android.notify.withBuiltInSources
import app.pulse4.android.reticulum.BridgeEvent
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.android.reticulum.ReticulumTransport
import app.pulse4.sharing.AgeState
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.sync.Wire
import app.pulse4.ui.RequestKind
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * H2-01: párování QR kódem je jednostranné, ale zprávy mezi dvěma telefony musí projít, jakmile se spárují oba směry,
 * a druhý telefon se o čekající straně musí dozvědět. Každý telefon je skutečný [ReticulumBridge] (vlastní identita,
 * vlastní LAN server na loopbacku), skutečná databáze Room, [ShareService], [ReticulumTransport] a
 * [ContactPairingService] zapojené jako v `ServiceLocator`. Jediná zkratka: adresa druhého telefonu na Wi-Fi se
 * zadá ručně ([Phone.onSameWifiAs]) místo hledání v síti.
 */
class PairingBothWaysTest {
    private val dbs = TestDatabases()
    private val dirs = mutableListOf<File>()
    private val bridges = mutableListOf<ReticulumBridge>()

    // Skutečný čas: pozdrav má platnost a most ho posuzuje podle hodin telefonu.
    private val now = System.currentTimeMillis()

    @AfterTest
    fun tearDown() {
        bridges.forEach { runCatching { it.stop() } }
        dbs.close()
        dirs.forEach { it.deleteRecursively() }
    }

    private fun newDb(): AppDatabase = dbs.create()

    private inner class Phone(val name: String, seedBase: Int) {
        private val seed = ByteArray(32) { (it + seedBase).toByte() }
        val bridge = ReticulumBridge(
            context = null,
            secrets = null,
            settings = null,
            filesDirOverride = Files.createTempDirectory("pulse4-pairing-$seedBase").toFile().also { dirs += it },
            identitySeedOverride = seed,
            propagationNodeOverride = { "" },
            networkModeOverride = { NetworkMode.MANUAL },
        ).also { bridges += it }
        val info = bridge.ensureStarted()
        val id: String = info.deliveryHash
        val pub: String = info.publicKeyB64
        val db = newDb()
        private val settings = Settings(db)
        val outbox = OutboxManager(RoomOutboxStore(db))
        val share = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = outbox,
            sentLedger = RoomSentLedger(db),
            recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = { id },
            signDetached = { E2eeCrypto.signDetached(seed, it) },
        )

        // Zapojení jako v ServiceLocator.transport, ServiceLocator.contactPairing a ServiceLocator.requestNotifier.
        val pairing = ContactPairingService(
            contactDao = { db.contacts() },
            settings = settings,
            outbox = outbox,
            self = { PairingSelf(id, pub, name) },
            registerKey = { bridge.addContact(it) },
            unregisterKey = { bridge.removeContact(it) },
            onRequestChanged = { _, _ -> notifier.reconcile() },
        )

        val introductions = IntroductionService(
            { db }, settings, outbox, { id }, { true }, { emptySet() }, { null }, { Pairing.ownCode(pub, name, null) },
            { pub, name, mailbox -> pairing.saveContact(pub, null, name, nowMs = now, mailbox = mailbox, checked = false) },
        )

        /** Oznámení, která by telefon ukázal (H2-03). */
        val notices = RecordingPoster()
        val notifier: IncomingRequestNotifier by lazy {
            IncomingRequestNotifier(settings, notices).withBuiltInSources(pairing, null, introductions, db, share, selfId = { id }, nowMs = { now })
        }
        private val transport = ReticulumTransport(
            bridge, settings, db, outbox,
            beforePump = { notifier.reconcile() },
            afterReceive = {
                pairing.afterReceive()
                introductions.maintain()
                notifier.reconcile()
            },
            onNotAContact = { source, content -> pairing.onRefusedHello(source, content, now) },
        ) {
            buildGuardianConsentHandlers(share) + pairing.handlers() + introductions.handlers()
        }

        init {
            bridge.onUnknownSender = { pairing.onUnknownSender(it) }
        }

        /** „Přidat kontakt“ v párovacím dialogu: naskenovaný QR kód druhého telefonu (nese jeho pozvánku). */
        fun scan(other: Phone): PairingOutcome = pairing.saveContact(other.pub, other.id, other.name, other.pairing.invite.value, now)

        /** Starší verze aplikace: kontakt se jen uloží, druhá strana nedostane pozdrav. */
        fun scanWithoutHello(other: Phone) {
            bridge.addContact(other.pub)
            db.contacts().upsert(ContactRow(other.id, other.name, other.pub, Pairing.fingerprint(other.pub), now))
        }

        fun contactRowOf(other: Phone): ContactRow = assertNotNull(db.contacts().get(other.id), "$name has no contact ${other.name}")

        /** Oba telefony na jedné Wi-Fi; neúspěšné odeslání adresu zapomene, hledání v síti by ji našlo znovu. */
        fun onSameWifiAs(other: Phone) = bridge.registerLocalPeer(other.id, "http://127.0.0.1:${other.info.localPort}")

        fun pump(at: Long) = transport.pump(at, windowMs = 0)

        /**
         * Co dělá `bridge.onEventReceived` v aplikaci: přijaté zprávy a výsledky doručení zpracuje transport. Vrací
         * počet přijatých zpráv; s [kind] jen zpráv toho druhu (vedle pozdravu teď telefony kontaktu posílají i
         * oznámení schopností, I-09, a to do počtu pozdravů nepatří).
         */
        fun processIncoming(kind: String? = null): Int {
            val events = bridge.drainEvents()
            events.forEach { transport.processEvent(it) }
            return events.filterIsInstance<BridgeEvent.Message>().count { m ->
                kind == null || Wire.decode(m.content.toByteArray(Charsets.UTF_8))?.envelope?.kind == kind
            }
        }

        fun familyLinkRequests(): List<String> = db.pendingRequests().allNow().filter { it.kind == "FAMILY_LINK_REQUEST" }.map { it.id }

        fun outboxFor(other: Phone): String = db.outbox().all().filter { it.recipient == other.id }
            .joinToString("; ") { "${it.kind} state=${it.state} attempts=${it.attempts} next=${it.nextAttemptAtMs - now} lastError=${it.lastError}" }
    }

    private fun parentAndChild(): Pair<Phone, Phone> {
        val parent = Phone("Rodič", 1)
        val child = Phone("Dítě", 101)
        assertTrue(parent.share.declareAge(AgeState.ADULT, now))
        assertTrue(child.share.declareAge(AgeState.MINOR, now))
        return parent to child
    }

    /** Dítě naskenuje rodiče a pošle mu žádost; rodič dítě nenaskenoval. První pokus o doručení. */
    private fun childScansParentAndAsks(parent: Phone, child: Phone): String {
        assertIs<PairingOutcome.Saved>(child.scan(parent))
        val link = child.share.sendChildFamilyLinkRequest(child.contactRowOf(parent), now + 1).getOrThrow()
        child.onSameWifiAs(parent)
        child.pump(now + 2)
        child.processIncoming()
        assertEquals(0, parent.processIncoming(), "precondition: the parent cannot accept messages from a phone it never paired")
        return link.id
    }

    @Test
    fun `a child who only scanned the parent reaches the parent once the parent accepts the pairing request`() {
        val (parent, child) = parentAndChild()
        val linkId = childScansParentAndAsks(parent, child)

        // The parent learns who is trying to reach it: a pairing request with the child's key fingerprint.
        val request = parent.pairing.requests.value.pending.singleOrNull()
        assertNotNull(request, "the parent must see a pairing request; requests=${parent.pairing.requests.value}")
        assertEquals(child.id, request.address)
        assertEquals("Dítě", request.name)
        assertEquals(Pairing.fingerprint(child.pub), request.fingerprint)
        // Never accepted on its own: no contact and no family-link request before the parent decides.
        assertNull(parent.db.contacts().get(child.id), "a pairing request must never add the contact by itself")
        assertTrue(parent.familyLinkRequests().isEmpty())

        assertIs<PairingOutcome.Saved>(parent.pairing.accept(child.id))
        parent.onSameWifiAs(child)
        parent.pump(now + 3)
        child.onSameWifiAs(parent)
        assertEquals(1, child.processIncoming(Kinds.CONTACT_HELLO), "the parent's hello reaches the child")
        parent.processIncoming()

        // The child's queue for the parent goes out at once, not after the retry delay of the refused attempt.
        child.onSameWifiAs(parent)
        child.pump(now + 4)
        child.processIncoming()
        parent.processIncoming()

        assertTrue(
            linkId in parent.familyLinkRequests(),
            "after the parent accepted, the child's request must arrive; child's outbox: ${child.outboxFor(parent)}",
        )
        assertTrue(parent.pairing.requests.value.requests.isEmpty(), "an accepted request disappears")
        assertNotNull(parent.db.contacts().get(child.id))
    }

    @Test
    fun `two contacts introduced by a third phone can write to each other`() {
        val (alice, bob, carol) = listOf(Phone("Alice", 1), Phone("Bob", 101), Phone("Carol", 151))
        for (friend in listOf(bob, carol)) {
            alice.scan(friend)
            friend.scan(alice)
        }
        var at = now
        fun exchange(vararg all: Phone) = repeat(2) {
            at += 60_000
            for (from in all) {
                all.filter { it != from }.forEach(from::onSameWifiAs)
                from.pump(at)
                all.forEach { it.processIncoming() }
            }
        }
        assertTrue(alice.introductions.start(bob.id, carol.id, now))
        exchange(alice, bob, carol)
        assertEquals("Carol", bob.introductions.state.value.waiting.single().name)
        assertEquals(1, bob.notices.visible.values.count { it.kind == RequestKind.CONTACT_INTRODUCTION })
        for (friend in listOf(bob, carol)) friend.introductions.agree(friend.introductions.state.value.waiting.single().ref, now)
        exchange(alice, bob, carol)
        exchange(alice, bob, carol)
        for ((from, to) in listOf(bob to carol, carol to bob)) {
            assertEquals(to.pub, from.contactRowOf(to).publicKeyB64)
            assertTrue(from.contactRowOf(to).unchecked, "their greeting does not replace comparing the code")
            assertTrue(from.pairing.requests.value.requests.isEmpty())
            assertEquals("", from.outboxFor(to).split("; ").filter { Kinds.CONTACT_HELLO in it && "ACKED" !in it }.joinToString())
            assertEquals(1, from.notices.visible.values.count { it.kind == RequestKind.CONTACT_INTRODUCED })
        }
    }

    @Test
    fun `scanning back sends what waits for the other phone at once instead of after the retry delay`() {
        val (parent, child) = parentAndChild()
        val linkId = childScansParentAndAsks(parent, child)
        val refused = child.db.outbox().all().first { it.recipient == parent.id && it.kind == Kinds.FAMILY_LINK_REQUEST }
        assertTrue(refused.nextAttemptAtMs > now + 10, "precondition: the refused request waits for a retry slot")

        // The parent follows step 2 of the wizard and scans the child's code instead of accepting the request.
        assertIs<PairingOutcome.Saved>(parent.scan(child))
        assertTrue(parent.pairing.requests.value.requests.isEmpty(), "pairing by QR code settles the request too")
        parent.onSameWifiAs(child)
        parent.pump(now + 5)
        child.onSameWifiAs(parent)
        child.processIncoming()
        parent.processIncoming()

        child.onSameWifiAs(parent)
        child.pump(now + 6)
        child.processIncoming()
        parent.processIncoming()

        assertTrue(linkId in parent.familyLinkRequests(), "child's outbox: ${child.outboxFor(parent)}")
    }

    @Test
    fun `the parent is notified of the pairing request and of the family link request and both notices go away once handled`() {
        val (parent, child) = parentAndChild()
        val linkId = childScansParentAndAsks(parent, child)

        // H2-03: the parent's phone tells the parent, the request does not wait for the parent to open the right tab.
        val pairingNotice = parent.notices.visible.values.singleOrNull()
        assertNotNull(pairingNotice, "the parent must get a notification about the pairing request")
        assertEquals(RequestKind.PAIRING, pairingNotice.kind)
        assertEquals("Dítě", pairingNotice.from)
        assertTrue(child.notices.posted.isEmpty(), "nothing waits for the child")

        assertIs<PairingOutcome.Saved>(parent.pairing.accept(child.id))
        parent.onSameWifiAs(child)
        parent.pump(now + 3)
        child.onSameWifiAs(parent)
        child.processIncoming()
        parent.processIncoming()
        child.onSameWifiAs(parent)
        child.pump(now + 4)
        child.processIncoming()
        parent.processIncoming()
        assertTrue(linkId in parent.familyLinkRequests())

        val linkNotice = parent.notices.visible.values.singleOrNull()
        assertNotNull(linkNotice, "visible: ${parent.notices.visible.keys}")
        assertEquals(RequestKind.FAMILY_LINK, linkNotice.kind)
        assertEquals(linkId, linkNotice.key)
        assertEquals("Dítě", linkNotice.from, "the notice names the sender, never any health data")
        assertEquals(1, parent.notices.posted.count { it == linkNotice.tag }, "announced once")

        assertNotNull(parent.share.respondFamilyLink(linkId, accept = true, nowMs = now + 5))
        parent.notifier.reconcile()
        assertTrue(parent.notices.visible.isEmpty(), "a handled request keeps no notice: ${parent.notices.visible.keys}")
    }

    @Test
    fun `a message from an unpaired phone without a hello leaves only a trace that cannot be accepted`() {
        val (parent, child) = parentAndChild()
        child.scanWithoutHello(parent)
        val link = child.share.sendChildFamilyLinkRequest(child.contactRowOf(parent), now + 1).getOrThrow()
        child.onSameWifiAs(parent)
        child.pump(now + 2)
        child.processIncoming()

        val requests = parent.pairing.requests.value
        assertTrue(requests.pending.isEmpty(), "without the sender's key there is nothing to accept: $requests")
        val trace = requests.traces.singleOrNull()
        assertNotNull(trace, "the parent must at least see that an unpaired phone tried to reach it")
        assertEquals(child.id, trace.address)
        assertEquals(listOf(Kinds.FAMILY_LINK_REQUEST), trace.kinds)
        assertIs<PairingOutcome.NoLongerPending>(parent.pairing.accept(child.id))
        assertNull(parent.db.contacts().get(child.id))
        assertTrue(parent.familyLinkRequests().isEmpty())

        // The hint says: scan the child's code. Then the request arrives without waiting for the retry slot.
        assertIs<PairingOutcome.Saved>(parent.scan(child))
        assertTrue(parent.pairing.requests.value.requests.isEmpty())
        parent.onSameWifiAs(child)
        parent.pump(now + 3)
        child.onSameWifiAs(parent)
        child.processIncoming()
        child.onSameWifiAs(parent)
        child.pump(now + 4)
        parent.processIncoming()
        assertTrue(link.id in parent.familyLinkRequests(), "child's outbox: ${child.outboxFor(parent)}")
    }

    @Test
    fun `a declined pairing request does not come back but scanning the code still pairs`() {
        val (parent, child) = parentAndChild()
        childScansParentAndAsks(parent, child)
        assertEquals(1, parent.pairing.requests.value.pending.size)

        parent.pairing.decline(child.id)
        assertTrue(parent.pairing.requests.value.requests.isEmpty())
        // The child's phone tries again later: the declined phone stays hidden.
        child.onSameWifiAs(parent)
        child.pump(now + 7 * HOUR)
        child.processIncoming()
        assertTrue(parent.pairing.requests.value.requests.isEmpty(), "declined: ${parent.pairing.requests.value}")

        assertIs<PairingOutcome.Saved>(parent.scan(child))
        assertTrue(parent.pairing.requests.value.declined.isEmpty(), "pairing by QR code lifts the decline")
    }

    @Test
    fun `a hello from a phone whose key is known but which is not a contact becomes a pairing request`() {
        val (parent, child) = parentAndChild()
        // The parent's transport knows the child's key without a contact: a key passed on by a circle admin, or a
        // removed contact still being cleaned up. The receiver refuses the hello, but the parent must still see it.
        parent.bridge.addContact(child.pub)
        assertIs<PairingOutcome.Saved>(child.scan(parent))
        child.onSameWifiAs(parent)
        child.pump(now + 2)
        assertEquals(1, parent.processIncoming(Kinds.CONTACT_HELLO), "the parent's transport reads the hello")

        val request = parent.pairing.requests.value.pending.singleOrNull()
        assertNotNull(request, "the hello must show up as a pairing request; requests=${parent.pairing.requests.value}")
        assertEquals(child.id, request.address)
        assertEquals(Pairing.fingerprint(child.pub), request.fingerprint)
        assertNull(parent.db.contacts().get(child.id), "a pairing request must never add the contact by itself")
        assertEquals(RequestKind.PAIRING, parent.notices.visible.values.singleOrNull()?.kind)

        assertIs<PairingOutcome.Saved>(parent.pairing.accept(child.id))
        assertNotNull(parent.db.contacts().get(child.id))
        assertTrue(parent.pairing.requests.value.requests.isEmpty())
    }

    @Test
    fun `the own code and a code whose address does not match the key are refused`() {
        val (parent, child) = parentAndChild()
        assertIs<PairingOutcome.OwnCode>(parent.pairing.saveContact(parent.pub, parent.id, "Já", nowMs = now))
        assertIs<PairingOutcome.AddressMismatch>(parent.pairing.saveContact(child.pub, parent.id, "Podvrh", nowMs = now))
        assertNull(parent.db.contacts().get(child.id))
        assertTrue(parent.db.outbox().all().isEmpty(), "a refused code sends nothing")
        assertTrue(!parent.bridge.hasRegisteredContacts(), "a refused code must not put a key into the transport")
    }

    @Test
    fun `a hello from someone who never saw this phone's code is listed quietly, without a notification`() {
        val (parent, stranger) = parentAndChild()
        // The stranger knows the parent's address and key from the network (an announce), not from the parent's code.
        assertIs<PairingOutcome.Saved>(stranger.pairing.saveContact(parent.pub, parent.id, parent.name, invite = null, nowMs = now))
        stranger.onSameWifiAs(parent)
        stranger.pump(now + 2)
        stranger.processIncoming()
        parent.processIncoming()

        val request = parent.pairing.requests.value.pending.singleOrNull()
        assertNotNull(request, "the hello is still shown in the list: ${parent.pairing.requests.value}")
        assertEquals(false, request.invited)
        assertTrue(parent.notices.posted.isEmpty(), "a stranger must not be able to raise a notification: ${parent.notices.posted}")
        assertTrue(parent.notifier.waiting().none { it.kind == RequestKind.PAIRING }, "nor count in the waiting-requests banner")
        assertNull(parent.db.contacts().get(stranger.id))
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
