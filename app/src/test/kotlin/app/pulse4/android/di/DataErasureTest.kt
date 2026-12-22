package app.pulse4.android.di

import app.pulse4.android.data.DbMaintenance
import app.pulse4.android.ui.hrMaxUserBpm
import app.pulse4.android.ui.setHrMaxUserBpm
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * „Smazat všechna moje data“: než se smažou místní data, musí příjemci dostat žádost o odebrání toho, co mají,
 * a uživatel musí vidět, kolik žádostí ještě neodešlo.
 */
class DataErasureTest {
    private val phones = SharePhones()

    @AfterTest
    fun tearDown() = phones.close()

    private fun erasureOf(phone: SharePhone) =
        DataErasure(phone.share, phone.outbox, phone.settings::getRaw, phone.settings::put) { phone.self }

    private fun SharePhone.shareWeightWith(recipient: String, groupId: String? = null, id: String = "g-$recipient") =
        assertTrue(
            share.saveGrantWithPolicy(
                ShareGrant(id, self, setOf(recipient), setOf(Field.WEIGHT), scope = TimeScope.from(today.minusDays(30)), groupId = groupId, createdAtMs = 1),
            ).isSuccess,
        )

    @Test
    fun `erasing revokes every share, leaves circles and asks recipients to remove what they have`() {
        val alice = phones.phone("alice", "bob", "carol")
        val bob = phones.phone("bob", "alice")
        val circle = Group("c1", "Rodina", "bob", "bob", setOf("alice", "bob", "carol"), 1L)
        alice.share.saveGroup(circle)
        alice.putWeights(alice.weight("w1", alice.today.minusDays(1), 80.0), alice.weight("w2", alice.today.minusDays(2), 81.0))
        alice.shareWeightWith("bob")
        alice.shareWeightWith("carol", groupId = "c1")
        var now = System.currentTimeMillis()
        alice.share.planAndEnqueue(now)
        exchange(alice, bob, now)
        alice.ackAllTo("carol", now)
        assertEquals(2, bob.receivedFrom("alice").size, "precondition: bob holds two days")
        val erasure = erasureOf(alice)
        assertNull(erasure.progress(), "nothing has started")
        assertEquals(ErasurePreview(ownGrants = 2, circlesToLeave = 1, circlesToHandOver = 0), erasure.preview())

        now += 60_000
        assertEquals(emptyList(), erasure.begin(now))

        assertTrue(alice.share.grants().none { it.active && it.ownerId == "alice" }, "a share stayed active")
        assertTrue("alice" !in alice.share.groups().getValue("c1").members, "alice is still a circle member")
        val started = assertNotNull(erasure.progress())
        val removalsToBob = alice.openTo("bob").count { it.kind == Kinds.PROJECTION_REMOVE }
        assertEquals(2, removalsToBob, "bob is asked to remove both days")
        assertTrue(started.total >= 4 && started.waitingOnPhone == started.total, "progress does not count the requests: $started")
        assertTrue(!started.everythingLeftPhone)

        // Bob je dosažitelný: žádosti zpracuje a potvrdí. Carol je uložená na uzlu.
        exchange(alice, bob, now)
        alice.storeDueOnNode("carol", now)

        val done = assertNotNull(erasure.progress())
        assertTrue(bob.receivedFrom("alice").isEmpty(), "bob still holds alice's data: ${bob.receivedFrom("alice")}")
        assertEquals(0, done.waitingOnPhone)
        assertTrue(done.everythingLeftPhone, "everything left the phone, the local wipe may follow")
        assertTrue(done.onTheWay > 0, "carol's requests wait on the node")
        assertEquals(started.total, done.total)
        assertEquals(done.total - done.onTheWay, done.confirmed)
    }

    @Test
    fun `a circle whose only admin erases their data goes on with another member as its admin`() {
        val alice = phones.phone("alice", "bob")
        alice.share.saveGroup(Group("c1", "Rodina", "alice", "alice", setOf("alice", "bob"), 1L))
        val erasure = erasureOf(alice)
        assertEquals(ErasurePreview(ownGrants = 0, circlesToLeave = 0, circlesToHandOver = 1), erasure.preview())

        assertEquals(emptyList(), erasure.begin(System.currentTimeMillis()))

        // review B-13: the circle is handed to bob instead of being dissolved for everybody
        val left = alice.share.groups().getValue("c1")
        assertFalse(left.dissolved)
        assertEquals(setOf("bob"), left.members)
        assertEquals(setOf("bob"), left.effectiveAdmins)
        assertTrue(alice.openTo("bob").any { it.kind == Kinds.MEMBERSHIP_UPDATE }, "bob is not told")
        // Opakované spuštění nic nepokazí a počet žádostí nezmenší.
        val total = assertNotNull(erasure.progress()).total
        assertEquals(emptyList(), erasure.begin(System.currentTimeMillis()))
        assertEquals(total, assertNotNull(erasure.progress()).total)
    }

    @Test
    fun `wiping a minor's health data keeps contacts, links, consent state and settings`() {
        val alice = phones.phone("alice", "parent")
        alice.putWeights(alice.weight("w1", alice.today.minusDays(1), 50.0))
        val start = alice.today.minusDays(1).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
        alice.putActivity("a1", start)
        alice.shareWeightWith("parent")
        alice.share.planAndEnqueue(System.currentTimeMillis())
        alice.settings.put("ageProfile.v2", "kept")
        val erasure = erasureOf(alice)
        erasure.begin(System.currentTimeMillis())

        assertEquals(emptyList(), DataErasure.wipeHealthData(alice.db, dataDirs = emptyList()))
        erasure.forget()

        assertTrue(alice.db.observations().forRange("2000-01-01", "2100-01-01").isEmpty())
        assertNull(alice.db.activities().get("a1"))
        assertTrue(alice.db.outbox().all().isEmpty() && alice.db.inbox().allSentNow().isEmpty())
        assertEquals(listOf("parent"), alice.db.contacts().allNow().map { it.identity })
        assertEquals("kept", alice.settings.getRaw("ageProfile.v2"))
        assertEquals(1, alice.share.grants().size, "the revoked grant stays as a record")
        assertNull(erasure.progress())
        // Plánovač po smazání běží dál bez chyby a nic neposílá.
        assertEquals(0, alice.share.planAndEnqueue(System.currentTimeMillis() + 60_000))
    }

    /**
     * Sloučení s main (audit 2026-12, kolo 8): evidence odebraných sdílených objektů se nikdy nemaže, protože záznamy
     * přijetí vyprší a starou zprávu doručenou znovu pak zastaví už jen verze odebrání. Smazání dat nezletilého ji
     * proto nesmí odnést s sebou.
     */
    @Test
    fun `wiping a minor's health data keeps the record of what senders withdrew, so an old message cannot bring it back`() {
        val parent = phones.phone("parent", "alice")
        val alice = phones.phone("alice", "parent")
        parent.putWeights(parent.weight("w1", parent.today.minusDays(1), 80.0))
        parent.shareWeightWith("alice")
        var now = System.currentTimeMillis()
        parent.share.planAndEnqueue(now)
        // Zpráva s daty tak, jak ji viděla síť; kdokoli po cestě ji může později doručit znovu.
        val oldUpsert = parent.outbox.due(now, recipient = "alice").single { it.kind == Kinds.PROJECTION_UPSERT }.wire
        exchange(parent, alice, now)
        assertEquals(1, alice.receivedFrom("parent").size, "precondition: alice holds the day")
        now += 60_000
        parent.share.revoke("g-alice", now)
        parent.share.planAndEnqueue(now)
        exchange(parent, alice, now)
        assertTrue(alice.receivedFrom("parent").isEmpty(), "precondition: the withdrawal removed the day")

        assertEquals(emptyList(), DataErasure.wipeHealthData(alice.db, dataDirs = emptyList()))
        // Za půl roku záznamy přijetí vyprší (zůstává jen poslední od každého kontaktu).
        now += DbMaintenance.RECEIPT_RETENTION_MS + 24L * 3600 * 1000
        DbMaintenance.run(alice.db, now)

        val outcome = alice.receiver.receive("parent", oldUpsert, now)

        assertTrue(outcome is Outcome.Stale, "the old message was not refused as stale: $outcome")
        assertTrue(alice.receivedFrom("parent").isEmpty(), "withdrawn data came back: ${alice.receivedFrom("parent")}")
    }

    @Test
    fun `wiping a minor's health data also removes copies kept outside the database and decisions about weighings`() {
        val alice = phones.phone("alice", "parent")
        alice.settings.confirmedWeighings = listOf("wg-1", "wg-2")
        alice.settings.setHrMaxUserBpm(186)
        alice.settings.displayName = "Alice"
        val root = java.nio.file.Files.createTempDirectory("pulse4-erasure-").toFile()
        try {
            val noBackup = File(root, "no_backup")
            val cache = File(root, "cache")
            // Kde aplikace drží zdravotní data mimo databázi: import aktivit, hodinky, připravená záloha, diagnostika.
            val copies = listOf(
                File(noBackup, "fit/abc.fit.enc"), File(noBackup, "garmin-ble/fit/def.fit.enc"), File(noBackup, "garmin-ble/logs/garmin-1.gfdilog.enc"),
                File(cache, "backup/pending-1.p4bk"), File(cache, "backup/restore-2.tmp"), File(cache, "diagnostics/pulse4-diagnostics.zip"),
            )
            // Co zůstat musí: klíče, evidence souborů už stažených z hodinek, identita sítě.
            val kept = listOf(File(noBackup, "db.key"), File(noBackup, "garmin-ble/synced.txt"), File(root, "files/reticulum/identity"))
            (copies + kept).forEach { it.parentFile.mkdirs(); it.writeText("x") }

            assertEquals(emptyList(), DataErasure.wipeHealthData(alice.db, DataErasure.healthDataDirs(noBackup, cache)))
            alice.settings.reloadFromDb()

            assertEquals(emptyList(), copies.filter { it.exists() }, "kopie zdravotních dat mimo databázi")
            assertEquals(kept, kept.filter { it.exists() })
            assertEquals(emptyList(), alice.settings.confirmedWeighings, "rozhodnutí „Moje“ patří k měřením stejně jako vyloučení")
            assertNull(alice.settings.hrMaxUserBpm(), "the personal maximum heart rate is a health value and goes with the data")
            assertEquals("Alice", alice.settings.displayName)
        } finally {
            root.deleteRecursively()
        }
    }
}
