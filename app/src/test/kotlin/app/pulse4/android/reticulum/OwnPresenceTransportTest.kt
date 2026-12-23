package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.DbMaintenance
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.OwnPresence
import app.pulse4.android.data.ReceiptRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.CircleSuccessionCheck
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.OutboxManager
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth audit, follow-up to findings 6 and 7: the record of when this phone itself was there ([OwnPresence]), by
 * which the phone of a circle's admin tells a takeover that found it away from one a changed app sends anyway.
 * A real [ReticulumBridge] on loopback under the real [ReticulumTransport] over Room.
 */
class OwnPresenceTransportTest {
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()
    private val day = 24L * 60 * 60 * 1000

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun lanBridge(db: AppDatabase, seedByte: Int): Pair<ReticulumBridge, Settings> {
        val dir = Files.createTempDirectory("pulse4-own-presence").toFile().also { dirs += it }
        val settings = Settings(db)
        val bridge = ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (seedByte + it).toByte() },
            propagationNodeOverride = null,
            networkModeOverride = { NetworkMode.LOCAL_ONLY },
        )
        bridges += bridge
        bridge.ensureStarted()
        return bridge to settings
    }

    private fun notes(db: AppDatabase) = db.identity().receiptsAfter("", 1000).filter { it.author == OwnPresence.AUTHOR }

    @Test
    fun `an exchange that reaches a phone nearby notes that this phone is there, once a day, and one that reaches nobody does not`() =
        withJdbcRoomDb { dbA ->
            withJdbcRoomDb { dbB ->
                val (a, settingsA) = lanBridge(dbA, 0x21)
                val (b, settingsB) = lanBridge(dbB, 0x62)
                val infoA = a.ensureStarted()
                val infoB = b.ensureStarted()
                // the phone nearby is a real one: it takes what this phone sends it and answers
                dbB.contacts().upsert(ContactRow(infoA.deliveryHash, "A", infoA.publicKeyB64, "fp", 0L))
                val transportB = ReticulumTransport(b, settingsB, dbB, OutboxManager(InMemoryOutboxStore()), extraHandlers = { emptyMap() })
                transportB.ensureContactsRegistered()
                b.onEventReceived = { ev -> transportB.processEvent(ev) }
                val transport = ReticulumTransport(a, settingsA, dbA, OutboxManager(InMemoryOutboxStore()), extraHandlers = { emptyMap() })
                val store = RoomReceiverStore(dbA)
                val t0 = System.currentTimeMillis()

                // the phone is on, but it reaches neither a server nor a phone nearby: it is away
                transport.pump(t0, windowMs = 50)
                assertEquals(emptyList(), notes(dbA))
                assertNull(store.lastThereBefore(Long.MAX_VALUE))
                assertTrue(CircleSuccessionCheck.wasAway(t0 + 20 * day, store::lastThereBefore))

                // a phone nearby answers: this one is there
                dbA.contacts().upsert(ContactRow(infoB.deliveryHash, "B", infoB.publicKeyB64, "fp", 0L))
                transport.ensureContactsRegistered()
                a.registerLocalPeer(infoB.deliveryHash, "http://127.0.0.1:${infoB.localPort}")
                transport.pump(t0 + day, windowMs = 50)
                assertEquals(listOf(t0 + day), notes(dbA).map { it.appliedAtMs })
                assertEquals(t0 + day, store.lastThereBefore(t0 + 2 * day))
                assertNull(store.lastThereBefore(t0 + day), "before that moment it was not")

                // one note a day is enough, whoever writes it
                transport.pump(t0 + day + 60_000, windowMs = 50)
                OwnPresence.note(dbA, t0 + day + 120_000)
                assertEquals(listOf(t0 + day), notes(dbA).map { it.appliedAtMs })
                assertTrue(infoB.deliveryHash in a.localPeerHashes(), "precondition: the phone nearby is still reached")
                transport.pump(t0 + 2 * day + 5, windowMs = 50)
                assertEquals(listOf(t0 + day, t0 + 2 * day + 5), notes(dbA).map { it.appliedAtMs }.sorted())

                // a takeover that comes within the next days does not find this phone away; one two weeks later does
                assertFalse(CircleSuccessionCheck.wasAway(t0 + 10 * day, store::lastThereBefore))
                assertTrue(CircleSuccessionCheck.wasAway(t0 + 16 * day + 5, store::lastThereBefore))
            }
        }

    @Test
    fun `every message the phone took counts as being there, and the record lives as long as the receipts`() = withJdbcRoomDb { db ->
        val store = RoomReceiverStore(db)
        val t0 = System.currentTimeMillis()
        store.recordReceipt("e1", "h", "bob", t0)
        store.recordReceipt("e2", "h", "carol", t0 + 5 * day)
        OwnPresence.note(db, t0 + 9 * day)
        assertEquals(t0, store.lastThereBefore(t0 + day))
        assertEquals(t0 + 5 * day, store.lastThereBefore(t0 + 9 * day))
        assertEquals(t0 + 9 * day, store.lastThereBefore(t0 + 30 * day))
        assertNull(store.lastThereBefore(t0))
        // the notes are no contact's receipts: nobody is "heard from" by them
        assertEquals(t0, store.lastHeardFrom(setOf("bob")))
        assertEquals(t0 + 5 * day, store.lastHeardFrom(setOf("bob", "carol")))
        // old notes go with the old receipts; the newest stays, like the newest receipt of every contact
        for (d in 10..12) OwnPresence.note(db, t0 + d * day)
        db.inbox().notePresence(ReceiptRow("${OwnPresence.AUTHOR}|x", "", OwnPresence.AUTHOR, t0 + 400 * day))
        DbMaintenance.run(db, t0 + 400 * day)
        assertEquals(listOf(t0 + 400 * day), db.identity().receiptsAfter("", 1000).filter { it.author == OwnPresence.AUTHOR }.map { it.appliedAtMs })
    }
}
