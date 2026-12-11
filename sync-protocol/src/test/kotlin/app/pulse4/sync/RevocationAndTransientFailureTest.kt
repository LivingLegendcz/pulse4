package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Odvolané sdílení se nesmí vrátit (bod 15) a přechodná chyba DB nesmí zprávu zahodit (bod 16). */
class RevocationAndTransientFailureTest {
    private val ids = generateSequence(1) { it + 1 }.iterator()
    private val josef = MessageBuilder("josef") { "e${ids.next()}" }

    private fun upsert(version: Long) =
        josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-12-01", version, """{"ownerId":"josef","v":$version}""", nowMs = 1000L + version)

    private fun remove(version: Long) =
        josef.build("bob", Kinds.PROJECTION_REMOVE, "daily", "2026-12-01", version, "{}", nowMs = 2000L + version)

    private fun receiver(store: ReceiverStore) =
        Receiver("bob", store, BuiltInHandlers.all(), AckSink { _, _ -> }, builder = MessageBuilder("bob") { "ack${ids.next()}" })

    @Test fun `late older upsert after revocation stays removed`() {
        val st = MemReceiverStore(setOf("josef"))
        val r = receiver(st)
        val v1 = upsert(1)
        val v2 = upsert(2)
        assertIs<Outcome.Applied>(r.receive("josef", Wire.encode(v1), 10))
        assertIs<Outcome.Applied>(r.receive("josef", Wire.encode(remove(3)), 11))
        assertTrue(st.objects.isEmpty())
        // v2 byla odeslána před odvoláním, ale dorazila až po něm (propagation uzel, jiná cesta).
        assertIs<Outcome.Stale>(r.receive("josef", Wire.encode(v2), 12))
        assertTrue(st.objects.isEmpty(), "odvolaná data se nesmí vrátit")
    }

    @Test fun `re-grant with a newer version replaces the tombstone`() {
        val st = MemReceiverStore(setOf("josef"))
        val r = receiver(st)
        assertIs<Outcome.Applied>(r.receive("josef", Wire.encode(upsert(1)), 10))
        assertIs<Outcome.Applied>(r.receive("josef", Wire.encode(remove(5)), 11))
        assertIs<Outcome.Applied>(r.receive("josef", Wire.encode(upsert(6)), 12))
        assertEquals(6L, st.objects.values.single().first)
        assertTrue(st.tombstones.isEmpty())
    }

    /** Simulace chyby SQLite (zamčená/plná DB) – název třídy odpovídá výjimkám Room/SQLCipher. */
    private class FakeSQLiteDatabaseLockedException : RuntimeException("database is locked")

    private class FlakyStore(private val inner: MemReceiverStore, var failNext: Int) : ReceiverStore by inner {
        override fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String) {
            if (failNext > 0) { failNext--; throw FakeSQLiteDatabaseLockedException() }
            inner.putObject(author, objectType, objectId, version, payload)
        }
    }

    @Test fun `transient database error is retried, not rejected`() {
        val mem = MemReceiverStore(setOf("josef"))
        val st = FlakyStore(mem, failNext = 1)
        val r = receiver(st)
        val bytes = Wire.encode(upsert(1))
        val first = assertIs<Outcome.Retry>(r.receive("josef", bytes, 10))
        assertNull(first.ack, "při přechodné chybě se nesmí poslat ACK ani odmítnutí")
        assertTrue(mem.receipts.isEmpty(), "bez záznamu přijetí, aby šlo zprávu zpracovat znovu")
        assertIs<Outcome.Applied>(r.receive("josef", bytes, 11))
        assertEquals(1, mem.objects.size)
    }

    @Test fun `non-transient handler exception is still a rejection`() {
        val mem = MemReceiverStore(setOf("josef"))
        val boom = KindHandler { _, _, _, _ -> throw IllegalArgumentException("bad payload") }
        val r = Receiver("bob", mem, mapOf(Kinds.PROJECTION_UPSERT to boom), AckSink { _, _ -> }, builder = MessageBuilder("bob") { "ack${ids.next()}" })
        val o = assertIs<Outcome.Rejected>(r.receive("josef", Wire.encode(upsert(1)), 10))
        assertEquals(RejectReason.INVALID_PAYLOAD, o.reason)
    }

    @Test fun `transient classifier walks the cause chain`() {
        assertTrue(TransientFailures.isTransient(IllegalStateException("wrap", FakeSQLiteDatabaseLockedException())))
        assertTrue(TransientFailures.isTransient(java.io.IOException("disk")))
        assertEquals(false, TransientFailures.isTransient(IllegalArgumentException("x")))
    }
}
