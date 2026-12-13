package app.pulse4.sync

import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** December 2026 audit, round 4: receipts are scoped by author, so one contact cannot burn another's event id. */
class SecurityAudit202612dTest {
    private fun upsert(from: String, eventId: String, version: Long) =
        MessageBuilder(from) { eventId }.build(
            "bob", Kinds.PROJECTION_UPSERT, "daily", "2026-12-13", version, """{"ownerId":"$from","d":"v$version"}""", 1000L + version,
        )

    @Test
    fun `an ack from another contact with a stolen event id does not block the real event`() {
        val store = MemReceiverStore(setOf("josef", "mallory"))
        val rx = Receiver("bob", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        val stolen = "ev-of-josef"
        val fakeAck = MessageBuilder("mallory") { stolen }.build(
            "bob", Kinds.ACK, "ack", "x", 0, Wire.json.encodeToString(Ack("x", Ack.Status.ACCEPTED)), 10,
        )
        assertIs<Outcome.AckProcessed>(rx.receive("mallory", Wire.encode(fakeAck), 10))
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(upsert("josef", stolen, 1)), 11))
        // a second delivery from the real author is still a duplicate, and another body under the same id a conflict
        assertIs<Outcome.Duplicate>(rx.receive("josef", Wire.encode(upsert("josef", stolen, 1)), 12))
        assertEquals(RejectReason.ID_CONFLICT, assertIs<Outcome.Rejected>(rx.receive("josef", Wire.encode(upsert("josef", stolen, 2)), 13)).reason)
    }

    @Test
    fun `a receipt stored before scoping still deduplicates, but only for its own author`() {
        val legacy = HashMap<String, Pair<String, String>>() // eventId -> (author, hash)
        val store = object : ReceiverStore by MemReceiverStore(setOf("josef", "mallory")) {
            override fun legacyReceiptHash(eventId: String, author: String) = legacy[eventId]?.takeIf { it.first == author }?.second
        }
        val rx = Receiver("bob", store, BuiltInHandlers.all(), AckSink { _, _ -> })
        val old = upsert("josef", "ev-old", 1)
        legacy["ev-old"] = "josef" to old.envelope.contentHash
        assertIs<Outcome.Duplicate>(rx.receive("josef", Wire.encode(old), 20))
        // another author's event under the same id is not treated as seen
        assertIs<Outcome.Applied>(rx.receive("mallory", Wire.encode(upsert("mallory", "ev-old", 1)), 21))
    }
}
