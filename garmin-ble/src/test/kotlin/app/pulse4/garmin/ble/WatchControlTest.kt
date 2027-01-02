package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import app.pulse4.garmin.ble.tools.GfdiLogRecorder
import java.io.StringWriter
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

/** Krátké vlastní spojení kvůli ovládání ([GarminDirectSync.control]) proti simulátoru: baterie, hledání a nastavení. */
class WatchControlTest {
    private val asked = ArrayList<String>()
    private val log = StringWriter()

    private fun label(text: String) = Proto.build(2 to text)
    private fun entry(id: Int, type: Int, title: String?, vararg more: Pair<Int, Any?>) = 5 to Proto.build(1 to id, 2 to type, 3 to title?.let(::label), *more)
    private fun state(id: Int, vararg more: Pair<Int, Any?>) = 4 to Proto.build(1 to id, *more)
    private fun day(y: Int, m: Int, d: Int) = Proto.build(1 to m, 2 to d, 3 to y)

    private val definition = Proto.build(
        1 to WatchScreen.ROOT, 4 to label("Nastavení"),
        entry(1, 1, "Zvuk"), entry(2, 3, "Nerušit"), entry(3, 4, "Budíky", 9 to Proto.build(1 to 0, 2 to 77)),
        entry(4, 4, "Jas", 9 to Proto.build(1 to 1, 4 to Proto.build(1 to Proto.build(3 to label("Nízký")), 1 to Proto.build(3 to label("Vysoký"))))),
        entry(5, 4, "Čas", 9 to Proto.build(1 to 3)), entry(6, 4, "Váha", 9 to Proto.build(1 to 5, 8 to Proto.build(1 to 20, 2 to 200))),
        entry(7, 4, "Narození", 9 to Proto.build(1 to 10)), entry(8, 4, "Výška", 9 to Proto.build(1 to 13)),
        entry(9, 1, "Prázdná skupina"), entry(10, 3, "Skrytá volba"), entry(11, 4, "Garmin Pay", 9 to Proto.build(1 to 6, 3 to 2)),
        entry(12, 1, "Další"), entry(13, 16, "Název", 13 to Proto.build(1 to Proto.build(1 to 15))), entry(14, 99, "Neznámé"), entry(15, 18, "Přidat"),
        entry(16, 15, null, 12 to Proto.build(5 to Proto.build(1 to 31, 2 to label("Tep")), 5 to Proto.build(1 to 32, 2 to label("Kroky")))),
        entry(17, 2, null), entry(18, 9, "Dokončit v aplikaci"), entry(19, 0, "Jen poznámka"),
    )
    private val states = Proto.build(
        1 to WatchScreen.ROOT, state(2, 3 to Proto.build(1 to true, 2 to label("Zapnuto"))),
        state(4, 4 to Proto.build(1 to label("Vysoký"), 2 to Proto.build(1 to 1))), state(5, 4 to Proto.build(4 to Proto.build(1 to 23_400))),
        state(6, 2 to 2, 4 to Proto.build(6 to Proto.build(1 to 74, 2 to label("74 kg"), 4 to label("kg")))),
        state(7, 4 to Proto.build(8 to Proto.build(2 to day(1984, 5, 9), 3 to day(1900, 1, 1), 4 to day(2020, 13, 40)))),
        state(8, 4 to Proto.build(10 to Proto.build(2 to 182, 3 to 0))), state(10, 2 to 1),
    )

    /** Chování hodinek podle čísla služby a příkazu. */
    private fun answer(request: ByteArray): ByteArray? {
        asked += request.toHex()
        val body = Proto.of(request)
        val settings = body.message(42)
        return when {
            8 in body -> Proto.build(8 to Proto.build(3 to Proto.build(1 to 1, 2 to 78)))
            settings == null -> null
            8 in settings -> Proto.build(42 to Proto.build(9 to Proto.build(1 to "a")))
            1 in settings && settings.message(1)?.int(1) == WatchScreen.ROOT -> Proto.build(42 to Proto.build(2 to Proto.build(1 to 0, 2 to definition)))
            3 in settings -> Proto.build(42 to Proto.build(4 to Proto.build(1 to 0, 2 to states)))
            5 in settings -> Proto.build(42 to Proto.build(6 to if (settings.message(5)?.int(2) == 99) Proto.build(1 to 1) else Proto.build(1 to 0, 5 to (settings.message(5)?.int(2) == 15))))
            else -> Proto.build(42 to Proto.build(2 to Proto.build(1 to 1))) // obrazovka, kterou hodinky neznají
        }
    }

    private fun watch(reliable: Boolean = false, held: Boolean = false, protobuf: (ByteArray) -> ByteArray? = ::answer) =
        FakeGarminWatch(emptyList(), reliableTransport = reliable, gfdiHeldByOtherClient = held, protobuf = protobuf)

    private suspend fun <T> control(w: FakeGarminWatch, work: suspend (WatchControl) -> T): T {
        val sink = object : GarminDataSink {
            override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
            override suspend fun observations(items: List<MetricObservation>) = Unit
        }
        val config = GfdiSessionConfig(clientId = 99, hostCapabilities = HostCapabilities.CONTROL)
        return GarminDirectSync(w, config, InMemorySyncLedger(), sink, "acc", GfdiLogRecorder(log) { 0L }).control(work)
    }

    @Test fun `the watch describes its settings in parts and the app reads every kind of entry, on both transports`() = runTest {
        for (reliable in listOf(false, true)) {
            val w = watch(reliable)
            val screen = control(w) { c ->
                assertEquals(78, c.battery())
                c.screen(WatchScreen.ROOT, "cs_CZ")
            }
            assertEquals("Nastavení", screen.title)
            val kinds = screen.entries.associate { it.title to it.kind }
            assertEquals(
                mapOf(
                    "Zvuk" to WatchEntry.Kind.Section, "Nerušit" to WatchEntry.Kind.Switch(true), "Budíky" to WatchEntry.Kind.Open(77),
                    "Jas" to WatchEntry.Kind.Choice(listOf("Nízký", "Vysoký"), 1), "Čas" to WatchEntry.Kind.Time(390),
                    "Váha" to WatchEntry.Kind.Number(74, 20, 200, "kg"),
                    "Narození" to WatchEntry.Kind.Date(LocalDate.of(1984, 5, 9), LocalDate.of(1900, 1, 1), null),
                    "Výška" to WatchEntry.Kind.Height(182, 0), "Prázdná skupina" to WatchEntry.Kind.Section, "Garmin Pay" to WatchEntry.Kind.Elsewhere,
                    "Další" to WatchEntry.Kind.Section, "Název" to WatchEntry.Kind.Text(15), "Neznámé" to WatchEntry.Kind.Elsewhere,
                    "Přidat" to WatchEntry.Kind.Action, "" to WatchEntry.Kind.Order(listOf(31 to "Tep", 32 to "Kroky")), "Jen poznámka" to WatchEntry.Kind.Notice,
                ),
                kinds,
            )
            val byTitle = screen.entries.associateBy { it.title }
            assertEquals(listOf("Zapnuto", "Vysoký", "74 kg"), listOf("Nerušit", "Jas", "Váha").map { byTitle.getValue(it).summary })
            assertEquals(listOf(true, false, false), listOf("Jas", "Váha", "Garmin Pay").map { byTitle.getValue(it).enabled })
            assertEquals(emptyList(), w.violations)
            assertTrue(w.closedAll, "po práci se kanály zavřou, aby nepřekážely Garmin Connect")
        }
        assertEquals(4, asked.size / 2, "baterie, přihlášení k nastavení, popis a stav obrazovky")
        assertTrue("11:4/6.2" in log.toString(), "záznam zná složení obrazovky")
        assertFalse("Narození" in log.toString(), "popisky a hodnoty nastavení do poznámek nepatří")
    }

    @Test fun `each change goes out in its own field and a refusal does not end the session`() = runTest {
        control(watch()) { c ->
            val changes = listOf(
                WatchChange.Switch(false), WatchChange.Option(1), WatchChange.Time(390), WatchChange.Number(75), WatchChange.Move(0), WatchChange.Delete,
                WatchChange.Date(LocalDate.of(1984, 5, 9)), WatchChange.Text("Běh"), WatchChange.Height(182, 0), WatchChange.Tap,
            )
            asked.clear()
            changes.forEach { assertFalse(c.change(7, 2, it)) }
            // Za číslem obrazovky (7) a položky (2) následuje jediné pole s novou hodnotou.
            val sent = asked.map { hex -> Proto.of(hex.hexToBytes()).message(42)!!.bytes(5)!!.toHex().removePrefix("08071002") }
            val values = listOf(
                "1a020800", "22020801", "320408e8b601", "4202084b", "5a020800", "5a021001",
                "62090a07" + "08051009" + "18c00f", "7206" + "0a04" + "42c49b68", "7a0508" + "b601" + "1000", "",
            )
            assertEquals(values, sent)
            assertTrue(c.change(7, 15, WatchChange.Delete), "obrazovka po smazání zanikla")
            assertFailsWith<WatchDeclinedException> { c.change(7, 99, WatchChange.Tap) }
            assertFailsWith<WatchDeclinedException> { c.screen(5, "cs_CZ") }
            assertEquals(78, c.battery())
        }
    }

    @Test fun `the watch keeps ringing until silenced, but not forever`() = runTest {
        fun commands() = asked.map { Proto.of(it.hexToBytes()).message(12)!! }.map { if (3 in it) "konec" else "zvoň" }
        val ringing = watch { asked += it.toHex(); "620412020864".hexToBytes() }
        control(ringing) { c ->
            var started = 0
            withTimeoutOrNull(120_000) { c.ring { started++ } }
            assertEquals(1, started)
            assertEquals(listOf("zvoň", "zvoň", "zvoň", "konec"), commands())
            asked.clear()
            c.ring {}
            assertEquals(List(10) { "zvoň" } + "konec", commands())
        }
    }

    @Test fun `silent, refusing, busy and lost watch each end with their own error`() = runTest {
        control(watch { null }) { c -> assertFailsWith<WatchDeclinedException> { c.battery() } }
        control(watch { byteArrayOf(0x42, 0) }) { c -> assertEquals("Hodinky neodpověděly včas", assertFailsWith<GarminProtocolException> { c.battery() }.message) }
        assertFailsWith<GarminChannelBusyException> { control(watch(held = true)) { it.battery() } }
        val refused = watch { "6205120308c801".hexToBytes() }
        control(refused) { c -> assertFailsWith<WatchDeclinedException> { c.ring { error("nezvoní") } } }
        val w = watch { "620412020864".hexToBytes() }
        control(w) { c ->
            c.ring { w.disconnect() }
            assertFalse(c.connected)
            assertFailsWith<GarminProtocolException> { c.battery() }
        }
        assertFailsWith<IllegalStateException> { control<Unit>(watch()) { error("konec") } }
    }
}
