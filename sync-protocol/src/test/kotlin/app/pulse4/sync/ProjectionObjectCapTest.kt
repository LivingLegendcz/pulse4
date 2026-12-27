package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Audit 2026-12-22 (9, finding 43): one sender keeps a bounded number of projection objects on the receiver. */
class ProjectionObjectCapTest {
    private class FullStore(private val mem: MemReceiverStore, private val full: Int) : ReceiverStore by mem {
        override fun objectCount(author: String, objectType: String): Int = full
        override fun removedCount(author: String, objectType: String): Int = full
    }

    private fun upsert(id: String, version: Long) =
        Wire.encode(MessageBuilder("josef").build("bob", Kinds.PROJECTION_UPSERT, "daily", id, version, """{"ownerId":"josef"}""", 1000L + version))

    @Test
    fun `a new object over the bound is refused while a held one still updates`() {
        val mem = MemReceiverStore(setOf("josef"))
        assertIs<Outcome.Applied>(Receiver("bob", mem, BuiltInHandlers.all(), AckSink { _, _ -> }).receive("josef", upsert("2026-12-01", 1), 10))
        val rx = Receiver("bob", FullStore(mem, 36_600), BuiltInHandlers.all(), AckSink { _, _ -> })
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(rx.receive("josef", upsert("2026-12-02", 1), 11)).reason)
        assertIs<Outcome.Applied>(rx.receive("josef", upsert("2026-12-01", 2), 12))
    }

    @Test
    fun `a daily object must be named by a real day`() {
        // Audit 2026-12-23 (10, finding 34).
        val rx = Receiver("bob", MemReceiverStore(setOf("josef")), BuiltInHandlers.all(), AckSink { _, _ -> })
        for (bad in listOf("x1", "2026-13-01", "2026-1-01", "9999-01-01", "+2026-01-01")) {
            assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(rx.receive("josef", upsert(bad, 1), 10)).reason, bad)
        }
        assertIs<Outcome.Applied>(rx.receive("josef", upsert("2026-02-28", 1), 10))
    }

    @Test
    fun `removal records are bounded like the objects and a daily one needs a real day`() {
        fun remove(id: String, version: Long) =
            Wire.encode(MessageBuilder("josef").build("bob", Kinds.PROJECTION_REMOVE, "daily", id, version, "{}", 2000L + version))
        val mem = MemReceiverStore(setOf("josef"))
        val open = Receiver("bob", mem, BuiltInHandlers.all(), AckSink { _, _ -> })
        assertIs<Outcome.Applied>(open.receive("josef", upsert("2026-12-01", 1), 10))
        assertIs<Outcome.Applied>(open.receive("josef", remove("2026-12-03", 1), 10))
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(open.receive("josef", remove("x1", 1), 10)).reason)
        val rx = Receiver("bob", FullStore(mem, 36_600), BuiltInHandlers.all(), AckSink { _, _ -> })
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(rx.receive("josef", remove("2026-12-02", 1), 11)).reason)
        assertIs<Outcome.Applied>(rx.receive("josef", remove("2026-12-01", 2), 12))
        assertIs<Outcome.Applied>(rx.receive("josef", remove("2026-12-03", 2), 13))
    }
}
