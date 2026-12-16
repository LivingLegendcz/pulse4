package app.pulse4.android.di

import app.pulse4.android.data.ActivityDao
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.ObservationDao
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.TrackRow
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cena jednoho běhu plánovače sdílení. Běží při každém tiku služby na pozadí, takže nesmí pokaždé číst a skládat
 * celou historii: bez příjemců nečte nic a po změně jednoho dne přepočítá jen ten den.
 */
class ShareRunCostTest {
    private val phones = SharePhones()

    @AfterTest
    fun tearDown() = phones.close()

    /** Počítá čtení, která jsou u dlouhé historie drahá: pozorování po dnech, seznam aktivit a jejich trasy. */
    private class Reads(private val real: PulseDataAccess) : PulseDataAccess by real {
        val observationReads = mutableListOf<String>()
        val trackReads = mutableListOf<String>()
        var activityListReads = 0

        private val observations = object : ObservationDao by real.observations() {
            override fun forRange(from: String, to: String): List<ObservationRow> {
                observationReads += "$from..$to"
                return real.observations().forRange(from, to)
            }

            override fun forDate(date: String): List<ObservationRow> {
                observationReads += date
                return real.observations().forDate(date)
            }
        }
        private val activities = object : ActivityDao by real.activities() {
            override fun since(from: Long): List<ActivityRow> {
                activityListReads++
                return real.activities().since(from)
            }

            override fun track(id: String): TrackRow? {
                trackReads += id
                return real.activities().track(id)
            }
        }

        override fun observations(): ObservationDao = observations
        override fun activities(): ActivityDao = activities

        fun reset() {
            observationReads.clear()
            trackReads.clear()
            activityListReads = 0
        }
    }

    private fun phoneWithReads(self: String, vararg contacts: String): Pair<SharePhone, Reads> {
        lateinit var reads: Reads
        val phone = phones.phone(self, *contacts, wrapData = { Reads(it).also { r -> reads = r } })
        return phone to reads
    }

    private fun SharePhone.track(startMs: Long, points: Int) =
        (0 until points).map { TrackPoint(startMs + it * 1000L, 50.0 + it * 1e-5, 14.4 + it * 1e-5, heartRate = 120 + it % 40) }

    @Test
    fun `with nothing shared a share run does not open activity tracks`() {
        val alice = phones.phone("alice")
        val start = alice.today.minusDays(3).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
        alice.putActivity("garmin-1", start)
        // Trasa, kterou nejde dekódovat, by čtení prozradila výjimkou.
        alice.putTrack("garmin-1", "{not-a-track")

        val run = runCatching { alice.share.planAndEnqueue(System.currentTimeMillis()) }

        assertTrue(run.isSuccess, "nothing is shared, yet the run decoded the stored track: ${run.exceptionOrNull()}")
    }

    @Test
    fun `with nothing shared a share run reads no history at all`() {
        val (alice, reads) = phoneWithReads("alice")
        // Aktivní uživatel: 40 hodinových aktivit se záznamem po sekundě a 30 hodnot denně za 60 dní.
        for (i in 0 until 40) {
            val start = alice.today.minusDays(1L + i * 58L / 40).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
            alice.putActivity("garmin-$i", start, alice.track(start, 3_600))
        }
        alice.putWeights(
            *(0L until 60L).flatMap { d -> (0 until 30).map { alice.weight("o-$d-$it", alice.today.minusDays(d), 60.0 + it) } }.toTypedArray(),
        )

        alice.share.planAndEnqueue(System.currentTimeMillis()) // první běh (načtení tříd)
        reads.reset()
        val runsMs = (1..3).map {
            val t0 = System.nanoTime()
            alice.share.planAndEnqueue(System.currentTimeMillis())
            (System.nanoTime() - t0) / 1_000_000
        }

        assertTrue(reads.observationReads.isEmpty() && reads.trackReads.isEmpty() && reads.activityListReads == 0, "history was read although nothing is shared")
        assertTrue(runsMs.min() < 50, "a share run with nothing to share took $runsMs ms; it repeats on every service tick")
    }

    @Test
    fun `after one day changes only that day is read and no track is decoded`() {
        val (alice, reads) = phoneWithReads("alice", "bob")
        val days = (0L until 60L).map { alice.today.minusDays(it) }
        alice.putWeights(*days.mapIndexed { i, d -> alice.weight("w$i", d, 60.0 + i % 7) }.toTypedArray())
        for (i in 0 until 10) {
            val start = alice.today.minusDays(2L + i).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli()
            alice.putActivity("garmin-$i", start, alice.track(start, 600))
        }
        val grant = ShareGrant(
            "g1", "alice", setOf("bob"), setOf(Field.WEIGHT, Field.ACT_SUMMARY, Field.ACT_ROUTE),
            scope = TimeScope.from(alice.today.minusDays(90)), createdAtMs = 1,
        )
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        var now = System.currentTimeMillis()
        // Úvodní odeslání historie po dávkách, dokud není vše u příjemce.
        repeat(6) {
            alice.share.planAndEnqueue(now)
            alice.ackAllTo("bob", now)
            now += 60_000
        }
        assertEquals(0, alice.share.planAndEnqueue(now), "the history is delivered")
        assertEquals(70, alice.db.inbox().allSentNow().count { it.recipient == "bob" && it.contentHash.length == 64 })
        now += 60_000

        // Běh, kdy se nic nezměnilo.
        reads.reset()
        assertEquals(0, alice.share.planAndEnqueue(now))
        assertTrue(reads.observationReads.isEmpty() && reads.trackReads.isEmpty() && reads.activityListReads == 0, "an idle run read history: $reads")

        // Import změní jediný den.
        val changed = alice.today.minusDays(5)
        alice.putWeights(alice.weight("w5", changed, 99.0))
        reads.reset()
        assertEquals(1, alice.share.planAndEnqueue(now + 60_000))

        assertEquals(listOf(changed.toString()), reads.observationReads.map { it.substringBefore("..") }.distinct(), "more than the changed day was read")
        assertTrue(reads.trackReads.isEmpty() && reads.activityListReads == 0, "an unchanged activity was read again")
    }

    @Test
    fun `a changed activity is planned alone and its track is decoded once for all recipients`() {
        val (alice, reads) = phoneWithReads("alice", "bob", "carol")
        val starts = (0 until 5).map { alice.today.minusDays(2L + it).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli() }
        starts.forEachIndexed { i, start -> alice.putActivity("garmin-$i", start, alice.track(start, 600)) }
        val grant = ShareGrant(
            "g1", "alice", setOf("bob", "carol"), setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE),
            scope = TimeScope.from(alice.today.minusDays(90)), createdAtMs = 1,
        )
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        val now = System.currentTimeMillis()
        assertEquals(10, alice.share.planAndEnqueue(now))
        assertEquals(5, reads.trackReads.size, "each track is decoded once, not once per recipient")
        alice.ackAllTo("bob", now)
        alice.ackAllTo("carol", now)

        // Nová verze jedné aktivity (např. doplněná trasa).
        alice.putTrack("garmin-3", app.pulse4.sync.Wire.json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(TrackPoint.serializer()), alice.track(starts[3], 700),
        ))
        reads.reset()
        assertEquals(2, alice.share.planAndEnqueue(now + 60_000))

        assertEquals(listOf("garmin-3"), reads.trackReads)
        assertEquals(0, reads.activityListReads)
    }

    @Test
    fun `history waiting for room at one recipient is not recomputed on every run`() {
        val (alice, reads) = phoneWithReads("alice", "bob")
        val starts = (0 until 40).map { alice.today.minusDays(3L + it).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli() }
        starts.forEachIndexed { i, start -> alice.putActivity("garmin-$i", start, alice.track(start, 300)) }
        val grant = ShareGrant(
            "g1", "alice", setOf("bob"), setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE),
            scope = TimeScope.from(alice.today.minusDays(90)), createdAtMs = 1,
        )
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        var now = System.currentTimeMillis()
        assertEquals(SharePlanner.MAX_PENDING_PER_RECIPIENT, alice.share.planAndEnqueue(now), "older history goes out in batches")

        // Bob zatím nic nepotvrdil: další běhy nemají co zařadit a odloženou historii znovu nečtou.
        reads.reset()
        repeat(3) {
            now += 60_000
            assertEquals(0, alice.share.planAndEnqueue(now))
        }
        assertTrue(reads.trackReads.isEmpty() && reads.activityListReads == 0, "waiting history was read again: ${reads.trackReads.size} tracks")

        // Po potvrzení se uvolní místo a zbytek odejde, každá trasa se přečte jednou.
        alice.ackAllTo("bob", now)
        now += 60_000
        assertEquals(15, alice.share.planAndEnqueue(now))
        assertEquals(15, reads.trackReads.distinct().size)
        alice.ackAllTo("bob", now)
        reads.reset()
        assertEquals(0, alice.share.planAndEnqueue(now + 60_000))
        assertTrue(reads.trackReads.isEmpty())
        assertEquals(40, alice.db.inbox().allSentNow().count { it.recipient == "bob" && it.contentHash.length == 64 }, "everything is delivered and settled")
    }

    @Test
    fun `history that waited for room and is no longer shared leaves no trace`() {
        val (alice, _) = phoneWithReads("alice", "bob")
        val starts = (0 until 30).map { alice.today.minusDays(3L + it).atTime(8, 0).atZone(alice.zone).toInstant().toEpochMilli() }
        starts.forEachIndexed { i, start -> alice.putActivity("garmin-$i", start) }
        val grant = ShareGrant(
            "g1", "alice", setOf("bob"), setOf(Field.ACT_SUMMARY),
            scope = TimeScope.from(alice.today.minusDays(90)), createdAtMs = 1,
        )
        assertTrue(alice.share.saveGrantWithPolicy(grant).isSuccess)
        var now = System.currentTimeMillis()
        assertEquals(SharePlanner.MAX_PENDING_PER_RECIPIENT, alice.share.planAndEnqueue(now))
        assertEquals(5, alice.db.inbox().allSentNow().count { it.version == 0L }, "five activities wait for room")

        // Okno grantu se zúží na poslední týden: čekající starší aktivity se už posílat nemají.
        assertTrue(alice.share.saveGrantWithPolicy(grant.copy(scope = TimeScope.from(alice.today.minusDays(7)))).isSuccess)
        alice.ackAllTo("bob", now)
        now += 60_000
        alice.share.planAndEnqueue(now)
        alice.ackAllTo("bob", now)
        now += 60_000
        assertEquals(0, alice.share.planAndEnqueue(now))

        val rows = alice.db.inbox().allSentNow().filter { it.recipient == "bob" }
        assertTrue(rows.none { it.version == 0L }, "a never-sent activity kept a ledger row")
        assertTrue(rows.all { it.contentHash.length == 64 || it.contentHash.isEmpty() }, "unsettled rows remain: ${rows.filter { it.contentHash.length !in setOf(0, 64) }}")
    }
}
