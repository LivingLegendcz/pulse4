package app.pulse4.android.reticulum

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Two ends of a stream, as an L2CAP channel would give them; closing one end unblocks both. */
internal fun nearbyChannelPair(): Pair<NearbyChannel, NearbyChannel> {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val a = Socket(server.inetAddress, server.localPort)
        val b = server.accept()
        fun channel(s: Socket) = NearbyChannel(s.getInputStream(), s.getOutputStream()) { s.close() }
        return channel(a) to channel(b)
    }
}

internal fun <T> inBackground(block: () -> T): CompletableFuture<T> = CompletableFuture<T>().also { f ->
    thread(isDaemon = true) { runCatching(block).fold({ f.complete(it) }, { f.completeExceptionally(it) }) }
}

internal fun pairKey(byteAt: (Int) -> Byte): LanPairKey =
    LanPairKeyCache().get("contact", "self", { "key" }) { ByteArray(32) { byteAt(it) } }!!

class NearbyLinkTest {
    private val key = pairKey { 7 }
    private val otherKey = pairKey { 9 }

    private fun shake(aContacts: List<Pair<String, LanPairKey>>, bContacts: List<Pair<String, LanPairKey>>): Pair<NearbyHandshake, NearbyHandshake> {
        val (a, b) = nearbyChannelPair()
        val fa = inBackground { NearbyLink.handshake(a, connecting = true, TOKEN_A, aContacts) }
        val fb = inBackground { NearbyLink.handshake(b, connecting = false, TOKEN_B, bContacts) }
        return fa.get(5, TimeUnit.SECONDS) to fb.get(5, TimeUnit.SECONDS)
    }

    private fun linked(): Pair<NearbyLink, NearbyLink> {
        val (a, b) = shake(listOf("bob" to key), listOf("alice" to key))
        return assertIs<NearbyHandshake.Verified>(a).link to assertIs<NearbyHandshake.Verified>(b).link
    }

    @Test
    fun contactsRecogniseEachOtherAmongOtherContacts() {
        val (a, b) = shake(
            listOf("x" to otherKey, "bob" to key),
            (1..20).map { "c$it" to pairKey { i -> (it * 3 + i).toByte() } } + ("alice" to key),
        )
        assertEquals("bob", assertIs<NearbyHandshake.Verified>(a).link.peerHash)
        assertEquals("alice", assertIs<NearbyHandshake.Verified>(b).link.peerHash)
        assertEquals(TOKEN_B, a.peerToken)
        assertEquals(TOKEN_A, b.peerToken)
    }

    @Test
    fun strangersLearnNothingAndGetNoLink() {
        val (a, b) = shake(listOf("bob" to otherKey), listOf("alice" to key))
        assertEquals(NearbyHandshake.NotContact, a)
        assertEquals(NearbyHandshake.NotContact, b)
        val (c, d) = shake(emptyList(), emptyList())
        assertEquals(NearbyHandshake.NotContact, c)
        assertEquals(NearbyHandshake.NotContact, d)
    }

    /** Security audit 6 (10): a stranger must not learn how many contacts the phone has, not even roughly. */
    @Test
    fun theAnswerToAStrangerDoesNotDependOnTheNumberOfContacts() {
        fun answerSize(contacts: Int): Int {
            val (a, b) = nearbyChannelPair()
            inBackground { NearbyLink.handshake(b, connecting = false, TOKEN_B, (1..contacts).map { "c$it" to pairKey { i -> (it + i).toByte() } }) }
            val hello = "P4BT".toByteArray() + 1 + ByteArray(16) + ByteArray(6)
            java.io.DataOutputStream(a.output).run { writeByte(1); writeInt(hello.size); write(hello); flush() }
            val input = java.io.DataInputStream(a.input)
            input.readByte()
            input.skipBytes(input.readInt())
            assertEquals(2, input.readByte().toInt())
            val tags = ByteArray(input.readInt()).also(input::readFully).toString(Charsets.US_ASCII)
            a.close()
            assertEquals(LanPeerAuth.MAX_TAGS, LanPeerAuth.parseTags(tags).distinct().size)
            return tags.length
        }
        assertEquals(answerSize(0), answerSize(1))
        assertEquals(answerSize(1), answerSize(60))
    }

    @Test
    fun recordedAnswersAndReflectedTagsDoNotWork() {
        val t1 = byteArrayOf(1)
        val t2 = byteArrayOf(2)
        assertNotEquals(key.nearbyTag("accepting", t1), key.nearbyTag("accepting", t2))
        assertNotEquals(key.nearbyTag("accepting", t1), key.nearbyTag("connecting", t1))
    }

    /** Both sides push the largest messages at once; a design that answers from the reading thread would deadlock. */
    @Test
    fun largeMessagesFlowBothWaysAtOnce() {
        val (a, b) = linked()
        val atA = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        val atB = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        a.start { atA += it; true }
        b.start { atB += it; true }
        val big = ByteArray(NearbyLink.MAX_ENVELOPE_BYTES) { it.toByte() }
        val fa = inBackground { (1..20).all { a.send(big) } }
        val fb = inBackground { (1..20).all { b.send(big) } }
        assertTrue(fa.get(30, TimeUnit.SECONDS))
        assertTrue(fb.get(30, TimeUnit.SECONDS))
        assertEquals(20, atA.size)
        assertEquals(20, atB.size)
        assertContentEquals(big, atA.last())
        a.close()
        b.close()
    }

    @Test
    fun refusedOversizedAndLostMessagesAreNotReportedAsDelivered() {
        val (a, b) = linked()
        a.start { true }
        b.start { false }
        assertFalse(a.send(byteArrayOf(1)), "the receiver refused the envelope")
        assertTrue(a.isOpen)
        assertFalse(a.send(ByteArray(NearbyLink.MAX_ENVELOPE_BYTES + 1)))
        b.close()
        assertFalse(a.send(byteArrayOf(1)), "the other phone is gone")
        assertFalse(a.isOpen)
    }

    @Test
    fun silentReceiverTimesOutAndEndsTheLink() {
        val (a, _) = linked()
        a.start { true } // the other side never starts reading
        assertFalse(a.send(byteArrayOf(1), timeoutMs = 200))
        assertFalse(a.isOpen)
    }

    @Test
    fun doneCanBeTakenBack() {
        val (a, b) = linked()
        a.start { true }
        b.start { true }
        a.announceDone(true)
        waitUntil { b.remoteDone }
        a.announceDone(false)
        waitUntil { !b.remoteDone }
        a.close()
        waitUntil { !b.isOpen }
    }

    @Test
    fun garbageAndHugeFramesEndTheHandshake() {
        for (junk in listOf("GET / HTTP/1.1\r\n\r\n".toByteArray(), byteArrayOf(1, 0x7F, -1, -1, -1))) {
            val (a, b) = nearbyChannelPair()
            val f = inBackground { NearbyLink.handshake(b, connecting = false, TOKEN_B, listOf("alice" to key)) }
            a.output.write(junk)
            a.output.flush()
            val e = assertFailsWith<ExecutionException> { f.get(5, TimeUnit.SECONDS) }
            assertIs<IOException>(e.cause)
            a.close()
        }
    }

    @Test
    fun busyPhoneSaysSoInsteadOfLookingBroken() {
        val (a, b) = nearbyChannelPair()
        val f = inBackground { NearbyLink.handshake(a, connecting = true, TOKEN_A, listOf("bob" to key)) }
        NearbyLink.refuseBusy(b)
        val e = assertFailsWith<ExecutionException> { f.get(5, TimeUnit.SECONDS) }
        assertIs<NearbyBusyException>(e.cause)
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "condition not met in time")
            Thread.sleep(10)
        }
    }

    private companion object {
        const val TOKEN_A = "aaaaaaaaaaaa"
        const val TOKEN_B = "bbbbbbbbbbbb"
    }
}
