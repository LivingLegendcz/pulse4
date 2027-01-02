package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Nerušit na hodinkách podle telefonu: hledání volby v nabídce simulovaných hodinek a co se kdy přepne. */
class PhoneModeMirrorTest {
    /** Položka nabídky: podřízená obrazovka, nebo vypínač. */
    private class Item(val id: Int, val title: String, val opens: Int? = null)

    private val root = WatchScreen.ROOT
    private val menu = mutableMapOf(
        root to listOf(Item(1, "Clocks", 10), Item(2, "Sleep Mode", 20), Item(3, "System", 30)),
        10 to listOf(Item(1, "Chime")),
        20 to listOf(Item(1, "Do Not Disturb")), // předvolba na noc, ne stav hodinek
        30 to listOf(Item(1, "Language"), Item(7, "Do Not Disturb", 31)),
        31 to listOf(Item(4, "Notifications"), Item(5, "Status")),
    )
    private val on = HashSet<Pair<Int, Int>>()
    private val visited = ArrayList<Int>()
    private val changes = ArrayList<Triple<Int, Int, Boolean>>()
    private var refuse = false
    private var phone = false

    private val stored = HashMap<String, String>()
    private val mirror = PhoneModeMirror("test", stored::get) { k, v -> stored[k] = v }

    private fun label(text: String) = Proto.build(2 to text)

    private fun reply(field: Int, vararg body: Pair<Int, Any?>) = Proto.build(42 to Proto.build(field to Proto.build(*body)))

    private fun answer(request: ByteArray): ByteArray? = Proto.of(request).message(42)?.let { s ->
        s.message(1)?.int(1)?.let(::definition) ?: s.message(3)?.int(1)?.let(::state) ?: s.message(5)?.let(::change) ?: reply(9, 1 to "a")
    }

    private fun definition(id: Int): ByteArray {
        visited += id
        val entries = menu[id]?.map { i -> 5 to Proto.build(1 to i.id, 2 to if (i.opens == null) 3 else 4, 3 to label(i.title), 9 to i.opens?.let { Proto.build(1 to 0, 2 to it) }) }
        return if (entries == null) reply(2, 1 to 1) else reply(2, 1 to 0, 2 to Proto.build(1 to id, 4 to label("x"), *entries.toTypedArray()))
    }

    private fun state(id: Int): ByteArray {
        val states = menu.getValue(id).filter { it.opens == null }.map { 4 to Proto.build(1 to it.id, 3 to Proto.build(1 to ((id to it.id) in on))) }
        return reply(4, 1 to 0, 2 to Proto.build(1 to id, *states.toTypedArray()))
    }

    private fun change(c: Proto): ByteArray {
        val at = c.int(1)!! to c.int(2)!!
        val value = c.message(3)!!.int(1) == 1
        changes += Triple(at.first, at.second, value)
        if (!refuse) if (value) on += at else on -= at
        return reply(6, 1 to if (refuse) 1 else 0)
    }

    private suspend fun <T> control(work: suspend (WatchControl) -> T): T {
        val sink = object : GarminDataSink {
            override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
            override suspend fun observations(items: List<MetricObservation>) = Unit
        }
        val watch = FakeGarminWatch(emptyList(), protobuf = ::answer)
        return GarminDirectSync(watch, GfdiSessionConfig(clientId = 99, hostCapabilities = HostCapabilities.CONTROL), InMemorySyncLedger(), sink, "acc").control(work)
    }

    /** Telefon změnil režim a aplikace to s hodinkami srovnala, když bylo proč. */
    private suspend fun phone(quiet: Boolean) {
        phone = quiet
        if (mirror.due(quiet)) control { mirror.apply(it) { phone } }
    }

    private val status = 31 to 5

    @Test fun `the switch is found by name, the sleep mode preset is left alone`() = runTest {
        assertEquals(WatchQuiet.Spot(31, 5), control(WatchQuiet::find))
        assertEquals(listOf(root, 30, 31), visited, "nejdřív místa, kde volba bývá")
        menu[30] = listOf(Item(8, "Nerušit"))
        assertEquals(WatchQuiet.Spot(30, 8), control(WatchQuiet::find))
        menu[30] = listOf(Item(1, "Language"))
        visited.clear()
        assertNull(control(WatchQuiet::find))
        assertFalse(20 in visited)
    }

    @Test fun `the watch goes quiet with the phone and back`() = runTest {
        phone(true)
        assertTrue(changes.isEmpty(), "bez zapnuté volby se hodinek nikdo nedotkne")
        mirror.enabled = true
        phone(true)
        assertEquals(setOf(status), on)
        assertEquals(PhoneModeState(enabled = true, ready = true, byPhone = true, problem = null), mirror.state())
        visited.clear()
        phone(false)
        assertTrue(on.isEmpty())
        assertFalse(root in visited, "místo volby se pamatuje")
        assertEquals(2, changes.size)
    }

    @Test fun `what the user did on the watch stays`() = runTest {
        mirror.enabled = true
        on += status
        phone(true)
        phone(false)
        assertEquals(setOf(status), on, "Nerušit zapnuté na hodinkách telefon nevypíná")
        on.clear()
        phone(true)
        on.clear() // uživatel ho na hodinkách vypnul
        phone(true)
        assertTrue(on.isEmpty(), "ruční vypnutí se nevrací")
    }

    @Test fun `switching the option off releases the watch`() = runTest {
        mirror.enabled = true
        phone(true)
        mirror.enabled = false
        phone(true)
        assertTrue(on.isEmpty())
        assertFalse(mirror.due(true))
    }

    @Test fun `a refused switch on is not repeated, a refused switch off is`() = runTest {
        mirror.enabled = true
        refuse = true
        phone(true)
        assertEquals(PhoneModeProblem.REFUSED, mirror.state().problem)
        assertFalse(mirror.due(true))
        phone(false)
        refuse = false
        phone(true)
        refuse = true
        phone(false)
        assertTrue(mirror.due(false), "hodinky nesmí zůstat potichu napořád")
        refuse = false
        phone(false)
        assertTrue(on.isEmpty())
        assertNull(mirror.state().problem)
    }

    @Test fun `a watch without the option is asked only once, a moved option is found again`() = runTest {
        mirror.enabled = true
        phone(true)
        menu[30] = listOf(Item(9, "Do Not Disturb")) // aktualizace hodinek volbu přesunula
        menu.remove(31)
        on.clear()
        on += 30 to 9
        phone(false)
        assertTrue(on.isEmpty())
        menu[30] = emptyList()
        phone(true)
        assertEquals(PhoneModeProblem.NOT_OFFERED, mirror.state().problem)
        assertFalse(mirror.due(true))
        mirror.enabled = true
        assertTrue(mirror.due(true), "nové zapnutí volby to zkusí znovu")
    }

    @Test fun `a lost connection changes nothing and is tried again`() = runTest {
        mirror.enabled = true
        phone = true
        assertFailsWith<GarminProtocolException> {
            control { c ->
                menu.clear()
                mirror.apply(c) { phone }
            }
        }
        assertTrue(mirror.due(true))
    }

    /** Hodinky bez nabídky nastavení, třeba Withings. */
    @Test fun `a plain switch is muted and restored, one already off stays off`() = runTest {
        var quiet: Boolean? = false
        suspend fun settle() = mirror.settle(quiet, { phone }) { quiet = it }
        mirror.enabled = true
        settle()
        assertTrue(mirror.state().ready)
        phone = true
        settle()
        assertEquals(true, quiet)
        phone = false
        assertTrue(mirror.due(false))
        settle()
        assertEquals(false, quiet)

        quiet = true // vypnul si je uživatel
        phone = true
        settle()
        assertFalse(mirror.state().byPhone)
        phone = false
        settle()
        assertEquals(true, quiet)

        quiet = null
        settle()
        assertEquals(PhoneModeProblem.NOT_OFFERED, mirror.state().problem)
    }
}
