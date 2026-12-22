package app.pulse4.android.reticulum

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Responder side of an RNS Link (`Link.validate_request` / `prove` / `rtt_packet`): the app answers link requests to
 * its own `lxmf.delivery` destination so that contacts can deliver directly over a link (LXMF DIRECT) instead of
 * oversize raw packets. The initiator in these tests is the production [RnsLinkSession] initiator, which the
 * interop harness checks against RNS 1.6.2.
 */
class RnsLinkResponderTest {

    private class Identity(seed: Int) {
        val edPriv = Ed25519PrivateKeyParameters(ByteArray(32) { (seed + it).toByte() }, 0)
        val xPriv = X25519PrivateKeyParameters(ByteArray(32) { (seed * 3 + it).toByte() }, 0)
        val pub64: ByteArray = xPriv.generatePublicKey().encoded + edPriv.generatePublicKey().encoded
        val destHex: String = RnsCrypto.bytesToHex(MessageDigest.getInstance("SHA-256").digest(pub64).copyOf(16))
    }

    private val responder = Identity(0x21)
    private val initiatorIdentity = Identity(0x55)

    private fun payloadOf(pkt: ByteArray): ByteArray = pkt.copyOfRange(19, pkt.size)

    private class Pair2(val initiator: RnsLinkSession, val accepted: RnsLinkSession)

    private fun establish(offeredMtu: Int = 16_384, transform: (ByteArray) -> ByteArray = { it }): Pair2 {
        val initiator = RnsLinkSession(responder.destHex, responder.pub64, offeredMtu = offeredMtu)
        val request = transform(initiator.buildLinkRequestPacket(ByteArray(16) { 0x77 }))
        val accepted = assertNotNull(RnsLinkSession.accept(request, responder.destHex, responder.edPriv))
        assertEquals(initiator.linkIdHex, accepted.session.linkIdHex, "both ends must derive the same link id")
        assertEquals(RnsLinkSession.State.PENDING, accepted.session.state)
        assertFalse(accepted.session.isInitiator)
        assertTrue(initiator.isInitiator)

        val proof = accepted.proofPacket
        assertEquals(0x0F, proof[0].toInt() and 0xFF, "LRPROOF is a HEADER_1 PROOF packet addressed to the link")
        assertContentEquals(initiator.linkIdBytes, proof.copyOfRange(2, 18))
        assertEquals(RnsContext.LRPROOF, proof[18])
        val rttPacket = assertNotNull(initiator.handleLinkProof(payloadOf(proof)), "initiator must accept the proof")
        assertEquals(RnsContext.LRRTT, rttPacket[18])
        assertTrue(accepted.session.handleLinkRtt(payloadOf(rttPacket)))
        assertEquals(RnsLinkSession.State.ACTIVE, accepted.session.state)
        assertEquals(RnsLinkSession.State.ACTIVE, initiator.state)
        return Pair2(initiator, accepted.session)
    }

    @Test
    fun initiatorAndResponderShareKeysMtuAndProveEachOthersPackets() {
        val link = establish()
        assertEquals(16_384, link.initiator.negotiatedMtu)
        assertEquals(16_384, link.accepted.negotiatedMtu)

        // Initiator -> responder: encrypted DATA, proven with the destination identity key.
        val toResponder = assertNotNull(link.initiator.buildEncryptedLinkPacket(RnsContext.NONE, "ping".toByteArray()))
        assertContentEquals("ping".toByteArray(), link.accepted.decryptLinkPayload(payloadOf(toResponder), enforceReplayProtection = true))
        assertNull(link.accepted.decryptLinkPayload(payloadOf(toResponder), enforceReplayProtection = true), "replay must be dropped")
        val hash1 = RnsCrypto.packetHash(toResponder)
        val proof1 = assertNotNull(link.accepted.buildPacketProof(hash1))
        assertEquals(0x0F, proof1[0].toInt() and 0xFF)
        assertEquals(RnsContext.NONE, proof1[18])
        assertTrue(link.initiator.verifyPacketProof(payloadOf(proof1), hash1))

        // Responder -> initiator (backchannel): proven with the initiator's ephemeral link key.
        val toInitiator = assertNotNull(link.accepted.buildEncryptedLinkPacket(RnsContext.NONE, "pong".toByteArray()))
        assertContentEquals("pong".toByteArray(), link.initiator.decryptLinkPayload(payloadOf(toInitiator), enforceReplayProtection = true))
        val hash2 = RnsCrypto.packetHash(toInitiator)
        val proof2 = assertNotNull(link.initiator.buildPacketProof(hash2))
        assertTrue(link.accepted.verifyPacketProof(payloadOf(proof2), hash2))

        // A proof for another packet, or signed by the wrong side, does not verify.
        assertFalse(link.initiator.verifyPacketProof(payloadOf(proof1), hash2))
        assertFalse(link.accepted.verifyPacketProof(payloadOf(proof1), hash1))
    }

    @Test
    fun linkRequestWhoseSignallingWasStrippedByAHopComesUpWithMtu500() {
        // A transit node whose next hop has no MTU discovery (UDP, I2P, LoRa) cuts the 3 signalling bytes off.
        val link = establish { it.copyOf(it.size - 3) }
        assertEquals(500, link.accepted.negotiatedMtu)
        assertEquals(500, link.initiator.negotiatedMtu)
        assertEquals(431, link.accepted.mdu)
    }

    @Test
    fun signalledMtuIsClampedToWhatTheResponderAccepts() {
        val initiator = RnsLinkSession(responder.destHex, responder.pub64, offeredMtu = 32_768)
        val accepted = assertNotNull(
            RnsLinkSession.accept(initiator.buildLinkRequestPacket(), responder.destHex, responder.edPriv, maxMtu = 8_192),
        )
        assertEquals(8_192, accepted.session.negotiatedMtu)
        assertNotNull(initiator.handleLinkProof(payloadOf(accepted.proofPacket)))
        assertEquals(8_192, initiator.negotiatedMtu)
    }

    @Test
    fun identifyRevealsTheInitiatorIdentityOnlyWithAValidSignature() {
        val link = establish()
        val identify = assertNotNull(link.initiator.buildIdentifyPacket(initiatorIdentity.pub64, initiatorIdentity.edPriv))
        assertEquals(RnsContext.LINKIDENTIFY, identify[18])
        assertContentEquals(initiatorIdentity.pub64, link.accepted.verifyLinkIdentify(payloadOf(identify)))

        // Somebody else's public key with a signature made by a different key.
        val other = establish()
        val forged = assertNotNull(other.initiator.buildIdentifyPacket(responder.pub64, initiatorIdentity.edPriv))
        assertNull(other.accepted.verifyLinkIdentify(payloadOf(forged)))
        // The initiator side never accepts an identify packet.
        assertNull(link.initiator.verifyLinkIdentify(payloadOf(identify)))
    }

    @Test
    fun malformedOrMisaddressedLinkRequestsAreRejected() {
        val initiator = RnsLinkSession(responder.destHex, responder.pub64)
        val request = initiator.buildLinkRequestPacket()
        assertNull(RnsLinkSession.accept(request, initiatorIdentity.destHex, responder.edPriv), "request for another destination")
        assertNull(RnsLinkSession.accept(request.copyOf(request.size - 1), responder.destHex, responder.edPriv), "bad payload size")
        assertNull(RnsLinkSession.accept(request.copyOf(10), responder.destHex, responder.edPriv), "truncated packet")
        val data = request.clone().also { it[0] = (it[0].toInt() and 0xFC).toByte() }
        assertNull(RnsLinkSession.accept(data, responder.destHex, responder.edPriv), "not a LINKREQUEST packet")
        val aes128 = request.clone().also { it[it.size - 3] = (it[it.size - 3].toInt() and 0x1F).toByte() }
        assertNull(RnsLinkSession.accept(aes128, responder.destHex, responder.edPriv), "only AES-256-CBC links are enabled")
        val zeroKey = request.clone().also { java.util.Arrays.fill(it, 19, 19 + 32, 0) }
        assertNull(RnsLinkSession.accept(zeroKey, responder.destHex, responder.edPriv), "all-zero X25519 key")
    }

    @Test
    fun proofSignedByAnotherIdentityIsNotAcceptedByTheInitiator() {
        val initiator = RnsLinkSession(responder.destHex, responder.pub64)
        val impostor = assertNotNull(
            RnsLinkSession.accept(initiator.buildLinkRequestPacket(), responder.destHex, initiatorIdentity.edPriv),
        )
        assertNull(initiator.handleLinkProof(payloadOf(impostor.proofPacket)))
        assertEquals(RnsLinkSession.State.PENDING, initiator.state)
    }

    @Test
    fun responderStaysPendingUntilAValidRttPacketArrives() {
        val initiator = RnsLinkSession(responder.destHex, responder.pub64)
        val accepted = assertNotNull(RnsLinkSession.accept(initiator.buildLinkRequestPacket(), responder.destHex, responder.edPriv))
        assertNull(accepted.session.buildPacketProof(ByteArray(32)), "no proofs before the link is active")
        assertFalse(accepted.session.handleLinkRtt(ByteArray(64) { 0x01 }), "garbage is not an RTT packet")
        assertEquals(RnsLinkSession.State.PENDING, accepted.session.state)
        val rtt = assertNotNull(initiator.handleLinkProof(payloadOf(accepted.proofPacket)))
        assertTrue(accepted.session.handleLinkRtt(payloadOf(rtt)))
        assertFalse(accepted.session.handleLinkRtt(payloadOf(rtt)), "a replayed RTT packet changes nothing")
        // Resources and keepalives rely on these on both roles.
        assertNotNull(accepted.session.buildKeepaliveResponsePacket())
        assertNotNull(accepted.session.buildLinkClosePacket())
    }
}
