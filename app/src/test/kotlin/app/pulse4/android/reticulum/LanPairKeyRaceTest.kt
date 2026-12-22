package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Wire
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Eighth audit, finding 36, with a real [ReticulumBridge] and a host on the same network that is nobody's contact.
 *
 * `addContact` runs for every contact on every pump and on every received message. It used to wipe the cached Wi-Fi
 * pair key in place, so a thread that was just checking a `/pulse4/who` answer or an `X-Pulse4-Ack` header could
 * compute the expected tag under an all-zero key. The host here answers exactly with such tags; it must never be
 * taken for the contact, and what is sent to it must never count as delivered.
 */
class LanPairKeyRaceTest {
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()
    private val servers = ArrayList<ServerSocket>()
    private val stop = AtomicBoolean(false)

    @AfterTest
    fun cleanUp() {
        stop.set(true)
        servers.forEach { runCatching { it.close() } }
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun lanBridge(db: AppDatabase, seedByte: Int): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-lan-zero").toFile().also { dirs += it }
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

    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        var c = input.read()
        while (c != -1 && c != '\n'.code) {
            line.write(c)
            c = input.read()
        }
        return if (c == -1 && line.size() == 0) null else line.toString(Charsets.UTF_8).trimEnd('\r')
    }

    /** The request line and the body of one HTTP request. */
    private fun readRequest(input: InputStream): Pair<String, ByteArray> {
        val request = readLine(input).orEmpty()
        val length = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }
            .filter { it.startsWith("content-length:", ignoreCase = true) }
            .map { it.substringAfter(':').trim().toInt() }
            .toList().lastOrNull() ?: 0
        val body = ByteArray(length)
        var read = 0
        var r = 0
        while (read < length && r != -1) {
            r = input.read(body, read, length - read)
            if (r > 0) read += r
        }
        return request to body
    }

    private fun http(vararg headers: String, body: String = ""): ByteArray =
        (listOf("HTTP/1.1 200 OK") + headers + "Content-Length: ${body.length}" + "Connection: close" + "" + body)
            .joinToString(CRLF).toByteArray(Charsets.UTF_8)

    /** What somebody without any pair key answers: every tag computed under an all-zero key. */
    private fun zeroKeyAnswer(socket: Socket, request: String, body: ByteArray): ByteArray {
        val zeroKey = ByteArray(32)
        if (ReticulumBridge.LAN_WHO_PATH !in request) return http("${ReticulumBridge.LAN_ACK_HEADER}: ${LanPeerAuth.ackTag(zeroKey, body)}")
        val endpoint = LanPeerAuth.endpointKey(socket.localAddress.address, socket.localPort)
        return http("Content-Type: text/plain", body = LanPeerAuth.whoTagBound(zeroKey, body.toString(Charsets.UTF_8), endpoint))
    }

    /**
     * A host that knows no pair key. It answers `/pulse4/who` with the tag for the nonce it was asked and its own
     * address, and acknowledges whatever it is sent, both computed under an all-zero key.
     */
    private fun zeroKeyHost(served: AtomicInteger): ServerSocket {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { servers += it }
        thread(name = "zero-key-host", isDaemon = true) {
            generateSequence { runCatching { server.accept() }.getOrNull() }.takeWhile { !stop.get() }.forEach { socket ->
                runCatching {
                    socket.use { s ->
                        s.soTimeout = 5_000
                        val (request, body) = readRequest(s.getInputStream())
                        s.getOutputStream().apply { write(zeroKeyAnswer(s, request, body)); flush() }
                        served.incrementAndGet()
                    }
                }
            }
        }
        return server
    }

    /** What `ReticulumTransport.ensureContactsRegistered` does on every pump and every received message. */
    private fun registerAllTheTime(bridge: ReticulumBridge, contactKeyB64: String, calls: AtomicInteger) =
        thread(name = "add-contact", isDaemon = true) {
            while (!stop.get()) {
                bridge.addContact(contactKeyB64)
                calls.incrementAndGet()
            }
        }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(2)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    @Test
    fun aHostThatAnswersWithTagsUnderAnAllZeroKeyIsNeverTakenForAContact() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val a = lanBridge(dbA, 0x31)
            val infoA = a.ensureStarted()
            // B is a contact of A, but it is not on this network: only its key is known.
            val infoB = lanBridge(dbB, 0x62).ensureStarted()
            val destB = a.addContact(infoB.publicKeyB64)
            val served = AtomicInteger()
            val host = zeroKeyHost(served)
            val calls = AtomicInteger()
            registerAllTheTime(a, infoB.publicKeyB64, calls)

            repeat(ROUNDS) { round ->
                a.onLanServiceResolved(LanPendingPeers.Endpoint("svc-$round", "127.0.0.1", host.localPort), infoA.deliveryHash)
                waitUntil(10_000, "the host was asked who it is (round $round)") { served.get() > round }
                assertFalse(destB in a.localPeerHashes(), "round $round: a host without the pair key became the Wi-Fi route of the contact")
            }
            // The answers are checked on other threads: give the last ones time to finish before the final look.
            Thread.sleep(300)
            assertTrue(a.localPeerHashes().isEmpty(), "nobody on this network proved to be a contact")
            assertTrue(served.get() >= ROUNDS, "the host was asked in every round (${served.get()})")
            assertTrue(calls.get() > ROUNDS, "the contact was registered again and again meanwhile (${calls.get()} times)")
        }
    }

    @Test
    fun whatIsSentToAHostThatAcknowledgesUnderAnAllZeroKeyNeverCountsAsDelivered() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val a = lanBridge(dbA, 0x33)
            val infoA = a.ensureStarted()
            val infoB = lanBridge(dbB, 0x64).ensureStarted()
            val destB = a.addContact(infoB.publicKeyB64)
            val served = AtomicInteger()
            val host = zeroKeyHost(served)
            val calls = AtomicInteger()
            registerAllTheTime(a, infoB.publicKeyB64, calls)

            var handed = 0
            repeat(ROUNDS) { round ->
                // The host's address stands in for the contact's (as if it had won the race of the test above once).
                a.registerLocalPeer(destB, "http://127.0.0.1:${host.localPort}")
                val filler = "x".repeat(if (round % 3 == 0) 60_000 else 300)
                val payload = """{"n":$round,"d":"$filler"}"""
                val msg = MessageBuilder(infoA.deliveryHash).build(
                    recipient = destB, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = "2026-12-22",
                    objectVersion = round.toLong() + 1, payload = payload, nowMs = System.currentTimeMillis(),
                )
                val id = "zero-ack-$round"
                a.send(destB, Wire.encode(msg).toString(Charsets.UTF_8), propagated = false, eventId = id)
                val states = a.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == id }.map { it.state }
                if ("HANDED" in states) handed++
            }
            assertTrue(served.get() >= ROUNDS, "every message did reach the host (${served.get()})")
            assertEquals(0, handed, "a message was marked as handed over on an acknowledgement anybody can compute")
            assertTrue(calls.get() > ROUNDS)
        }
    }

    private companion object {
        const val ROUNDS = 150
        const val CRLF = "\r\n"
    }
}
