package app.pulse4.android.reticulum

import app.pulse4.android.data.CurrentTransport
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.NetworkRestriction
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** Several mailboxes at once: the recipient's one first, own ones as a backup, and downloads from all own ones. */
class MailboxFailoverTest {
    private lateinit var dir: File
    private lateinit var bridge: ReticulumBridge
    private var own: List<Mailbox> = emptyList()
    private val nodes = ArrayList<Node>()
    private val contactPub: String = identity(0x51).let { (ed, x) -> Base64.getEncoder().encodeToString(x + ed.generatePublicKey().encoded) }
    private lateinit var contact: String

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("pulse4-mailboxes").toFile()
        bridge = ReticulumBridge(
            context = null, secrets = null, settings = null, filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (it + 1).toByte() },
            propagationNodeOverride = null, networkModeOverride = { NetworkMode.MANUAL },
        )
        bridge.ownMailboxesOverride = { own }
        bridge.ensureStarted()
        bridge.setGatewayOnlineForTest(true)
        bridge.rawPacketSenderOverride = { pkt -> nodes.forEach { it.onPacket(pkt) }; true }
        contact = bridge.addContact(contactPub)
    }

    @AfterTest
    fun tearDown() {
        runCatching { bridge.stop() }
        dir.deleteRecursively()
    }

    private fun identity(seed: Int): Pair<Ed25519PrivateKeyParameters, ByteArray> =
        Ed25519PrivateKeyParameters(ByteArray(32) { seed.toByte() }, 0) to
            X25519PrivateKeyParameters(ByteArray(32) { (seed + 1).toByte() }, 0).generatePublicKey().encoded

    /** Propagation node that answers link requests, proves deposits and serves `/get`. */
    private inner class Node(seed: Int, private val limitKb: Long = 10_240L) {
        private val ed = identity(seed).first
        private val pub64 = identity(seed).second + ed.generatePublicKey().encoded
        private val sha = MessageDigest.getInstance("SHA-256")
        private val nameHash = sha.digest(LxmfCodec.PROPAGATION_APP_NAME.toByteArray()).copyOf(10)
        private val dest16 = sha.digest(nameHash + sha.digest(pub64).copyOf(16)).copyOf(16)
        val hash: String = RnsCrypto.bytesToHex(dest16)
        val deposits = ArrayList<ByteArray>()
        val stored = LinkedHashMap<String, ByteArray>()
        var listed = 0
        private var link: RnsLinkSession? = null

        init {
            nodes += this
        }

        fun announce() {
            val rand = ByteArray(10) { 0x05 }
            val appData = MsgPack.encode(
                listOf(false, 1700000000L, true, limitKb, limitKb, listOf(1, 0, 16), emptyMap<Any?, Any?>(), listOf(1.0, 0, 16)),
            )
            val sig = sign(dest16 + pub64 + nameHash + rand + appData)
            val flags = RnsCrypto.packetFlags(RnsHeaderType.HEADER_1, RnsTransportType.BROADCAST, RnsDestType.SINGLE, RnsPacketType.ANNOUNCE)
            bridge.handleIncomingRnsPacketForTest(
                byteArrayOf(flags, 0) + dest16 + byteArrayOf(RnsContext.NONE) + pub64 + nameHash + rand + sig + appData,
            )
        }

        private fun sign(data: ByteArray): ByteArray = Ed25519Signer().apply {
            init(true, ed)
            update(data, 0, data.size)
        }.generateSignature()

        fun onPacket(pkt: ByteArray) {
            val type = pkt[0].toInt() and 0x03
            val dest = pkt.copyOfRange(2, 18)
            if (type == RnsPacketType.LINKREQUEST && dest.contentEquals(dest16)) {
                val accepted = assertNotNull(RnsLinkSession.accept(pkt, hash, ed))
                link = accepted.session
                bridge.handleIncomingRnsPacketForTest(accepted.proofPacket)
                return
            }
            val l = link ?: return
            if (type != RnsPacketType.DATA || !dest.contentEquals(l.linkIdBytes)) return
            val body = pkt.copyOfRange(19, pkt.size)
            when (pkt[18]) {
                RnsContext.LRRTT -> l.handleLinkRtt(body)
                RnsContext.NONE -> {
                    val envelope = MsgPack.decode(l.decryptLinkPayload(body)!!).first as List<*>
                    deposits += (envelope[1] as List<*>).single() as ByteArray
                    val h = RnsCrypto.packetHash(pkt)
                    bridge.handleIncomingRnsPacketForTest(l.buildUnencryptedLinkPacket(RnsPacketType.PROOF, RnsContext.NONE, h + sign(h))!!)
                }
                RnsContext.REQUEST -> answerGet(l, pkt, body)
            }
        }

        private fun answerGet(l: RnsLinkSession, pkt: ByteArray, body: ByteArray) {
            val data = (MsgPack.decode(l.decryptLinkPayload(body)!!).first as List<*>)[2] as List<*>
            val wants = (data[0] as? List<*>)?.map { RnsCrypto.bytesToHex(it as ByteArray) }
            val haves = (data[1] as? List<*>)?.map { RnsCrypto.bytesToHex(it as ByteArray) }
            val value: Any = if (wants == null && haves == null) {
                listed++
                stored.keys.map { RnsCrypto.hexToBytes(it) }
            } else {
                haves.orEmpty().forEach { stored.remove(it) }
                wants.orEmpty().mapNotNull { stored[it] }
            }
            bridge.handleIncomingRnsPacketForTest(
                l.buildEncryptedLinkPacket(RnsContext.RESPONSE, MsgPack.encode(listOf(RnsCrypto.packetTruncatedHash(pkt), value)))!!,
            )
        }

        fun put(body: ByteArray) {
            stored[RnsCrypto.bytesToHex(LxmfStamper.transientId(body))] = body
        }
    }

    private fun send(eventId: String, chars: Int = 10): List<BridgeEvent.Delivery> {
        bridge.send(contact, "{\"k\":\"${"v".repeat(chars)}\"}", propagated = true, eventId = eventId)
        return bridge.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == eventId }
    }

    @Test
    fun messageGoesToTheRecipientsMailboxNotToTheSendersOne() {
        val mine = Node(0x11).apply { announce() }
        val theirs = Node(0x21)
        own = listOf(Mailbox(mine.hash))
        bridge.setContactMailboxes(contact, listOf(theirs.hash))
        theirs.announce()

        assertEquals(listOf("STORED"), send("evt-1").map { it.state })
        assertEquals(1 to 0, theirs.deposits.size to mine.deposits.size)
    }

    @Test
    fun ownMailboxIsUsedWhileTheRecipientsOneDoesNotAnswerAndGetsTheSameMessage() {
        val mine = Node(0x11)
        own = listOf(Mailbox(mine.hash))
        mine.announce()
        val silent = "cd".repeat(16) // nobody announces it
        bridge.setContactMailboxes(contact, listOf(silent))

        assertEquals(listOf("STORED"), send("evt-1").map { it.state })
        assertEquals(1, mine.deposits.size)
        assertEquals(listOf(mine.hash, silent), bridge.mailboxTargets(contact), "the silent one is tried last for a while")

        val started = System.currentTimeMillis()
        send("evt-2")
        assertTrue(System.currentTimeMillis() - started < 2_000, "further messages must not wait for the silent mailbox")
        assertEquals(2, mine.deposits.size)
    }

    /** The background network may stop only when messages for us have a mailbox of ours to wait in. */
    @Test
    fun aContactsMailboxDoesNotCountAsAPlaceWhereOurMessagesWait() {
        bridge.setContactMailboxes(contact, listOf(Node(0x24).hash))
        assertTrue(bridge.hasAnyMailbox())
        assertFalse(bridge.hasOwnMailbox())

        own = listOf(Mailbox(Node(0x34).hash, enabled = false))
        assertFalse(bridge.hasOwnMailbox())
        own = own.map { it.copy(enabled = true) }
        assertTrue(bridge.hasOwnMailbox())
    }

    @Test
    fun contactWithAMailboxCanBeReachedByAUserWithoutOne() {
        val theirs = Node(0x21)
        assertEquals(false, bridge.hasAnyMailbox())
        bridge.setContactMailboxes(contact, listOf(theirs.hash))
        theirs.announce()

        assertTrue(bridge.hasAnyMailbox())
        assertEquals(listOf("STORED"), send("evt-1").map { it.state })
        bridge.syncInbox()
        assertEquals(0, theirs.listed, "nothing is ever downloaded from a contact's mailbox")
    }

    @Test
    fun messageTooLargeForOneMailboxIsOfferedToTheNextAndFailsOnlyWhenNoneTakesIt() {
        val small = Node(0x21, limitKb = 1L)
        val mine = Node(0x11)
        own = listOf(Mailbox(mine.hash))
        mine.announce()
        bridge.setContactMailboxes(contact, listOf(small.hash))
        small.announce()

        assertEquals(listOf("STORED"), send("evt-1", chars = 1_500).map { it.state })
        assertEquals(0 to 1, small.deposits.size to mine.deposits.size)

        own = emptyList()
        val refused = send("evt-2", chars = 1_500).single()
        assertEquals("FAILED", refused.state)
        assertTrue(refused.reason!!.startsWith(app.pulse4.sync.TransportResult.TOO_LARGE), "reason=${refused.reason}")
    }

    @Test
    fun messagesWaitingInABackupMailboxAreDownloadedToo() {
        val first = Node(0x11)
        val backup = Node(0x21)
        own = listOf(Mailbox(first.hash), Mailbox(backup.hash))
        first.announce()
        backup.announce()
        val same = ByteArray(96) { it.toByte() }
        first.put(same)
        backup.put(same)
        backup.put(ByteArray(96) { (it + 9).toByte() })

        bridge.syncInbox()

        assertTrue(first.stored.isEmpty())
        assertTrue(backup.stored.isEmpty(), "a copy already downloaded elsewhere is deleted as well")

        bridge.syncInbox()
        assertEquals(2 to 1, first.listed to backup.listed, "backups are asked only from time to time")
    }

    @Test
    fun backupMailboxTakesOverWhenTheFirstOneIsSilent() {
        val backup = Node(0x21)
        own = listOf(Mailbox("cd".repeat(16)), Mailbox(backup.hash))
        backup.announce()
        backup.put(ByteArray(96) { it.toByte() })

        bridge.syncInbox()

        assertTrue(backup.stored.isEmpty())
        assertEquals(backup.hash, bridge.mailboxUse().activeKey)
        assertEquals(setOf("cd".repeat(16)), bridge.mailboxUse().failedKeys)
    }

    @Test
    fun mailboxRestrictedToWifiIsNotUsedOnMobileData() {
        val wifi = Node(0x11).apply { announce() }
        own = listOf(Mailbox(wifi.hash, network = NetworkRestriction.WIFI_ONLY))
        bridge.transportOverride = { CurrentTransport.CELLULAR }
        assertEquals(emptyList(), bridge.mailboxTargets(contact))
        bridge.syncInbox()
        assertEquals(0, wifi.listed)
        bridge.transportOverride = { CurrentTransport.WIFI_LIKE }
        assertEquals(listOf(wifi.hash), bridge.mailboxTargets(contact))
    }
}
