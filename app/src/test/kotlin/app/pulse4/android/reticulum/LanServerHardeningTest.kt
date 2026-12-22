package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Místní server mostu a seznam telefonů čekajících na ověření (revize dávky 2, šestý audit 9 a 10). Skutečné mosty
 * a skutečná TCP spojení přes loopback; mDNS nahrazuje [ReticulumBridge.onLanServiceResolved] jako v
 * [LanContactAddedLaterTest].
 */
class LanServerHardeningTest {
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()
    private val sockets = ArrayList<AutoCloseable>()
    private val rnd = SecureRandom()

    @AfterTest
    fun cleanUp() {
        sockets.forEach { runCatching { it.close() } }
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun lanBridge(db: AppDatabase, seedByte: Int): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-lan-hard").toFile().also { dirs += it }
        val b = ReticulumBridge(
            context = null,
            secrets = null,
            settings = Settings(db),
            filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (seedByte + it).toByte() },
            propagationNodeOverride = null,
            networkModeOverride = { NetworkMode.LOCAL_ONLY },
        )
        bridges += b
        b.ensureStarted()
        return b
    }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    private fun port(bridge: ReticulumBridge): Int = bridge.ensureStarted().localPort!!

    private fun found(bridge: ReticulumBridge, name: String) = LanPendingPeers.Endpoint(name, "127.0.0.1", port(bridge))

    private fun strangerKeyB64(): String = Base64.getEncoder().encodeToString(ByteArray(64).also { rnd.nextBytes(it) })

    private class WhoAnswer(val status: Int, val contentLength: Int, val tags: List<String>)

    /** A bystander's question: a raw `POST /pulse4/who`, no contact relationship. Null when the server hangs up. */
    private fun askWho(port: Int, nonce: String): WhoAnswer? = runCatching {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().apply {
                write("POST /pulse4/who HTTP/1.1${CRLF}Content-Length: ${nonce.length}$CRLF$CRLF$nonce".toByteArray(Charsets.UTF_8))
                flush()
            }
            val text = s.getInputStream().readBytes().toString(Charsets.UTF_8)
            val head = text.substringBefore(CRLF + CRLF)
            val body = text.substringAfter(CRLF + CRLF, "")
            WhoAnswer(
                status = head.lineSequence().first().split(' ')[1].toInt(),
                contentLength = head.lineSequence().first { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt(),
                tags = LanPeerAuth.parseTags(body),
            )
        }
    }.getOrNull()

    @Test
    fun `four connections sending a header byte by byte lose their slots at the deadline (audit 6, finding 9)`() =
        withJdbcRoomDb { db ->
            val server = lanBridge(db, 0x31)
            server.lanServerDeadlineMs = 1_200
            val slow = List(4) { Socket("127.0.0.1", port(server)).also { sockets += it } }
            slow.forEach { it.getOutputStream().apply { write("POST /pulse4/sync HTTP/1.1\r\nX-Slow: ".toByteArray()); flush() } }
            // One header byte every 200 ms: each byte arrives long before the socket timeout that was set for the line.
            val feeding = thread(isDaemon = true) {
                repeat(40) {
                    slow.forEach { s -> runCatching { s.getOutputStream().apply { write('a'.code); flush() } } }
                    Thread.sleep(200)
                }
            }

            // All four server slots are taken now, so a fifth connection is turned away.
            Thread.sleep(300)
            assertEquals(null, askWho(port(server), LanPeerAuth.newNonceHex())?.status, "the server has four slots")

            // After the deadline the slots must be free again although the slow clients keep sending.
            Thread.sleep(1_700)
            assertTrue(feeding.isAlive, "the slow clients are still sending")
            assertEquals(200, askWho(port(server), LanPeerAuth.newNonceHex())?.status, "a real question is served again")
            slow.forEach { s ->
                s.soTimeout = 2_000
                // End of stream or a reset means the server hung up; a read timeout means it is still holding the slot.
                val closed = runCatching { s.getInputStream().read() == -1 }.getOrElse { e ->
                    if (e is SocketTimeoutException) false else if (e is IOException) true else throw e
                }
                assertTrue(closed, "the server hung up on the slow client")
            }
            feeding.interrupt()
        }

    @Test
    fun `the who answer looks the same with no contact and with many (audit 6, finding 10)`() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            withJdbcRoomDb { dbC ->
                val alone = lanBridge(dbA, 0x11)
                val social = lanBridge(dbB, 0x52)
                val friend = lanBridge(dbC, 0x73)
                repeat(6) { social.addContact(strangerKeyB64()) }
                val destSocial = friend.addContact(social.ensureStarted().publicKeyB64)
                social.addContact(friend.ensureStarted().publicKeyB64)

                val nonce = LanPeerAuth.newNonceHex()
                val none = askWho(port(alone), nonce)!!
                val seven = askWho(port(social), nonce)!!
                assertEquals(200, none.status)
                assertEquals(200, seven.status)
                assertEquals(LanPeerAuth.MAX_TAGS, none.tags.size)
                assertEquals(LanPeerAuth.MAX_TAGS, seven.tags.size)
                assertEquals(none.contentLength, seven.contentLength, "the length does not depend on the number of contacts")

                // Asking the same question again must not single out the real tags (random padding would).
                val again = askWho(port(social), nonce)!!
                assertEquals(seven.tags.toSet(), again.tags.toSet())
                assertEquals(none.tags.toSet(), askWho(port(alone), nonce)!!.tags.toSet())

                // A real contact still recognises the phone among the padding.
                friend.onLanServiceResolved(found(social, "svc-social"), friend.ensureStarted().deliveryHash)
                waitUntil(10_000, "the contact is recognised on Wi-Fi") { destSocial in friend.localPeerHashes() }
            }
        }
    }

    @Test
    fun `a failed retry does not keep a phone that left the network on the list`() = withJdbcRoomDb { db ->
        val a = lanBridge(db, 0x21)
        a.addContact(strangerKeyB64())
        val closedPort = ServerSocket(0).use { it.localPort }
        val now = System.currentTimeMillis()
        val almostExpired = now - LanPendingPeers.DEFAULT_TTL_MS + 60_000L
        a.lanPendingPeers.remember(LanPendingPeers.Endpoint("svc-gone", "127.0.0.1", closedPort), nowMs = almostExpired)

        // A new contact makes the bridge ask the remembered phones again; this one no longer answers.
        a.addContact(strangerKeyB64())
        Thread.sleep(1_500)

        assertEquals(1, a.lanPendingPeers.snapshot(now).size, "still remembered until its own time is up")
        assertTrue(
            a.lanPendingPeers.snapshot(now + 120_000L).isEmpty(),
            "the retry must not restart the 30 minutes: only a new sighting by the search does",
        )
    }

    @Test
    fun `phones that accept the connection and stay silent do not delay the contact behind them`() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val a = lanBridge(dbA, 0x35)
            val b = lanBridge(dbB, 0x66)
            val infoA = a.ensureStarted()
            val infoB = b.ensureStarted()
            // Found by the search while A has no contact yet: two silent devices first, the future contact last.
            repeat(2) { i ->
                val silent = ServerSocket(0).also { sockets += it }
                a.onLanServiceResolved(LanPendingPeers.Endpoint("svc-silent-$i", "127.0.0.1", silent.localPort), infoA.deliveryHash)
            }
            a.onLanServiceResolved(found(b, "svc-b"), infoA.deliveryHash)

            b.addContact(infoA.publicKeyB64)
            val destB = a.addContact(infoB.publicKeyB64)

            // One at a time, each silent device costs the whole 15 s deadline of the question before B is asked.
            waitUntil(8_000, "A knows B's Wi-Fi address") { destB in a.localPeerHashes() }
        }
    }
}

/** HTTP line end. */
private const val CRLF = "\r\n"
