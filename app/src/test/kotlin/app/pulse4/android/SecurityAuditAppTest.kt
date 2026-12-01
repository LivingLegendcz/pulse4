package app.pulse4.android

import app.pulse4.android.reticulum.LinkResourceCoordinator
import app.pulse4.android.reticulum.RnsContext
import app.pulse4.android.reticulum.RnsCrypto
import app.pulse4.android.reticulum.RnsLinkMode
import app.pulse4.android.reticulum.RnsLinkSession
import app.pulse4.android.reticulum.RnsPacketType
import app.pulse4.android.reticulum.RnsResourceAdvertisement
import app.pulse4.android.reticulum.RnsResourceReceiver
import app.pulse4.android.reticulum.RnsResourceSender
import app.pulse4.android.reticulum.RnsResourceStatus
import app.pulse4.domain.PLog
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

class SecurityAuditAppTest {

    private fun createActiveLink(mtu: Int = 500): RnsLinkSession {
        val peerEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { (it + 11).toByte() }, 0)
        val peerEdPub = peerEdPriv.generatePublicKey().encoded
        val peerXPriv = X25519PrivateKeyParameters(ByteArray(32) { (it + 22).toByte() }, 0)
        val peerXPub = peerXPriv.generatePublicKey().encoded
        val peerPub64 = peerXPub + peerEdPub
        val destHash = RnsCrypto.bytesToHex(MessageDigest.getInstance("SHA-256").digest(peerPub64).copyOf(16))

        val link = RnsLinkSession(destinationHash = destHash, destinationPubKey64 = peerPub64, offeredMtu = mtu)
        val sigBytes = RnsCrypto.encodeSignalling(mtu, RnsLinkMode.AES256_CBC)
        val signed = link.linkIdBytes + peerXPub + peerEdPub + sigBytes
        val signer = Ed25519Signer().apply { init(true, peerEdPriv); update(signed, 0, signed.size) }
        val proof = signer.generateSignature() + peerXPub + sigBytes
        assertNotNull(link.handleLinkProof(proof))
        return link
    }

    @Test
    fun `H-6 LinkResourceCoordinator rejects reflected outbound ADV and unsolicited direct ADV on propagation link`() {
        val link = createActiveLink(mtu = 500)
        val coord = LinkResourceCoordinator()
        val outboundPackets = mutableListOf<ByteArray>()
        assertNotNull(coord.startOutbound(link, Random(1).nextBytes(2048), "ev-out") { outboundPackets.add(it); true })
        val reflectedAdvPayload = outboundPackets.first().copyOfRange(19, outboundPackets.first().size)

        // Reflected own RESOURCE_ADV must be silently ignored (never accepted into inbound!)
        val replies = mutableListOf<ByteArray>()
        coord.handleLinkData(link, RnsContext.RESOURCE_ADV, reflectedAdvPayload) { replies.add(it); true }
        assertEquals(0, coord.activeInboundCount())
        assertTrue(replies.isEmpty())

        // Unsolicited !isResponse RESOURCE_ADV on propagationLink (allowUnsolicitedDirectInbound = false) must be rejected
        val otherSender = RnsResourceSender(link, Random(2).nextBytes(2048), autoCompress = false)
        val otherAdvPkt = otherSender.buildAdvertisementPacket()!!
        val otherAdvPayload = otherAdvPkt.copyOfRange(19, otherAdvPkt.size)
        coord.handleLinkData(
            link = link,
            contextByte = RnsContext.RESOURCE_ADV,
            rawPayload = otherAdvPayload,
            allowUnsolicitedDirectInbound = false,
        ) { replies.add(it); true }
        assertEquals(0, coord.activeInboundCount())
    }

    @Test
    fun `H-8 and M-6 RnsResourceReceiver rejects oversized parts and unencrypted advertisements`() {
        val link = createActiveLink(mtu = 500)
        val sender = RnsResourceSender(link, Random(3).nextBytes(2048), autoCompress = false)
        val advPkt = sender.buildAdvertisementPacket()!!
        val advPlain = link.decryptLinkPayload(advPkt.copyOfRange(19, advPkt.size))!!
        val (receiver, _) = assertNotNull(RnsResourceReceiver.accept(link, advPlain))

        // Oversized part (> link.sdu) must be dropped without increasing receivedCount
        val hugePart = ByteArray(link.sdu + 128) { 0x42 }
        receiver.handlePart(hugePart)
        assertEquals(0, receiver.receivedCount)

        // Unencrypted advertisement (encrypted = false) must be rejected (M-6)
        val adv = assertNotNull(RnsResourceAdvertisement.unpack(advPlain))
        val unencryptedAdv = adv.copy(flags = adv.flags and 0x01.inv())
        assertNull(RnsResourceReceiver.accept(link, unencryptedAdv.pack()))
    }

    @Test
    fun `M-5 and M-6 RnsLinkSession validates proof before mutating state and enforces replay protection`() {
        val peerEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { (it + 31).toByte() }, 0)
        val peerEdPub = peerEdPriv.generatePublicKey().encoded
        val peerXPriv = X25519PrivateKeyParameters(ByteArray(32) { (it + 41).toByte() }, 0)
        val peerXPub = peerXPriv.generatePublicKey().encoded
        val peerPub64 = peerXPub + peerEdPub
        val destHash = RnsCrypto.bytesToHex(MessageDigest.getInstance("SHA-256").digest(peerPub64).copyOf(16))

        val pendingLink = RnsLinkSession(destinationHash = destHash, destinationPubKey64 = peerPub64, offeredMtu = 1000)
        // Bad signature with huge MTU signalling must NOT mutate negotiatedMtu
        val bogusSig = ByteArray(64) { 0x55 }
        val hugeMtuSig = RnsCrypto.encodeSignalling(65535, RnsLinkMode.AES256_CBC)
        assertNull(pendingLink.handleLinkProof(bogusSig + peerXPub + hugeMtuSig))
        assertEquals(500, pendingLink.negotiatedMtu)
        assertEquals(RnsLinkSession.State.PENDING, pendingLink.state)

        // Replay protection on active link rejects second decryption of same ciphertext when enabled
        val active = createActiveLink(mtu = 500)
        val ct = assertNotNull(active.encryptLinkPayload("error-invalid-stamp".toByteArray()))
        assertNotNull(active.decryptLinkPayload(ct, enforceReplayProtection = true))
        assertNull(active.decryptLinkPayload(ct, enforceReplayProtection = true))
    }

    @Test
    fun `M-14 PLog redacts Basic auth, oauth fields, service_ticket and session_key`() {
        val raw = "Authorization: Basic dXNlcjpwYXNz oauth_token=tok123 oauth_signature=sig456 service_ticket=ST-999 session_key=abc123"
        val redacted = PLog.redact(raw, maxLen = 500)
        assertFalse("dXNlcjpwYXNz" in redacted)
        assertFalse("tok123" in redacted)
        assertFalse("sig456" in redacted)
        assertFalse("ST-999" in redacted)
        assertFalse("abc123" in redacted)
    }
}
