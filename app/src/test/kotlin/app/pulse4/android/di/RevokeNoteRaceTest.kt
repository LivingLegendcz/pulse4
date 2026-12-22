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
 * Poznámka „toto sdílení skončilo, dokonči jeho zrušení“ (`consent.pendingRevokes`) vzniká uvnitř transakce příjmu,
 * která nesmí vzít zámek plánování: sdílení se tam jen vypne a to těžké (zrušit, co čeká ve frontě, a požádat příjemce
 * o odebrání toho, co už mají) udělá úklid po transakci. Úklid si poznámky na začátku přečetl a na konci zapsal, co
 * z nich zbylo. Poznámku, kterou mezitím zapsala jiná transakce příjmu, tím smazal: příjemce o odebrání nikdo
 * nepožádal a data zrušeného sdílení mu zůstala do příštího běhu plánování.
 */
class RevokeNoteRaceTest {
    private val phones = SharePhones()
    private val now = System.currentTimeMillis()

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.grant(id: String, vararg recipients: String, groupId: String? = null) =
        ShareGrant(id, self, recipients.toSet(), setOf(Field.WEIGHT), scope = TimeScope.from(today.minusDays(30)), groupId = groupId, createdAtMs = 1)

    @Test
    fun `a revocation noted by a receive transaction while another one is being completed is not forgotten`() {
        val alice = phones.phone("alice", "carol", "dave")
        val day = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w1", day, 61.0))
        // Two circles somebody else administers. Dave gets Alice's day through the first one and directly, Carol
        // through the second one; both hold it.
        val runners = Group("grp-run", "Běžci", "erin", "erin", setOf("alice", "dave", "erin"), 1)
        val club = Group("grp-club", "Oddíl", "erin", "erin", setOf("alice", "carol", "erin"), 1)
        alice.share.saveGroup(runners)
        alice.share.saveGroup(club)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g-run", "dave", groupId = "grp-run")).isSuccess)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g-direct", "dave")).isSuccess)
        assertTrue(alice.share.saveGrantWithPolicy(alice.grant("g-club", "carol", groupId = "grp-club")).isSuccess)
        assertEquals(2, alice.share.planAndEnqueue(now))
        alice.ackAllTo("dave", now)
        alice.ackAllTo("carol", now)

        // The same database and queue. The hook runs in the middle of the first revocation (the clean-up has read its
        // notes and has not written them back yet): to know whether Dave keeps the day through the direct sharing, it
        // asks for the owner's view of that day. There a receive transaction on another thread learns that the second
        // circle was dissolved, as an update from its admin does: without the plan lock.
        val ledger = RoomSentLedger(alice.db)
        val data = RoomPulseDataAccess(alice.db)
        val armed = AtomicBoolean(false)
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
            ownerBodyView = { observations, _, _ ->
                if (armed.get() && interleaved.compareAndSet(false, true)) {
                    val receive = thread(isDaemon = true) {
                        data.inTransaction {
                            share.pruneAfterReceivedGroupChange(club, club.copy(dissolved = true, version = 2), now + 1_000)
                        }
                    }
                    receive.join(10_000)
                    receiveFinished = !receive.isAlive
                }
                observations
            },
        )

        // The first circle is dissolved: its sharing is switched off inside the receive transaction and noted.
        data.inTransaction { share.pruneAfterReceivedGroupChange(runners, runners.copy(dissolved = true, version = 2), now + 500) }
        assertFalse(share.grants().single { it.id == "g-run" }.active)
        armed.set(true)
        assertEquals(1, share.drainPendingRevokes(now + 1_000))
        assertTrue(interleaved.get(), "the test did not reach the middle of the revocation")
        assertTrue(receiveFinished, "the receive transaction waited for the clean-up (it must not need the plan lock)")
        assertFalse(share.grants().single { it.id == "g-club" }.active, "the second sharing is switched off at once")
        assertTrue(alice.openTo("dave").none { it.kind == Kinds.PROJECTION_REMOVE }, "Dave keeps the day through the direct sharing")
        assertTrue(alice.openTo("carol").none { it.kind == Kinds.PROJECTION_REMOVE }, "the first clean-up knew nothing about the second circle")

        // What the app does right after a receive transaction; no planning run in between.
        share.drainPendingRevokes(now + 2_000)

        val removal = alice.openTo("carol").singleOrNull { it.kind == Kinds.PROJECTION_REMOVE }
        assertTrue(removal != null, "the note about the second revoked sharing was lost: Carol keeps the day until the next planning run")
        assertEquals(day.toString(), removal.objectId)
        assertEquals("{}", alice.settings.getRaw("consent.pendingRevokes"), "a note stays behind after its revocation was completed")
    }
}
