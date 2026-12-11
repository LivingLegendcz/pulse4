package app.pulse4.sync

import app.pulse4.sharing.Group
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

class SecurityAuditV0212Test {

    private fun testKeyPair(seedByte: Byte): Triple<ByteArray, ByteArray, PeerKeys> {
        val seed = ByteArray(32) { (it + seedByte.toInt()).toByte() }
        val edPriv = Ed25519PrivateKeyParameters(seed, 0)
        val edPub = edPriv.generatePublicKey().encoded
        val xSeed = MessageDigest.getInstance("SHA-256").digest(seed)
        val xPriv = X25519PrivateKeyParameters(xSeed, 0)
        val xPub = xPriv.generatePublicKey().encoded
        return Triple(xPriv.encoded, edPriv.encoded, PeerKeys(xPub, edPub))
    }

    @Test
    fun `H-1 cancelForGrant cancels in-flight items and onTransportResult cannot resurrect terminal states`() {
        val store = InMemoryOutboxStore()
        val cancelledCallbacks = mutableListOf<String>()
        val ob = OutboxManager(store, onItemCancelled = { cancelledCallbacks += it })
        val b = MessageBuilder("alice")

        val mQueued = b.build("bob", Kinds.PROJECTION_UPSERT, "daily", "d1", 1, "{}", 10, grantRef = "g1")
        val mHanded = b.build("bob", Kinds.PROJECTION_UPSERT, "daily", "d2", 1, "{}", 11, grantRef = "g1")
        val mStored = b.build("bob", Kinds.PROJECTION_UPSERT, "daily", "d3", 1, "{}", 12, grantRef = "g1")

        ob.enqueue(OutboxItem(mQueued.envelope.eventId, "bob", Kinds.PROJECTION_UPSERT, "daily", "d1", 1, "g1", Wire.encode(mQueued), 10))
        ob.enqueue(OutboxItem(mHanded.envelope.eventId, "bob", Kinds.PROJECTION_UPSERT, "daily", "d2", 1, "g1", Wire.encode(mHanded), 11))
        ob.enqueue(OutboxItem(mStored.envelope.eventId, "bob", Kinds.PROJECTION_UPSERT, "daily", "d3", 1, "g1", Wire.encode(mStored), 12))

        ob.onTransportResult(mHanded.envelope.eventId, TransportResult.Handed, 20)
        ob.onTransportResult(mStored.envelope.eventId, TransportResult.StoredInPropagation, 21)

        val cancel = ob.cancelForGrant("g1")
        assertEquals(OutboxManager.CancelResult(cancelled = 1, alreadyLeft = 2), cancel)
        assertEquals(DeliveryState.CANCELLED, store.find(mQueued.envelope.eventId)!!.state)
        assertEquals(DeliveryState.CANCELLED, store.find(mHanded.envelope.eventId)!!.state)
        assertEquals(DeliveryState.CANCELLED, store.find(mStored.envelope.eventId)!!.state)
        assertEquals(3, cancelledCallbacks.size)
        assertTrue(ob.due(Long.MAX_VALUE / 2, localPeers = setOf("bob")).isEmpty())

        // Late transport callbacks must NOT resurrect CANCELLED items
        ob.onTransportResult(mHanded.envelope.eventId, TransportResult.Failed("timeout"), 30)
        ob.onTransportResult(mStored.envelope.eventId, TransportResult.Handed, 31)
        ob.onTransportResult(mQueued.envelope.eventId, TransportResult.StoredInPropagation, 32)
        assertEquals(DeliveryState.CANCELLED, store.find(mQueued.envelope.eventId)!!.state)
        assertEquals(DeliveryState.CANCELLED, store.find(mHanded.envelope.eventId)!!.state)
        assertEquals(DeliveryState.CANCELLED, store.find(mStored.envelope.eventId)!!.state)
        assertTrue(ob.due(Long.MAX_VALUE / 2, localPeers = setOf("bob")).isEmpty())
    }

    @Test
    @Suppress("DEPRECATION")
    fun `H-14 E2eeCrypto blocks v2 downgrade when v3 pinned, rejects bad IV length, empty recipients and non-zero padding`() {
        val (aliceX, aliceEd, alicePub) = testKeyPair(1)
        val (bobX, _, bobPub) = testKeyPair(2)
        val v2 = E2eeCrypto.encryptV2Legacy("alice", "bob", "secret", "ev-1", aliceX, aliceEd, bobPub.x25519Pub32)

        // v2 is never accepted any more (security audit M7), not even with the default policy
        assertNull(
            E2eeCrypto.decrypt(v2, bobX, { if (it == "alice") alicePub else null }, expectedRecipients = setOf("bob")),
        )
        // Rejected when v3 pinned for sender
        assertNull(
            E2eeCrypto.decrypt(
                v2,
                bobX,
                { if (it == "alice") alicePub else null },
                expectedRecipients = setOf("bob"),
                minVersionForSender = { E2eeCrypto.VERSION_V3 },
            ),
        )
        // Rejected when expectedRecipients is empty
        assertNull(
            E2eeCrypto.decrypt(v2, bobX, { if (it == "alice") alicePub else null }, expectedRecipients = emptySet()),
        )
        // Non-12-byte IV in v2 rejected
        val badIvV2 = v2.copy(iv = Base64.getEncoder().encodeToString(ByteArray(16) { 1 }))
        assertNull(
            E2eeCrypto.decrypt(badIvV2, bobX, { if (it == "alice") alicePub else null }, expectedRecipients = setOf("bob")),
        )
        // Non-zero trailing padding byte rejected in unpad()
        val padded = E2eeCrypto.pad("hi".toByteArray(), blockSize = 16)
        padded[padded.lastIndex] = 0x01
        assertNull(E2eeCrypto.unpad(padded))
    }

    @Test
    fun `M-11 Receiver deduplicates ACKs and validates membershipUpdate objectId and version`() {
        var ackCount = 0
        val store = MemReceiverStore(setOf("josef"))
        val rx = Receiver("alice", store, BuiltInHandlers.all(), AckSink { _, _ -> ackCount++ })
        val b = MessageBuilder("josef") { "fixed-ack-id" }

        val ackPayload = Wire.json.encodeToString(Ack.serializer(), Ack("ev-1", Ack.Status.ACCEPTED, null))
        val ackMsg = b.build("alice", Kinds.ACK, "ack", "ev-1", 0L, ackPayload, 100L)
        assertIs<Outcome.AckProcessed>(rx.receive("josef", Wire.encode(ackMsg), 100L))
        assertIs<Outcome.Duplicate>(rx.receive("josef", Wire.encode(ackMsg), 101L))
        assertEquals(1, ackCount)

        val b2 = MessageBuilder("josef")
        // Mismatched objectId vs g.id rejected
        val g = Group("grp-a", "A", "josef", "josef", setOf("josef", "alice"), version = 1L)
        val badObjId = b2.build("alice", Kinds.MEMBERSHIP_UPDATE, "group", "grp-b", 1L, Wire.json.encodeToString(Group.serializer(), g), 200L)
        assertEquals(
            RejectReason.INVALID_PAYLOAD,
            assertIs<Outcome.Rejected>(rx.receive("josef", Wire.encode(badObjId), 200L)).reason,
        )

        // Long.MAX_VALUE version rejected
        val maxVer = g.copy(version = Long.MAX_VALUE)
        val badVer = b2.build("alice", Kinds.MEMBERSHIP_UPDATE, "group", "grp-a", Long.MAX_VALUE, Wire.json.encodeToString(Group.serializer(), maxVer), 201L)
        assertEquals(
            RejectReason.INVALID_PAYLOAD,
            assertIs<Outcome.Rejected>(rx.receive("josef", Wire.encode(badVer), 201L)).reason,
        )
    }

    @Test
    fun `M-13 RnsNodeQr rejects TCP_SERVER and invalid host characters`() {
        val serverJson = """{"v":1,"type":"rns_node","name":"Bad","host":"rns.example.org","port":4242,"transport":"TCP_SERVER"}"""
        assertTrue(RnsNodeQr.decodeAndValidate(serverJson).isFailure)

        val badHostJson = """{"v":1,"type":"rns_node","name":"Bad","host":"rns.example.org/evil?x=1","port":4242,"transport":"TCP_CLIENT"}"""
        assertTrue(RnsNodeQr.decodeAndValidate(badHostJson).isFailure)

        assertFailsWith<IllegalArgumentException> {
            RnsNodeQr.encode(RnsNodeConfig(name = "Srv", host = "127.0.0.1", port = 4242, transport = RnsTransportType.TCP_SERVER))
        }
    }
}
