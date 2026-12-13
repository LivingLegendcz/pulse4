package app.pulse4.android.reticulum

import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

class LanPeerAuthTest {
    private val rnd = SecureRandom()
    private fun key() = X25519PrivateKeyParameters(rnd)

    @Test
    fun `pair key is symmetric and differs per pair`() {
        val a = key(); val b = key(); val c = key()
        val ab = LanPeerAuth.pairKey(a, b.generatePublicKey().encoded)
        val ba = LanPeerAuth.pairKey(b, a.generatePublicKey().encoded)
        val ac = LanPeerAuth.pairKey(a, c.generatePublicKey().encoded)
        assertTrue(ab.contentEquals(ba))
        assertFalse(ab.contentEquals(ac))
    }

    @Test
    fun `who tag only matches for the right pair and nonce`() {
        val a = key(); val b = key(); val attacker = key()
        val nonce = LanPeerAuth.newNonceHex()
        assertTrue(LanPeerAuth.isValidNonceHex(nonce))
        val serverTag = LanPeerAuth.whoTag(LanPeerAuth.pairKey(a, b.generatePublicKey().encoded), nonce)
        val clientExpected = LanPeerAuth.whoTag(LanPeerAuth.pairKey(b, a.generatePublicKey().encoded), nonce)
        assertTrue(LanPeerAuth.tagsEqual(clientExpected, serverTag))
        // An attacker that only knows public keys cannot produce the tag:
        val forged = LanPeerAuth.whoTag(LanPeerAuth.pairKey(attacker, b.generatePublicKey().encoded), nonce)
        assertFalse(LanPeerAuth.tagsEqual(clientExpected, forged))
        // A tag for another nonce (replay) does not match:
        val replay = LanPeerAuth.whoTag(LanPeerAuth.pairKey(a, b.generatePublicKey().encoded), LanPeerAuth.newNonceHex())
        assertFalse(LanPeerAuth.tagsEqual(clientExpected, replay))
    }

    @Test
    fun `bound who tag relayed from another endpoint does not match (audit 2026-12 round 4)`() {
        val a = key(); val b = key()
        val nonce = LanPeerAuth.newNonceHex()
        val realContact = LanPeerAuth.endpointKey(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), 40123)
        val relay = LanPeerAuth.endpointKey(byteArrayOf(192.toByte(), 168.toByte(), 1, 66), 40999)
        // the real contact answers on its own address; the relay forwards that answer from its address
        val serverTag = LanPeerAuth.whoTagBound(LanPeerAuth.pairKey(a, b.generatePublicKey().encoded), nonce, realContact)
        val clientKey = LanPeerAuth.pairKey(b, a.generatePublicKey().encoded)
        assertTrue(LanPeerAuth.tagsEqual(LanPeerAuth.whoTagBound(clientKey, nonce, realContact), serverTag))
        assertFalse(LanPeerAuth.tagsEqual(LanPeerAuth.whoTagBound(clientKey, nonce, relay), serverTag))
        // IPv4-mapped IPv6 and plain IPv4 are the same endpoint
        val mapped = ByteArray(10) + byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 192.toByte(), 168.toByte(), 1, 20)
        assertEquals(realContact, LanPeerAuth.endpointKey(mapped, 40123))
        assertNotEquals(realContact, LanPeerAuth.endpointKey(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), 40124))
    }

    @Test
    fun `ack tag binds the body`() {
        val a = key(); val b = key()
        val k = LanPeerAuth.pairKey(a, b.generatePublicKey().encoded)
        val t1 = LanPeerAuth.ackTag(k, "body-1".toByteArray())
        assertEquals(LanPeerAuth.TAG_HEX_LEN, t1.length)
        assertNotEquals(t1, LanPeerAuth.ackTag(k, "body-2".toByteArray()))
        assertFalse(LanPeerAuth.tagsEqual(t1, null))
        assertFalse(LanPeerAuth.tagsEqual(t1, t1.dropLast(1)))
    }

    @Test
    fun `service name carries no identity and parser enforces limits`() {
        val n1 = LanPeerAuth.randomServiceName()
        assertTrue(n1.startsWith(LanPeerAuth.SERVICE_PREFIX))
        assertNotEquals(n1, LanPeerAuth.randomServiceName())
        assertFalse(LanPeerAuth.isValidNonceHex("zz".repeat(16)))
        val good = "ab".repeat(16)
        val body = (listOf(good, "junk", "AB".repeat(16)) + List(300) { good }).joinToString("\n")
        val tags = LanPeerAuth.parseTags(body)
        assertEquals(LanPeerAuth.MAX_TAGS, tags.size)
        assertTrue(tags.all { it == good })
    }

    @Test
    fun `low order peer key is rejected`() {
        assertFailsWith<IllegalStateException> { LanPeerAuth.pairKey(key(), ByteArray(32)) }
    }
}
