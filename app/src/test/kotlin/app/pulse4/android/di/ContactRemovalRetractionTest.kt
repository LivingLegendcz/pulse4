package app.pulse4.android.di

import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.TransportResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Odebraný kontakt přichází o vše, co od nás dostal, ať to dostal jakýmkoli sdílením. Sdílení jen pro něj to řeší
 * odvoláním; sdílení s více lidmi se při odebrání kontaktu jen zúží a kruh, který nespravujeme, se nemění vůbec. Odebrání
 * proto vychází z evidence odeslaného: cokoli u něj podle ní může být, o to jeho aplikaci požádáme, dokud mu ještě jde
 * něco poslat. Testy běží přes skutečnou ShareService, frontu, příjem a Room.
 */
class ContactRemovalRetractionTest {
    private val phones = SharePhones()
    private val now = System.currentTimeMillis()

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.grant(id: String, vararg recipients: String, fields: Set<Field> = setOf(Field.WEIGHT), groupId: String? = null) =
        ShareGrant(id, self, recipients.toSet(), fields, scope = TimeScope.from(today.minusDays(30)), groupId = groupId, createdAtMs = 1)

    private fun SharePhone.removalsTo(recipient: String) = openTo(recipient).filter { it.kind == Kinds.PROJECTION_REMOVE }

    @Test
    fun `deleting a contact takes back the days it received through a share with more people`() {
        val alice = phones.phone("alice", "bob", "carol")
        val bob = phones.phone("bob", "alice")
        val carol = phones.phone("carol", "alice")
        val days = (1L..3L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 61.0 + i) }.toTypedArray())
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol")).isSuccess)
        assertEquals(6, alice.share.planAndEnqueue(now))
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertTrue(exchange(alice, carol, now).all { it is Outcome.Applied })
        assertEquals(days.map { it.toString() }.sorted(), bob.receivedFrom("alice"))

        val summary = alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        // Sdílení se jen zúžilo, nikdo ho neodvolal: odebrání musí přijít z evidence odeslaného.
        assertEquals(0, summary.revokedGrants)
        assertEquals(1, summary.narrowedGrants)
        assertEquals(days.map { it.toString() }.sorted(), alice.removalsTo("bob").map { it.objectId }.sorted())
        assertTrue(alice.droppedKeys.isEmpty(), "without the key the removal requests cannot be encrypted")
        assertTrue(PendingContactRemovals.contains(alice.settings.getRaw(PendingContactRemovals.KEY), "bob"))
        assertTrue(alice.openTo("carol").isEmpty(), "Carol keeps the share")

        assertTrue(exchange(alice, bob, now + 2_000).all { it is Outcome.Applied })
        assertTrue(bob.receivedFrom("alice").isEmpty(), "Bob's app still holds the days of a contact who removed him")
        assertEquals(days.map { it.toString() }.sorted(), carol.receivedFrom("alice"))
        assertEquals(0, alice.share.planAndEnqueue(now + 3_000), "the removals are confirmed and nothing else is created")
        assertEquals(listOf("bob"), alice.droppedKeys, "everything was confirmed, the key is no longer needed")
        assertEquals("", alice.db.inbox().sent("bob", "daily/${days.first()}")?.contentHash, "the ledger records a confirmed removal")
    }

    /**
     * Den kryjí dvě sdílení: jedno jen pro Boba (odvolá se) a jedno i pro Carol (zúží se). Odvolání samo o odebrání
     * požádá jen tehdy, když den v té chvíli nekryje jiné sdílení, takže záleží na pořadí, v jakém se sdílení projdou.
     * [ownFirst] řídí pořadí uložení i pořadí podle ID.
     */
    private fun dayCoveredTwice(ownFirst: Boolean) {
        val alice = phones.phone("alice", "bob", "carol")
        val bob = phones.phone("bob", "alice")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        val own = alice.grant(if (ownFirst) "g1" else "g2", "bob")
        val wider = alice.grant(if (ownFirst) "g2" else "g1", "bob", "carol")
        for (grant in if (ownFirst) listOf(own, wider) else listOf(wider, own)) assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        alice.share.planAndEnqueue(now)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(listOf(day.toString()), bob.receivedFrom("alice"))

        val summary = alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        assertEquals(1 to 1, summary.revokedGrants to summary.narrowedGrants)
        assertEquals(listOf(day.toString()), alice.removalsTo("bob").map { it.objectId }, "one removal for the day, whichever share went first")
        assertTrue(exchange(alice, bob, now + 2_000).all { it is Outcome.Applied })
        assertTrue(bob.receivedFrom("alice").isEmpty(), "Bob's app still holds the day")
        assertEquals(0, alice.share.planAndEnqueue(now + 3_000))
    }

    @Test
    fun `a day covered by a share of its own and a share with others is taken back when the own share is handled first`() =
        dayCoveredTwice(ownFirst = true)

    @Test
    fun `a day covered by a share of its own and a share with others is taken back when the wider share is handled first`() =
        dayCoveredTwice(ownFirst = false)

    @Test
    fun `activities with routes received through a share with more people are taken back too`() {
        val alice = phones.phone("alice", "bob", "carol")
        val bob = phones.phone("bob", "alice")
        val day = alice.today.minusDays(1)
        val start = day.atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
        val track = (0 until 50).map { TrackPoint(start + it * 1000L, 50.0 + it * 1e-4, 14.4 + it * 1e-4, heartRate = 140) }
        val act = alice.putActivity("garmin-1", start, track)
        val fields = setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol", fields = fields)).isSuccess)
        alice.share.planAndEnqueue(now)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertTrue(act.id in bob.receivedFrom("alice"), "Bob received the activity: ${bob.receivedFrom("alice")}")

        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        assertTrue(alice.removalsTo("bob").any { it.objectType == "activity" && it.objectId == act.id }, "the activity and its GPS route stay with Bob")
        assertTrue(exchange(alice, bob, now + 2_000).all { it is Outcome.Applied })
        assertTrue(bob.receivedFrom("alice").isEmpty(), "Bob's app still holds: ${bob.receivedFrom("alice")}")
    }

    @Test
    fun `a member of somebody else's circle loses what it received through the circle when it is deleted as a contact`() {
        val alice = phones.phone("alice", "bob", "carol")
        val bob = phones.phone("bob", "alice")
        // Kruh spravuje Carol: Alice z něj Boba odebrat nemůže, takže se sdílení pro kruh vůbec nezmění.
        val group = Group("grp", "Oddíl", "carol", "carol", setOf("alice", "bob", "carol"), 1)
        alice.share.saveGroup(group)
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol", groupId = "grp")).isSuccess)
        alice.share.planAndEnqueue(now)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(listOf(day.toString()), bob.receivedFrom("alice"))

        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        assertEquals(listOf(day.toString()), alice.removalsTo("bob").map { it.objectId })
        assertTrue(exchange(alice, bob, now + 2_000).all { it is Outcome.Applied })
        assertTrue(bob.receivedFrom("alice").isEmpty(), "Bob's app still holds the day")
        assertEquals(0, alice.share.planAndEnqueue(now + 3_000), "nothing is sent to a member who is no longer a contact")
    }

    @Test
    fun `a long shared history is taken back completely and each request continues the version the contact has`() {
        val alice = phones.phone("alice", "bob", "carol")
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol")).isSuccess)
        // Evidence za dlouhé období zapsaná přímo (plánovač by ji po dávkách skládal dlouho): víc dní, než kolik žádostí
        // jde do jedné transakce, a k nim den, který kontakt nikdy nedostal, a den, který mu už byl odebrán.
        val days = (1L..450L).map { alice.today.minusDays(it).toString() }
        val hash = "a".repeat(64)
        for (day in days) for (who in listOf("bob", "carol")) alice.db.inbox().putSent(SentRow(who, "daily/$day", 3, hash))
        alice.db.inbox().putSent(SentRow("bob", "daily/2020-01-01", 0, SentMarkers.deferred("")))
        alice.db.inbox().putSent(SentRow("bob", "daily/2020-01-02", 5, SentMarkers.REMOVED))

        alice.share.deleteContact("bob", now).getOrThrow()

        val removals = alice.removalsTo("bob")
        assertEquals(days.sorted(), removals.map { it.objectId }.sorted())
        assertTrue(removals.all { it.objectVersion == 4L }, "a removal with a lower version would be thrown away by the contact's app")
        assertEquals(SentMarkers.pending(SentMarkers.REMOVED), alice.db.inbox().sent("bob", "daily/${days.last()}")?.contentHash)
        assertTrue(alice.openTo("carol").isEmpty(), "Carol's copies are not touched")
    }

    /**
     * Odebírání běží v transakci a žádosti řadí do fronty. Mezitím může jiné vlákno hlásit výsledek odeslání jiné zprávy:
     * vezme zámek fronty a pod ním čeká na zápis do databáze, tedy na konec naší transakce. Kdyby odebírání o zámek
     * fronty žádalo uprostřed transakce znovu (pro každou žádost zvlášť), obě vlákna by na sebe čekala napořád.
     */
    @Test
    fun `taking back shared data does not ask for the queue lock again in the middle of its transaction`() {
        val alice = phones.phone("alice", "bob", "carol")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol")).isSuccess)
        assertEquals(2, alice.share.planAndEnqueue(now))
        val toCarol = alice.openTo("carol").single()
        val hash = "a".repeat(64)
        for (back in 2L..6L) alice.db.inbox().putSent(SentRow("bob", "daily/${alice.today.minusDays(back)}", 3, hash))

        // Tatáž databáze a fronta; zápis do evidence odeslaného navíc pustí druhé vlákno ve chvíli, kdy transakce
        // odebírání běží a zámek fronty je volný.
        val ledger = RoomSentLedger(alice.db)
        val released = AtomicBoolean(false)
        val reported = CountDownLatch(1)
        var reporter: Thread? = null
        val share = ShareService(
            data = RoomPulseDataAccess(alice.db),
            settings = RealShareSettingsAccess(alice.settings),
            outbox = alice.outbox,
            sentLedger = ledger,
            recordSent = { r, k, v, h ->
                ledger.record(r, k, v, h)
                if (r == "bob" && released.compareAndSet(false, true)) {
                    reporter = thread(isDaemon = true) {
                        alice.outbox.onTransportResult(toCarol.eventId, TransportResult.Failed("offline"), now + 1_000)
                        reported.countDown()
                    }
                    // Zápis výsledku skončit nemůže, dokud běží naše transakce; čekání jen dá druhému vláknu čas zámek vzít.
                    reported.await(300, TimeUnit.MILLISECONDS)
                }
            },
            selfIdProvider = { "alice" },
            signDetached = { ByteArray(64) { 1 } },
        )

        val deletion = thread(isDaemon = true) { share.deleteContact("bob", now + 1_000) }
        deletion.join(10_000)

        assertFalse(deletion.isAlive, "the deletion and the transport result wait for each other")
        assertTrue(released.get(), "the test did not reach the ledger write")
        assertTrue(reported.await(10, TimeUnit.SECONDS), "the transport result never got to the database")
        assertEquals(6, alice.removalsTo("bob").size)
        assertEquals("offline", alice.db.outbox().find(toCarol.eventId)?.lastError, "the transport result was lost")
    }

    @Test
    fun `deleting the same contact a second time keeps the key the waiting removal requests need`() {
        val alice = phones.phone("alice", "bob", "carol")
        val bob = phones.phone("bob", "alice")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol")).isSuccess)
        alice.share.planAndEnqueue(now)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })

        alice.share.deleteContact("bob", now + 1_000).getOrThrow()
        // Druhé klepnutí na „Odebrat“, než dialog zmizí: kontakt už mezi kontakty není, úklid po něm ale teprve běží.
        val second = alice.share.deleteContact("bob", now + 1_001)

        assertTrue(second.isSuccess, "the contact is gone, which is what was asked for")
        assertTrue(alice.droppedKeys.isEmpty(), "the second call threw the key away: the removal request can never be encrypted")
        assertTrue(PendingContactRemovals.contains(alice.settings.getRaw(PendingContactRemovals.KEY), "bob"))
        assertEquals(listOf(day.toString()), alice.removalsTo("bob").map { it.objectId })
        assertTrue(exchange(alice, bob, now + 2_000).all { it is Outcome.Applied })
        assertTrue(bob.receivedFrom("alice").isEmpty(), "Bob's app still holds the day")
        assertEquals(0, alice.share.planAndEnqueue(now + 3_000))
        assertEquals(listOf("bob"), alice.droppedKeys, "the key goes once everything is confirmed")
    }

    @Test
    fun `a day still waiting in the queue for the deleted contact never leaves the phone`() {
        val alice = phones.phone("alice", "bob", "carol")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g1", "bob", "carol")).isSuccess)
        assertEquals(2, alice.share.planAndEnqueue(now))

        alice.share.deleteContact("bob", now + 1_000).getOrThrow()

        // Zpráva ve frontě mohla při dřívějším pokusu telefon opustit, takže po ní jde i žádost o odebrání; den sám už ne.
        assertTrue(alice.openTo("bob").none { it.kind == Kinds.PROJECTION_UPSERT }, "the day must not leave for a deleted contact")
        assertEquals(listOf(day.toString()), alice.removalsTo("bob").map { it.objectId })
        assertEquals(0, alice.share.planAndEnqueue(now + 2_000))
        assertTrue(alice.openTo("bob").none { it.kind == Kinds.PROJECTION_UPSERT })
        assertEquals(1, alice.openTo("carol").count { it.kind == Kinds.PROJECTION_UPSERT }, "Carol's copy is not touched")
    }
}
