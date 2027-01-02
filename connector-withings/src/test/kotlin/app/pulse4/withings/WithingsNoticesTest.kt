package app.pulse4.withings

import app.pulse4.withings.watch.WithingsNotice
import app.pulse4.withings.watch.WithingsNoticeGatt
import app.pulse4.withings.watch.WithingsNoticeKind
import app.pulse4.withings.watch.WithingsNotices
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Hodinky podle popisu scanwatch-offline: simulace protokolu, ne důkaz chování skutečných hodinek. */
class WithingsNoticesTest {
    private var now = 1_800_000_000_000L
    private val parts = ArrayList<Pair<UUID, ByteArray>>()
    private var radio = true
    private val notices = WithingsNotices({ now }) { to, part -> radio && parts.add(to to part) }
    private val message = WithingsNotice("k1", "org.example.chat-pulse4", "Chat", "Jana", "Přijdeš večer?", now, WithingsNoticeKind.MESSAGE)

    /** Předá hodinkám všechno, co čeká; telefon posílá další část až po převzetí předchozí. */
    private fun received(from: UUID): List<ByteArray> {
        var seen = -1
        while (parts.size != seen) { seen = parts.size; notices.sent() }
        return parts.filter { it.first == from }.map { it.second }.also { parts.clear() }
    }

    private fun events() = received(WithingsNoticeGatt.EVENTS).map { e -> e.take(4).map { it.toInt() } to ByteBuffer.wrap(e).getInt(4) }

    /** Zeptá se jako hodinky: čísla v žádosti big-endian, v odpovědi little-endian. */
    private fun ask(uid: Int, vararg fields: Pair<Int, Int>): Map<Int, String>? {
        val q = ByteBuffer.allocate(64).put(0).putInt(uid)
        fields.forEach { (id, max) -> q.put(id.toByte()); if (id in 1..3) q.putShort(max.toShort()) }
        notices.requested(q.array().copyOf(q.position()))
        val all = received(WithingsNoticeGatt.CONTENT).fold(ByteArray(0)) { a, b -> a + b }
        if (all.toList() == listOf(0xA2.toByte())) return null
        val r = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0 to uid, r.get().toInt() to r.int)
        val out = LinkedHashMap<Int, String>()
        while (r.hasRemaining()) out[r.get().toInt()] = String(ByteArray(r.short.toInt()).also { r.get(it) })
        return out
    }

    @Test fun `the watch gets an event, asks for the text and hears that it is gone`() {
        notices.subscribed(true)
        notices.post(message)
        val (event, uid) = events().single()
        assertEquals(listOf(0, 2, 4, 1), event)
        val all = ask(uid, 0 to 0, 1 to 100, 2 to 100, 3 to 11)
        assertEquals(mapOf(0 to message.appId, 1 to "Jana", 2 to "Chat", 3 to "Přijde..."), all)
        notices.mtu(247)
        assertEquals(message.text, ask(uid, 3 to 400)!![3])
        notices.remove("k1")
        assertEquals(listOf(listOf(2, 2, 4, 0) to uid), events())
        assertEquals(null, ask(uid, 1 to 20))
    }

    @Test fun `a repeat is silent and a change replaces the old one`() {
        notices.subscribed(true)
        notices.post(message)
        val first = events().single().second
        notices.post(message.copy(timeMs = now + 5))
        assertEquals(emptyList(), events())
        notices.post(message.copy(text = "Tak co?"))
        val (gone, fresh) = events()
        assertEquals(2 to first, gone.first[0] to gone.second)
        assertEquals("Tak co?", ask(fresh.second, 3 to 0)!![3])
    }

    @Test fun `what came while the watch was away is told once it returns, unless it is old`() {
        notices.post(message)
        now += WithingsNotices.MAX_AGE_MS + 1
        notices.post(message.copy(key = "k2", timeMs = now))
        notices.post(message.copy(key = "k3", timeMs = now))
        notices.remove("k3")
        assertEquals(emptyList(), events())
        notices.subscribed(true)
        assertEquals(1, events().size)
        notices.disconnected()
        notices.subscribed(true)
        assertEquals(emptyList(), events(), "po novém spojení se neopakuje")
    }

    @Test fun `a lost link leaves nothing stuck and nonsense is ignored`() {
        notices.subscribed(true)
        radio = false
        notices.post(message)
        radio = true
        notices.post(message.copy(key = "k2"))
        assertEquals(1, events().size)
        notices.post(message.copy(key = "k4"))
        notices.disconnected() // část čekala na převzetí, které už nepřijde
        parts.clear()
        notices.subscribed(true)
        notices.post(message.copy(key = "k5"))
        assertEquals(1, events().size)
        listOf(byteArrayOf(), byteArrayOf(0, 1), byteArrayOf(2, 0, 0, 0, 0, 1)).forEach(notices::requested)
        assertTrue(received(WithingsNoticeGatt.CONTENT).isEmpty())
    }
}
