package app.pulse4.sync

import app.pulse4.sharing.Field
import app.pulse4.sharing.Projector
import app.pulse4.sharing.SharedProjection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

/** Mixed app versions in one family or circle are the normal case: what a newer sender adds must not break older readers. */
class ProtocolEvolutionTest {

    @Test
    fun `a recipient still shows the known fields of a day that also carries a field added in a newer version`() {
        // A newer sender added e.g. Field.SPO2_NIGHT; the projection carries it next to fields this version knows.
        val fromNewerSender = """
            {"schema":1,"ownerId":"josef","grantId":"g1","date":"2026-10-20",
             "fields":{"SLEEP_DURATION":27000.0,"SPO2_NIGHT":95.0},"producedAtMs":5}
        """.trimIndent()

        val store = MemReceiverStore(setOf("josef"))
        val rx = Receiver("bob", store, BuiltInHandlers.all(), AckSink { _, _ -> }, builder = MessageBuilder("bob") { "ack" })
        val msg = MessageBuilder("josef") { "e1" }.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 1, fromNewerSender, 1)
        assertIs<Outcome.Applied>(rx.receive("josef", Wire.encode(msg), 2))

        // Every UI decoder reads the stored payload like this.
        val decoded = Wire.json.decodeFromString(SharedProjection.serializer(), store.objects.values.single().second)

        assertEquals(mapOf(Field.SLEEP_DURATION to JsonPrimitive(27000.0)), decoded.fields)
    }

    @Test
    fun `the projection is written exactly as before so that older versions keep reading it`() {
        val projection = SharedProjection(
            ownerId = "josef", grantId = "g1", date = "2026-10-20",
            fields = linkedMapOf(Field.WEIGHT to JsonPrimitive(70.5), Field.SLEEP_DURATION to JsonPrimitive(27000.0)),
            measuredAtUtcMs = 9, producedAtMs = 5,
        )

        val wire = String(Projector.encode(projection), Charsets.UTF_8)

        assertEquals(
            """{"schema":1,"ownerId":"josef","grantId":"g1","date":"2026-10-20",""" +
                """"fields":{"WEIGHT":70.5,"SLEEP_DURATION":27000.0},"measuredAtUtcMs":9,"producedAtMs":5}""",
            wire,
        )
        assertEquals(projection, Wire.json.decodeFromString(SharedProjection.serializer(), wire))
        assertTrue(Field.entries.all { Wire.json.decodeFromString(SharedProjection.serializer(), wire.replace("WEIGHT", it.name)).fields.containsKey(it) })
    }
}
