package app.pulse4.android.reticulum

import app.pulse4.android.data.NetworkMode
import app.pulse4.sync.ContactHello
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.StrangerMessage
import app.pulse4.sync.Wire
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * H2-01 on the mailbox path: a message from a phone that is not a contact is still deleted from the propagation node
 * (audit H-7, junk must not block the mailbox), but the phone learns about it first: a contact hello becomes a
 * pairing request with the sender's key, anything else only a trace of who tried to reach it.
 */
class StrangerMailboxMessageTest {
    private lateinit var tempDir: File
    private val bridges = mutableListOf<ReticulumBridge>()
    private var propNodeHex = "aa".repeat(16)
    private val nodeEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { 0x31 }, 0)
    private val nodePub64: ByteArray = X25519PrivateKeyParameters(ByteArray(32) { 0x41 }, 0).generatePublicKey().encoded +
        nodeEdPriv.generatePublicKey().encoded

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("pulse4-stranger-mailbox").toFile()
    }

    @AfterTest
    fun tearDown() {
        bridges.forEach { runCatching { it.stop() } }
        tempDir.deleteRecursively()
    }

    private fun bridge(seed: ByteArray): ReticulumBridge = ReticulumBridge(
        context = null,
        secrets = null,
        settings = null,
        filesDirOverride = File(tempDir, "b${bridges.size}").apply { mkdirs() },
        identitySeedOverride = seed,
        propagationNodeOverride = { propNodeHex },
        networkModeOverride = { NetworkMode.MANUAL },
    ).also {
        bridges += it
        it.ensureStarted()
    }

    private fun sign(data: ByteArray): ByteArray = Ed25519Signer().apply {
        init(true, nodeEdPriv)
        update(data, 0, data.size)
    }.generateSignature()

    /** The recipient hears the announce of the node and has an active link to it, as after a normal connect. */
    private fun connectToNode(bridge: ReticulumBridge): RnsLinkSession {
        bridge.setGatewayOnlineForTest(true)
        val sha = MessageDigest.getInstance("SHA-256")
        val nameHash = sha.digest(LxmfCodec.PROPAGATION_APP_NAME.toByteArray(Charsets.UTF_8)).copyOf(10)
        val dest16 = sha.digest(nameHash + sha.digest(nodePub64).copyOf(16)).copyOf(16)
        propNodeHex = RnsCrypto.bytesToHex(dest16)
        val randHash = ByteArray(10) { 0x05 }
        val appData = MsgPack.encode(
            listOf(false, 1700000000L, true, 256L, 10240L, listOf(8, 0, 16), emptyMap<Any?, Any?>(), listOf(8.0, 0, 16)),
        )
        val sig = sign(dest16 + nodePub64 + nameHash + randHash + appData)
        val flags = RnsCrypto.packetFlags(RnsHeaderType.HEADER_1, RnsTransportType.BROADCAST, RnsDestType.SINGLE, RnsPacketType.ANNOUNCE)
        bridge.handleIncomingRnsPacketForTest(
            byteArrayOf(flags, 0x00) + dest16 + byteArrayOf(RnsContext.NONE) + nodePub64 + nameHash + randHash + sig + appData,
        )
        val link = RnsLinkSession(propNodeHex, nodePub64, offeredMtu = 32768)
        val signalling = RnsCrypto.encodeSignalling(32768, RnsLinkMode.AES256_CBC)
        val xPub = nodePub64.copyOfRange(0, 32)
        val edPub = nodePub64.copyOfRange(32, 64)
        assertNotNull(link.handleLinkProof(sign(link.linkIdBytes + xPub + edPub + signalling) + xPub + signalling))
        bridge.setPropagationLinkForTest(link)
        return link
    }

    /** Node that lists what it holds, serves what is asked for and deletes what the client says it has. */
    private class Mailbox(private val bridge: ReticulumBridge, private val link: RnsLinkSession) {
        val messages = LinkedHashMap<String, ByteArray>()

        init {
            bridge.rawPacketSenderOverride = { pkt ->
                if (pkt[18] == RnsContext.REQUEST) answer(pkt)
                true
            }
        }

        fun store(lxd: ByteArray) {
            messages[RnsCrypto.bytesToHex(LxmfStamper.transientId(lxd))] = lxd
        }

        private fun answer(pkt: ByteArray) {
            val data = (MsgPack.decode(link.decryptLinkPayload(pkt.copyOfRange(19, pkt.size))!!).first as List<*>)[2] as List<*>
            val wants = (data[0] as? List<*>)?.map { RnsCrypto.bytesToHex(it as ByteArray) }
            val haves = (data[1] as? List<*>)?.map { RnsCrypto.bytesToHex(it as ByteArray) }
            val value: Any = if (wants == null && haves == null) {
                messages.keys.map { RnsCrypto.hexToBytes(it) }
            } else {
                haves.orEmpty().forEach { messages.remove(it) }
                wants.orEmpty().mapNotNull { messages[it] }
            }
            bridge.handleIncomingRnsPacketForTest(
                link.buildEncryptedLinkPacket(RnsContext.RESPONSE, MsgPack.encode(listOf(RnsCrypto.packetTruncatedHash(pkt), value)))!!,
            )
        }
    }

    /** A phone that scanned the recipient's QR code and deposits for it on the node. */
    private inner class Stranger(seedBase: Int, val name: String) {
        private val seed = ByteArray(32) { (it + seedBase).toByte() }
        private val info = bridge(seed).ensureStarted()
        val id: String = info.deliveryHash
        val pub: String = info.publicKeyB64

        fun deposit(to: ReticulumBridge, wire: ByteArray, eventId: String): ByteArray {
            val recipient = to.ensureStarted()
            val recipientPub = Base64.getDecoder().decode(recipient.publicKeyB64)
            val envelope = E2eeCrypto.encodeEnvelope(
                E2eeCrypto.encrypt(id, recipient.deliveryHash, wire.toString(Charsets.UTF_8), eventId, seed, recipientPub.copyOfRange(0, 32)),
            )
            val lxmf = LxmfCodec.pack(recipient.deliveryHash, id, Ed25519PrivateKeyParameters(seed, 0), envelope.toByteArray(Charsets.UTF_8))
            return LxmfCodec.encryptPropagationPayload(lxmf, recipientPub.copyOfRange(0, 32), RnsCrypto.hexToBytes(recipient.identityHash))
        }

        fun hello(to: ReticulumBridge): ByteArray {
            val item = ContactHello.message(id, pub, name, to.ensureStarted().deliveryHash, System.currentTimeMillis())
            return deposit(to, item.wire, item.eventId)
        }

        fun familyLinkRequest(to: ReticulumBridge): ByteArray {
            val msg = MessageBuilder(id).build(
                to.ensureStarted().deliveryHash, Kinds.FAMILY_LINK_REQUEST, "family_link", "link-1", 1, """{"id":"link-1"}""",
                System.currentTimeMillis(),
            )
            return deposit(to, Wire.encode(msg), msg.envelope.eventId)
        }
    }

    @Test
    fun `messages of a phone that is not a contact are deleted from the node but leave a pairing request and a trace`() {
        val parent = bridge(ByteArray(32) { (it + 1).toByte() })
        val seen = CopyOnWriteArrayList<StrangerMessage>()
        parent.onUnknownSender = { seen += it }
        val mailbox = Mailbox(parent, connectToNode(parent))
        val child = Stranger(101, "Dítě")
        mailbox.store(child.hello(parent))
        mailbox.store(child.familyLinkRequest(parent))

        val accepted = CopyOnWriteArrayList<BridgeEvent.Message>()
        parent.syncInbox { accepted += it; true }

        assertTrue(accepted.isEmpty(), "nothing from a non-contact may be accepted: $accepted")
        assertTrue(mailbox.messages.isEmpty(), "audit H-7: the node must not keep messages the phone cannot accept")
        assertEquals(2, seen.size, "seen: $seen")
        val hello = assertIs<StrangerMessage.Hello>(seen.single { it is StrangerMessage.Hello })
        assertEquals(child.id, hello.address)
        assertEquals(child.pub, hello.pub)
        assertEquals("Dítě", hello.name)
        assertEquals(StrangerMessage.Unknown(child.id, Kinds.FAMILY_LINK_REQUEST), seen.single { it is StrangerMessage.Unknown })
    }

    @Test
    fun `messages of a contact are not reported as coming from a stranger`() {
        val parent = bridge(ByteArray(32) { (it + 1).toByte() })
        val seen = CopyOnWriteArrayList<StrangerMessage>()
        parent.onUnknownSender = { seen += it }
        val mailbox = Mailbox(parent, connectToNode(parent))
        val child = Stranger(101, "Dítě")
        parent.addContact(child.pub)
        mailbox.store(child.familyLinkRequest(parent))

        val accepted = CopyOnWriteArrayList<BridgeEvent.Message>()
        parent.syncInbox { accepted += it; true }

        assertEquals(1, accepted.size)
        assertTrue(seen.isEmpty(), "seen: $seen")
    }
}
