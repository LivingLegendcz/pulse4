package app.pulse4.android.reticulum

import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

class RnsRatchetsTest {
    @Test
    fun `rotation respects the interval and the retention limit`() {
        val (r1, changed1) = RnsRatchets.rotateIfDue(emptyList(), nowSec = 1_000)
        assertTrue(changed1)
        assertEquals(1, r1.size)
        val (r2, changed2) = RnsRatchets.rotateIfDue(r1, nowSec = 1_000 + RnsRatchets.ROTATION_INTERVAL_SEC - 1)
        assertFalse(changed2)
        assertEquals(r1, r2)
        var ring = r1
        repeat(5) { i -> ring = RnsRatchets.rotateIfDue(ring, nowSec = 10_000L + i * 2_000L, maxRetained = 3).first }
        assertEquals(3, ring.size)
        assertEquals(18_000L, ring.first().createdSec)
        // A clock that jumped backwards still rotates instead of keeping a "future" key forever:
        assertTrue(RnsRatchets.rotateIfDue(ring, nowSec = 5).second)
    }

    @Test
    fun `ring survives encode and decode and rejects garbage`() {
        var ring = emptyList<RnsRatchets.Key>()
        repeat(4) { i -> ring = RnsRatchets.rotateIfDue(ring, nowSec = i * 4_000L).first }
        val decoded = assertNotNull(RnsRatchets.decode(RnsRatchets.encode(ring)))
        assertEquals(ring.map { it.createdSec }, decoded.map { it.createdSec })
        assertTrue(ring.zip(decoded).all { (a, b) -> a.priv32.contentEquals(b.priv32) })
        assertNull(RnsRatchets.decode(byteArrayOf(9, 0, 0, 0, 0)))
        assertNull(RnsRatchets.decode(RnsRatchets.encode(ring).copyOf(30)))
    }

    @Test
    fun `ratchet id matches RNS definition`() {
        val key = RnsRatchets.newKey(0)
        val expected = MessageDigest.getInstance("SHA-256").digest(key.pub32).copyOf(10)
        assertTrue(expected.contentEquals(key.id))
        assertEquals(key, RnsRatchets.findById(listOf(RnsRatchets.newKey(0), key), expected))
    }

    @Test
    fun `identity encryption to a ratchet needs that ratchet and honours enforcement`() {
        val rnd = SecureRandom()
        val identity = X25519PrivateKeyParameters(rnd)
        val idHash = ByteArray(16).also(rnd::nextBytes)
        val ratchet = RnsRatchets.newKey(0)
        val ct = RnsCrypto.encryptForIdentity("hello".toByteArray(), ratchet.pub32, idHash)

        assertNull(RnsCrypto.decryptForIdentity(ct, identity, idHash), "static key must not open a ratchet message")
        val other = RnsRatchets.newKey(0)
        val opened = RnsCrypto.decryptForIdentity(ct, identity, idHash, ratchetPrivs = listOf(other.privateKey, ratchet.privateKey))
        assertEquals("hello", opened?.toString(Charsets.UTF_8))

        val staticCt = RnsCrypto.encryptForIdentity("old".toByteArray(), identity.generatePublicKey().encoded, idHash)
        assertEquals("old", RnsCrypto.decryptForIdentity(staticCt, identity, idHash, listOf(ratchet.privateKey))?.toString(Charsets.UTF_8))
        assertNull(RnsCrypto.decryptForIdentity(staticCt, identity, idHash, listOf(ratchet.privateKey), enforceRatchets = true))
    }

    @Test
    fun `decrypts a Python RNS 1_6_2 Identity_encrypt token made for a ratchet`() {
        // Vygenerováno `RNS.Identity().encrypt(pt, ratchet=pub)` z RNS 1.6.2.
        val idPriv = X25519PrivateKeyParameters(RnsCrypto.hexToBytes("a0f4cb892b50c0a5a9d79df33874deee0585fd7001b8c6a479c672ce8b736760"), 0)
        val idHash = RnsCrypto.hexToBytes("21492acd36ef8e7c2374756c65e53998")
        val ratchet = RnsRatchets.Key(RnsCrypto.hexToBytes("10927065fc0165823b4e9b6e43437b69f5e25bf73c26d83c7202e24de962804a"), 0)
        assertEquals("baa115fc914d8ee8fdbbbaff4ff34923470ff9a3962029242fcd285e83911e0d", RnsCrypto.bytesToHex(ratchet.pub32))
        assertEquals("5d00e62c4d187f241c16", RnsCrypto.bytesToHex(ratchet.id))
        val ct = RnsCrypto.hexToBytes(
            "e6b53a0612a67c5f115ae0ce186ee2feeb549f6084753ac390c1ab35f8be582bd18c85c24b827e4e7895561604934c89" +
                "df6592619e5d4e1caf13a8c6b03c11f319a702719572fbdaee705b599ef65f9cb76d2b62eaa83cfc12a44414673af065" +
                "b0c3f01b83c7bb5da57f0d44cf18b90d",
        )
        assertNull(RnsCrypto.decryptForIdentity(ct, idPriv, idHash))
        val pt = RnsCrypto.decryptForIdentity(ct, idPriv, idHash, ratchetPrivs = listOf(ratchet.privateKey))
        assertEquals("pulse4-ratchet-interop", pt?.toString(Charsets.UTF_8))
    }

    @Test
    fun `built announce with ratchet parses and verifies`() {
        val seed = ByteArray(32) { (it + 7).toByte() }
        val ed = org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(seed, 0)
        val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0)
        val pub64 = x.generatePublicKey().encoded + ed.generatePublicKey().encoded
        val sha = MessageDigest.getInstance("SHA-256")
        val nameHash = sha.digest("lxmf.delivery".toByteArray()).copyOf(10)
        val identHash = MessageDigest.getInstance("SHA-256").digest(pub64).copyOf(16)
        val dest = MessageDigest.getInstance("SHA-256").digest(nameHash + identHash).copyOf(16)
        val ratchet = RnsRatchets.newKey(0)
        val sign: (ByteArray) -> ByteArray = { data ->
            org.bouncycastle.crypto.signers.Ed25519Signer().run { init(true, ed); update(data, 0, data.size); generateSignature() }
        }
        val pkt = RnsAnnounceBuilder.build(dest, pub64, nameHash, ByteArray(10) { 1 }, ratchet.pub32, ByteArray(0), sign)
        val parsed = assertNotNull(RnsAnnounceParser.parse(pkt))
        assertTrue(parsed.verified)
        assertTrue(ratchet.pub32.contentEquals(parsed.ratchetPub32))
        val plain = assertNotNull(RnsAnnounceParser.parse(RnsAnnounceBuilder.build(dest, pub64, nameHash, ByteArray(10), null, ByteArray(0), sign)))
        assertTrue(plain.verified)
        assertNull(plain.ratchetPub32)
    }

    @Test
    fun `a replayed older announce does not replace the peer ratchet (audit 2026-12 round 5)`() {
        val old = ByteArray(32) { 1 }
        val current = ByteArray(32) { 2 }
        val now = 2_000_000L
        // first announce: age counts from the announce time, never from the future
        kotlin.test.assertEquals(now - 100, RnsRatchets.peerRatchetUpdate(null, 0L, current, now - 100, now))
        kotlin.test.assertEquals(now, RnsRatchets.peerRatchetUpdate(null, 0L, current, now + 500, now))
        // a replay of an older (or equally old) announce is ignored
        kotlin.test.assertNull(RnsRatchets.peerRatchetUpdate(current, now - 100, old, now - 90_000, now))
        kotlin.test.assertNull(RnsRatchets.peerRatchetUpdate(current, now - 100, old, now - 100, now))
        kotlin.test.assertNull(RnsRatchets.peerRatchetUpdate(current, now - 100, old, 0L, now))
        // a replayed old announce on a fresh install is already stale by its own time stamp
        val stale = RnsRatchets.peerRatchetUpdate(null, 0L, old, now - RnsRatchets.PEER_RATCHET_MAX_AGE_SEC - 1, now)!!
        kotlin.test.assertTrue(now - stale > RnsRatchets.PEER_RATCHET_MAX_AGE_SEC)
        // a newer announce wins, also with the same ratchet (it refreshes its age)
        kotlin.test.assertEquals(now - 10, RnsRatchets.peerRatchetUpdate(current, now - 100, current, now - 10, now))
        kotlin.test.assertEquals(now - 10, RnsRatchets.peerRatchetUpdate(old, now - 100, current, now - 10, now))
    }
}
