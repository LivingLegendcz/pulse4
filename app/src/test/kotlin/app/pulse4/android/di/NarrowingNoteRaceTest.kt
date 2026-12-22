package app.pulse4.android.di

import app.pulse4.android.data.RoomSentLedger
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Poznámka „toto sdílení se zúžilo, ukliď po něm“ (audit 2026-12, kolo 7) se zapisuje do nastavení ze dvou míst:
 * pod zámkem plánování (změna na tomto telefonu) a uvnitř transakce příjmu, která ten zámek vzít nesmí (správce kruhu
 * vyřadil člena, zástupce schválil užší sdílení). Úklid si seznam poznámek na začátku přečetl a na konci zapsal, co
 * z něj zbylo; poznámku, kterou mezitím zapsala transakce příjmu, tím smazal a úklid po tom zúžení se už nespustil.
 */
class NarrowingNoteRaceTest {
    private val phones = SharePhones()
    private val now = System.currentTimeMillis()

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.grant(id: String, vararg recipients: String, groupId: String? = null) =
        ShareGrant(id, self, recipients.toSet(), setOf(Field.WEIGHT), scope = TimeScope.from(today.minusDays(30)), groupId = groupId, createdAtMs = 1)

    @Test
    fun `a narrowing noted by a receive transaction while another clean-up runs is not forgotten`() {
        val alice = phones.phone("alice", "bob", "carol", "dave")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        // A circle somebody else administers; Carol gets Alice's day through it and holds it.
        val circle = Group("grp", "Oddíl", "erin", "erin", setOf("alice", "carol", "erin"), 1)
        alice.share.saveGroup(circle)
        val direct = alice.grant("g-direct", "bob", "dave")
        assertTrue(alice.share.saveGrantWithPolicy(direct).isSuccess)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g-circle", "carol", groupId = "grp")).isSuccess)
        assertEquals(3, alice.share.planAndEnqueue(now))
        alice.ackAllTo("carol", now)

        // The same database and queue. The hook runs in the middle of the clean-up of the first narrowing (it has read
        // its notes and has not written them back yet) and lets a receive transaction on another thread drop Carol
        // from the circle, as an update from the circle's admin does: without the plan lock.
        val ledger = RoomSentLedger(alice.db)
        val data = RoomPulseDataAccess(alice.db)
        val interleaved = AtomicBoolean(false)
        var receiveFinished = false
        lateinit var share: ShareService
        share = ShareService(
            data = data,
            settings = RealShareSettingsAccess(alice.settings),
            outbox = alice.outbox,
            sentLedger = ledger,
            recordSent = { r, k, v, h -> ledger.record(r, k, v, h) },
            selfIdProvider = { "alice" },
            signDetached = { ByteArray(64) { 1 } },
            onCancelDepositCache = { _, recipient ->
                if (recipient == "dave" && interleaved.compareAndSet(false, true)) {
                    val receive = thread(isDaemon = true) {
                        data.inTransaction {
                            share.pruneAfterReceivedGroupChange(circle, circle.copy(members = circle.members - "carol", version = 2), now + 1_000)
                        }
                    }
                    receive.join(10_000)
                    receiveFinished = !receive.isAlive
                }
            },
        )

        // Dave leaves the direct sharing: its clean-up cancels the day that waits for him, which is where the hook fires.
        assertTrue(share.saveGrantWithPolicy(direct.copy(recipients = setOf("bob"))).isSuccess)
        assertTrue(interleaved.get(), "the test did not reach the middle of the clean-up")
        assertTrue(receiveFinished, "the receive transaction waited for the clean-up (it must not need the plan lock)")
        assertFalse("carol" in share.grants().single { it.id == "g-circle" }.recipients)
        assertTrue(alice.openTo("carol").none { it.kind == Kinds.PROJECTION_REMOVE }, "the first clean-up knew nothing about the circle")

        // What the app does right after a receive transaction; no planning run in between.
        share.drainPendingRevokes(now + 2_000)

        val removal = alice.openTo("carol").singleOrNull { it.kind == Kinds.PROJECTION_REMOVE }
        assertTrue(removal != null, "the note about the narrowed circle sharing was lost: Carol keeps the day until the next planning run")
        assertEquals(day.toString(), removal.objectId)
        assertEquals("[]", alice.settings.getRaw("consent.pendingNarrowings"), "a note stays behind after its clean-up")
    }
}
