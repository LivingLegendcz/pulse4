package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Wire
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Kontakt přidaný až po startu aplikace se na Wi-Fi najde bez restartu: telefony, které hledání našlo, ale nešly
 * ověřit (v telefonu ještě nebyl žádný kontakt, nebo nás protistrana ještě neměla), se zapamatují a ověří znovu,
 * když kontakt přibude nebo když nám kontakt bez známé adresy napíše. Dva skutečné mosty přes loopback; mDNS
 * v testu nahrazuje přímé volání [ReticulumBridge.onLanServiceResolved] (to volá produkční NSD resolver).
 */
class LanContactAddedLaterTest {
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun lanBridge(db: AppDatabase, seedByte: Int): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-lan-later").toFile().also { dirs += it }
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

    private fun found(bridge: ReticulumBridge, name: String) =
        LanPendingPeers.Endpoint(name, "127.0.0.1", bridge.ensureStarted().localPort!!)

    @Test
    fun aPhoneFoundBeforeTheFirstContactIsRecognisedOnceItBecomesOne() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val a = lanBridge(dbA, 0x15)
            val b = lanBridge(dbB, 0x46)
            val infoA = a.ensureStarted()
            val infoB = b.ensureStarted()
            val discovered = CopyOnWriteArrayList<String>()
            a.onLocalPeerDiscovered = { discovered += it }

            // The Wi-Fi search at start-up finds B while A has no contact at all.
            a.onLanServiceResolved(found(b, "svc-b"), infoA.deliveryHash)
            Thread.sleep(300)
            assertTrue(a.localPeerHashes().isEmpty())

            // Pairing in person: B adds A, then A adds B. No new search runs.
            b.addContact(infoA.publicKeyB64)
            val destB = a.addContact(infoB.publicKeyB64)

            waitUntil(10_000, "A knows B's Wi-Fi address") { destB in a.localPeerHashes() }
            assertEquals(listOf(destB), discovered.distinct(), "the queue for B is resumed right away")
        }
    }

    @Test
    fun aContactThatWasNotReadyIsRecognisedWhenItWritesOverWifi() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val a = lanBridge(dbA, 0x27)
            val b = lanBridge(dbB, 0x58)
            val infoA = a.ensureStarted()
            val infoB = b.ensureStarted()

            // A adds B first; B does not know A yet, so B cannot prove the pair key and stays unconfirmed.
            val destB = a.addContact(infoB.publicKeyB64)
            a.onLanServiceResolved(found(b, "svc-b"), infoA.deliveryHash)
            Thread.sleep(500)
            assertTrue(destB !in a.localPeerHashes(), "B is not a confirmed peer before it added A")

            // B finishes the pairing and writes to A over Wi-Fi (B found A's address itself).
            val destA = b.addContact(infoA.publicKeyB64)
            b.registerLocalPeer(destA, "http://127.0.0.1:${infoA.localPort}")
            val msg = MessageBuilder(infoB.deliveryHash).build(
                recipient = destA, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = "2026-12-16",
                objectVersion = 1L, payload = "{}", nowMs = System.currentTimeMillis(),
            )
            b.send(destA, Wire.encode(msg).toString(Charsets.UTF_8), propagated = false, eventId = "hello-1")

            waitUntil(10_000, "A learns B's Wi-Fi address from the remembered search result") { destB in a.localPeerHashes() }
        }
    }
}
