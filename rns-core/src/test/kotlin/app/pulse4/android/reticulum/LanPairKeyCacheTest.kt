package app.pulse4.android.reticulum

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Eighth audit, finding 36: the cached Wi-Fi pair key of a contact was wiped in place by `addContact` (on every pump
 * and every received message) while other threads computed `/pulse4/who` and `X-Pulse4-Ack` tags with the same
 * array. A tag computed in that moment was an HMAC under an all-zero key, which anybody on the network can compute.
 * The cache now hands out keys nobody can change, and only for the key a contact is registered under right now.
 */
class LanPairKeyCacheTest {
    private val rnd = SecureRandom()
    private val self = X25519PrivateKeyParameters(rnd)
    private val peer = X25519PrivateKeyParameters(rnd)
    private val peerPub = peer.generatePublicKey().encoded
    private val nonce = "00112233445566778899aabbccddeeff"
    private val endpoint = LanPeerAuth.endpointKey(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), 40123)
    private val body = ByteArray(4096) { it.toByte() }

    private fun realKey() = LanPeerAuth.pairKey(self, peerPub)
    private val whoUnderRealKey = LanPeerAuth.whoTagBound(realKey(), nonce, endpoint)
    private val ackUnderRealKey = LanPeerAuth.ackTag(realKey(), body)
    private val whoUnderZeroKey = LanPeerAuth.whoTagBound(ByteArray(32), nonce, endpoint)
    private val ackUnderZeroKey = LanPeerAuth.ackTag(ByteArray(32), body)

    @Test
    fun `a key that was handed out keeps its value whatever happens to the cache afterwards`() {
        val cache = LanPairKeyCache()
        var registered: String? = "peer-key"
        val held = assertNotNull(cache.get("contact", self, { registered }) { realKey() })
        assertEquals(whoUnderRealKey, held.whoTagBound(nonce, endpoint))

        // Everything addContact, removeContact and a restart can do to the cache while a thread still holds the key.
        cache.forget("contact")
        registered = "another-key"
        assertNotNull(cache.get("contact", self, { registered }) { LanPeerAuth.pairKey(self, X25519PrivateKeyParameters(rnd).generatePublicKey().encoded) })
        registered = null
        assertNull(cache.get("contact", self, { registered }) { realKey() })
        cache.clear()

        assertEquals(whoUnderRealKey, held.whoTagBound(nonce, endpoint), "the tag is still the one under the real key")
        assertEquals(ackUnderRealKey, held.ackTag(body))
        assertNotEquals(whoUnderZeroKey, held.whoTagBound(nonce, endpoint))
        assertNotEquals(ackUnderZeroKey, held.ackTag(body))
    }

    @Test
    fun `the cache keeps its own copy and wipes only the bytes that never left it`() {
        val cache = LanPairKeyCache()
        val derived = realKey()
        val held = assertNotNull(cache.get("contact", self, { "peer-key" }) { derived })
        assertTrue(derived.all { it == 0.toByte() }, "the derived array is wiped once the cache copied it")
        assertEquals(whoUnderRealKey, held.whoTagBound(nonce, endpoint), "the key that was handed out is not")
        assertEquals(ackUnderRealKey, held.ackTag(body))
    }

    @Test
    fun `registering the same contact again keeps its key, a changed key or identity makes a new one`() {
        val cache = LanPairKeyCache()
        var derivations = 0
        val derive = { _: String -> derivations++; realKey() }
        val first = cache.get("contact", self, { "peer-key" }, derive)
        repeat(50) { assertSame(first, cache.get("contact", self, { "peer-key" }, derive)) }
        assertEquals(1, derivations, "the key is derived once, however often the contact is registered")

        // The contact is registered under another key: the old pair key is not handed out for it.
        val other = X25519PrivateKeyParameters(rnd).generatePublicKey().encoded
        val second = assertNotNull(cache.get("contact", self, { "other-key" }) { LanPeerAuth.pairKey(self, other) })
        assertNotSame(first, second)
        assertNotEquals(whoUnderRealKey, second.whoTagBound(nonce, endpoint))
        // This phone has another identity (the bridge was started again with another key).
        val newSelf = X25519PrivateKeyParameters(rnd)
        val third = assertNotNull(cache.get("contact", newSelf, { "other-key" }) { LanPeerAuth.pairKey(newSelf, other) })
        assertNotSame(second, third)
        assertEquals(LanPeerAuth.whoTagBound(LanPeerAuth.pairKey(newSelf, other), nonce, endpoint), third.whoTagBound(nonce, endpoint))
        assertEquals(1, cache.size)
    }

    @Test
    fun `somebody who is no contact gets no key and leaves nothing behind`() {
        val cache = LanPairKeyCache()
        assertNull(cache.get("stranger", self, { null }) { error("nothing is derived for a stranger") })
        assertNull(cache.get("contact", null, { "peer-key" }) { error("nothing is derived before the identity is loaded") })
        assertNull(cache.get("contact", self, { "peer-key" }) { null }, "a key that cannot be derived is no key")
        assertEquals(0, cache.size)

        // A contact that was removed: the key it had is not handed out any more, also without forget().
        assertNotNull(cache.get("contact", self, { "peer-key" }) { realKey() })
        assertNull(cache.get("contact", self, { null }) { error("not derived") })
        assertEquals(0, cache.size)
    }

    @Test
    fun `a contact removed or changed while its key was being derived gets no key and leaves no entry`() {
        val cache = LanPairKeyCache()
        // removeContact runs between the first look at the contact and the insert into the cache
        var registered: String? = "peer-key"
        assertNull(cache.get("contact", self, { registered }) { realKey().also { registered = null; cache.forget("contact") } })
        assertEquals(0, cache.size)
        // the same when the contact got another key meanwhile
        registered = "peer-key"
        assertNull(cache.get("contact", self, { registered }) { realKey().also { registered = "other-key"; cache.forget("contact") } })
        assertEquals(0, cache.size)
    }

    /**
     * The audit's race itself: threads compute who and ACK tags all the time while other threads do what `addContact`
     * and `removeContact` do. With a shared array that is wiped in place, some tag comes out under the all-zero key.
     */
    @Test
    fun `no tag is ever computed under a wiped key while contacts are registered and removed concurrently`() {
        val cache = LanPairKeyCache()
        val registry = ConcurrentHashMap<String, String>().apply { put("contact", "peer-key") }
        val stop = AtomicBoolean(false)
        val wrong = ConcurrentHashMap.newKeySet<String>()
        val computed = AtomicLong()
        val start = CountDownLatch(1)
        val readers = (0 until 4).map { n ->
            thread(name = "tags-$n") {
                start.await()
                while (!stop.get()) {
                    val key = cache.get("contact", self, { registry["contact"] }) { realKey() } ?: continue
                    val tag = if (n % 2 == 0) key.whoTagBound(nonce, endpoint) else key.ackTag(body)
                    val expected = if (n % 2 == 0) whoUnderRealKey else ackUnderRealKey
                    if (tag != expected) wrong += tag
                    computed.incrementAndGet()
                }
            }
        }
        val writers = (0 until 2).map { n ->
            thread(name = "contacts-$n") {
                start.await()
                while (!stop.get()) {
                    // addContact with the same key (every pump), a removed and re-added contact, a restart
                    cache.forget("contact")
                    registry.remove("contact")
                    cache.forget("contact")
                    registry["contact"] = "peer-key"
                    if (n == 0) cache.clear()
                }
            }
        }
        start.countDown()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3000)
        while (System.nanoTime() < deadline && computed.get() < 50_000) Thread.sleep(10)
        stop.set(true)
        (readers + writers).forEach { it.join(10_000) }

        assertTrue(computed.get() > 1_000, "the readers did compute tags (${computed.get()})")
        assertFalse(whoUnderZeroKey in wrong || ackUnderZeroKey in wrong, "a tag was computed under an all-zero key")
        assertTrue(wrong.isEmpty(), "every tag is the one under the real pair key, got ${wrong.size} others")
    }
}
