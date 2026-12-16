package app.pulse4.android.di

import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Příjemce, který si nic nevyzvedává (odinstalovaná aplikace, ztracený telefon, odebral si nás): telefon mu nesmí
 * donekonečna nahrávat stejné zprávy ani pro něj stále vytvářet nové. Transport je simulovaný tak, jak ho řídí
 * pump: každá splatná položka se odešle a propagation uzel potvrdí uložení.
 */
class RecipientLivenessTest {
    private val phones = SharePhones()
    private val hourMs = 3_600_000L
    private val dayMs = 24 * hourMs

    @AfterTest
    fun tearDown() = phones.close()

    private fun SharePhone.weightGrant(recipient: String, fromDaysAgo: Long) = ShareGrant(
        "g1", self, setOf(recipient), setOf(Field.WEIGHT), scope = TimeScope.from(today.minusDays(fromDaysAgo)), createdAtMs = 1,
    )

    @Test
    fun `uploads for a recipient that never fetches stay bounded`() {
        val alice = phones.phone("alice", "bob")
        val days = (1L..60L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 60.0 + i % 5) }.toTypedArray())
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob", 61)).isSuccess)

        val start = System.currentTimeMillis()
        var uploads = 0
        var generated = 0
        val simulatedDays = 30
        for (tick in 0 until simulatedDays * 24) {
            val now = start + tick * hourMs
            generated += alice.share.planAndEnqueue(now)
            uploads += alice.storeDueOnNode("bob", now)
        }

        assertTrue(
            uploads <= days.size * 2,
            "Bob never acknowledged anything in $simulatedDays days, yet ${days.size} shared days were uploaded $uploads times " +
                "($generated messages generated)",
        )
        assertTrue(uploads >= days.size, "every shared day is offered to the node at least once")
    }

    @Test
    fun `older versions of a day are retired once a newer version of that day has been sent`() {
        val alice = phones.phone("alice", "bob")
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob", 5)).isSuccess)
        val start = System.currentTimeMillis()
        val versionsOfToday = 12
        var uploads = 0
        var openAfterDayOne = -1
        // První den import každou hodinu změní dnešní hodnotu (dvanáctkrát), Bobův telefon je vypnutý. Pak 13 klidných dní.
        for (tick in 0 until 14 * 24) {
            val now = start + tick * hourMs
            if (tick < versionsOfToday) alice.putWeights(alice.weight("today", alice.today, 60.0 + tick * 0.1))
            alice.share.planAndEnqueue(now)
            uploads += alice.storeDueOnNode("bob", now)
            if (tick == versionsOfToday) openAfterDayOne = alice.openTo("bob").count { it.objectId == alice.today.toString() }
        }

        assertEquals(1, openAfterDayOne, "one open message per version of the single object daily/${alice.today}")
        assertEquals(versionsOfToday, uploads, "a version stored on the node is not uploaded again")
    }

    @Test
    fun `after two weeks of silence nothing new is created and the user is asked what to do`() {
        val alice = phones.phone("alice", "bob")
        val days = (1L..3L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 60.0 + i) }.toTypedArray())
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob", 30)).isSuccess)
        val start = System.currentTimeMillis()
        assertTrue(alice.share.silentRecipients(start).isEmpty())

        var uploads = 0
        for (d in 0..20) {
            val now = start + d * dayMs
            // Každý den přibude nové měření.
            alice.putWeights(alice.weight("new-$d", alice.today, 61.0 + d * 0.1))
            alice.share.planAndEnqueue(now)
            uploads += alice.storeDueOnNode("bob", now)
            if (d == 10) assertTrue(alice.share.silentRecipients(now).isEmpty(), "ten days of silence are not yet a reason to ask")
        }
        val end = start + 20 * dayMs

        val silent = alice.share.silentRecipients(end).single()
        assertEquals("bob", silent.identity)
        assertTrue(alice.openTo("bob").size <= 1, "for a silent recipient at most one message is kept open: ${alice.openTo("bob").size}")
        val uploadsBeforeRetry = uploads

        // „Čekat dál“: příjemce zůstává pozastavený a aplikace se nějakou dobu znovu neptá.
        alice.share.keepWaitingFor("bob", end)
        assertTrue(alice.share.silentRecipients(end + dayMs).isEmpty())
        assertTrue(alice.share.silentRecipients(end + 31 * dayMs).isNotEmpty(), "after a month the question comes back")
        assertEquals(0, alice.share.planAndEnqueue(end + hourMs), "waiting does not create anything")

        // „Zkusit znovu“: vše, co příjemci chybí, se vytvoří a odešle.
        alice.share.retrySilentRecipient("bob", end + 2 * hourMs)
        val created = alice.share.planAndEnqueue(end + 3 * hourMs)
        assertTrue(created >= 2, "retry created only $created messages")
        uploads += alice.storeDueOnNode("bob", end + 3 * hourMs)
        assertTrue(uploads > uploadsBeforeRetry)
        assertTrue(alice.share.silentRecipients(end + 3 * hourMs).isEmpty())
    }

    @Test
    fun `a silent recipient that answers again gets everything it missed`() {
        val alice = phones.phone("alice", "bob")
        val bob = phones.phone("bob", "alice")
        val first = alice.today.minusDays(1)
        alice.putWeights(alice.weight("w0", first, 60.0))
        assertTrue(alice.share.saveGrantWithPolicy(alice.weightGrant("bob", 30)).isSuccess)
        val start = System.currentTimeMillis()
        for (d in 0..16) {
            val now = start + d * dayMs
            // Dva starší dny přibudou (dodatečný import) až v době, kdy už se Bob dva týdny neozval.
            if (d >= 15) alice.putWeights(alice.weight("late-$d", alice.today.minusDays(d - 13L), 61.0 + d))
            alice.share.planAndEnqueue(now)
            alice.storeDueOnNode("bob", now)
        }
        val back = start + 17 * dayMs
        assertEquals("bob", alice.share.silentRecipients(back).single().identity)

        // Bob se vrátí: vyzvedne si, co na něj čeká, a jeho aplikace odpoví.
        val waiting = alice.openTo("bob").filter { it.kind == Kinds.PROJECTION_UPSERT }
        assertTrue(waiting.isNotEmpty())
        for (row in waiting) {
            val outcome = bob.receiver.receive("alice", row.wire, back)
            assertTrue(outcome is Outcome.Applied, "Bob's app refused ${row.objectId}: $outcome")
            outcome.ack?.let { alice.receiver.receive("bob", app.pulse4.sync.Wire.encode(it), back) }
        }
        alice.share.planAndEnqueue(back + hourMs)
        exchange(alice, bob, back + hourMs)

        assertTrue(alice.share.silentRecipients(back + 2 * hourMs).isEmpty())
        assertEquals(
            (1L..3L).map { alice.today.minusDays(it).toString() }.sorted(), bob.receivedFrom("alice"),
            "the days that changed while Bob was away did not all arrive",
        )
    }
}
