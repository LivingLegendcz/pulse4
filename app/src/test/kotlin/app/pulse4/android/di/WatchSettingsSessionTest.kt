package app.pulse4.android.di

import app.pulse4.android.ble.BleException
import app.pulse4.android.ui.batteryLine
import app.pulse4.android.ui.typedChange
import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.DirectoryEntry
import app.pulse4.garmin.ble.GarminDataSink
import app.pulse4.garmin.ble.GarminDirectSync
import app.pulse4.garmin.ble.GfdiSessionConfig
import app.pulse4.garmin.ble.HostCapabilities
import app.pulse4.garmin.ble.InMemorySyncLedger
import app.pulse4.garmin.ble.WatchChange
import app.pulse4.garmin.ble.WatchControl
import app.pulse4.garmin.ble.WatchEntry.Kind
import app.pulse4.garmin.ble.WatchScreen
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Ovládání hodinek na straně aplikace; protokol samotný zkouší `WatchControlTest` v garmin-ble. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WatchSettingsSessionTest {
    private fun varint(field: Int, value: Int) = tag(field, 0) + number(value)
    private fun message(field: Int, vararg parts: ByteArray) = parts.fold(ByteArray(0), ByteArray::plus).let { tag(field, 2) + number(it.size) + it }
    private fun tag(field: Int, type: Int) = number(field shl 3 or type)
    private fun number(v: Int): ByteArray = if (v < 128) byteArrayOf(v.toByte()) else byteArrayOf((v and 127 or 128).toByte()) + number(v ushr 7)
    private fun label(text: String) = tag(2, 2) + number(text.toByteArray().size) + text.toByteArray()

    /** Hodinky s úvodní obrazovkou a jedním přepínačem, který si pamatují. */
    private inner class Watch {
        var on = false
        var connections = 0

        private fun answer(request: ByteArray): ByteArray? {
            if (request[0] != 0xD2.toByte()) return null // jen služba nastavení (42)
            val command = request.drop(if (request[2] < 0) 4 else 3).first().toInt() shr 3
            if (command == 5) on = !on
            val ok = varint(1, 0)
            val id = varint(1, WatchScreen.ROOT)
            return message(42, when (command) {
                8 -> message(9)
                1 -> message(2, ok, message(2, id, message(4, label("Zvuk")), message(5, varint(1, 2), varint(2, 3), message(3, label("Tóny")))))
                3 -> message(4, ok, message(2, id, message(4, varint(1, 2), message(3, varint(1, if (on) 1 else 0)))))
                else -> message(6, ok)
            })
        }

        suspend fun control(work: suspend (WatchControl) -> Unit) {
            connections++
            val sink = object : GarminDataSink {
                override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
                override suspend fun observations(items: List<MetricObservation>) = Unit
            }
            GarminDirectSync(FakeGarminWatch(emptyList(), protobuf = ::answer), GfdiSessionConfig(clientId = 99, hostCapabilities = HostCapabilities.CONTROL), InMemorySyncLedger(), sink, "acc").control(work)
        }
    }

    @Test fun `a change is read back from the watch and the connection is let go after a while`() = runTest {
        val watch = Watch()
        val session = WatchSettingsSession(backgroundScope, watch::control)
        fun tones() = session.state.value.screen?.entries?.single()?.kind
        session.reload()
        testScheduler.advanceTimeBy(20_000)
        assertEquals(Kind.Switch(false), tones())
        session.change(2, WatchChange.Switch(true))
        testScheduler.advanceTimeBy(20_000)
        assertEquals(WatchSettingsState(session.state.value.screen, loading = false), session.state.value)
        assertEquals(Kind.Switch(true), tones())
        assertEquals(1, watch.connections)
        testScheduler.advanceTimeBy(90_000)
        session.reload()
        testScheduler.advanceTimeBy(20_000)
        assertFalse(session.state.value.loading)
        assertEquals(2, watch.connections, "po nečinnosti se spojení pustí a další klepnutí ho otevře znovu")
    }

    @Test fun `a failed connection shows its reason, drops waiting taps and the next try connects again`() = runTest {
        var attempts = 0
        val session = WatchSettingsSession(backgroundScope) { attempts++; throw BleException("mimo dosah") }
        session.reload()
        session.open(77)
        runCurrent()
        assertFalse(session.state.value.loading)
        assertEquals(1, attempts)
        assertTrue(session.state.value.error.orEmpty().isNotBlank())
        session.reload()
        assertNull(session.state.value.error)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(session.back())
        assertFalse(session.back())
    }

    @Test fun `only values the watch can take are sent`() {
        val weight = Kind.Number(74, 20, 200, "kg")
        assertEquals(WatchChange.Number(80), typedChange(weight, " 80 "))
        listOf("", "19", "201", "7,5").forEach { assertNull(typedChange(weight, it), it) }
        assertEquals(WatchChange.Text("Běh"), typedChange(Kind.Text(3), "Běh"))
        assertNull(typedChange(Kind.Text(3), "Běhy"))
        assertNull(typedChange(Kind.Height(180, 0), "0"))
    }

    @Test fun `an old battery reading says when it was`() {
        val now = 1_798_831_200_000L
        assertEquals("Baterie 78 %", batteryLine(WatchBattery(78, now - 60_000), now))
        assertTrue(batteryLine(WatchBattery(78, now - 20 * 3_600_000L), now).startsWith("Baterie 78 % ("))
    }
}
