package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Audit 2026-12-22 (9, finding 43): one sender keeps a bounded number of projection objects on the receiver. */
class ProjectionObjectCapTest {
    private class FullStore(private val mem: MemReceiverStore, private val full: Int) : ReceiverStore by mem {
        override fun objectCount(author: String, objectType: String): Int = full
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
}
