package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import app.pulse4.garmin.ble.tools.GfdiLogRecorder
import java.io.StringWriter
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Trvalé spojení ([GarminDirectSync.stay]) proti simulátoru: upozornění, hledání a stahování v jedné relaci. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchCompanionTest {
    private val zone = ZoneId.of("Europe/Prague")

    /** Žádosti zachycené z fenixu 7 vedle Garmin Connect (2026-12-26), bez příkazu a id: náhled a celý text. */
    private val preview = "0005012b00022b0003530081000004".hexToBytes()
    private val full = "01960002960003bc027f14050104".hexToBytes()

    private val now = FitFixtures.night * 1000L
    private val happened = ArrayList<String>()
    private val events = object : WatchEvents {
        override fun dismissed(id: Long) { happened += "smazáno $id" }
        override fun findPhone(seconds: Int?) { happened += "telefon $seconds" }
    }
    private val log = StringWriter()
    private val recorder = GfdiLogRecorder(log) { 0L }
    private val services = WatchServices(events, "Smazat", recorder, { zone }, { now })
    private val syncNow = Channel<Unit>(Channel.CONFLATED)
    private val uploads = Channel<UploadJob>(1)
    private val syncs = ArrayList<Result<GarminDirectResult>>()

    private val sink = object : GarminDataSink {
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun observations(items: List<MetricObservation>) = Unit
    }

    private fun watch(query: ByteArray = preview, reliable: Boolean = false, files: Int = 1, protobuf: (ByteArray) -> ByteArray? = { null }) = FakeGarminWatch(
        List(files) { FakeGarminWatch.SimFile(128, 32, it + 1, FitFixtures.night, FitFixtures.monitoring()) },
        notificationQuery = query,
        reliableTransport = reliable,
        protobuf = protobuf,
    )

    private fun TestScope.stay(w: FakeGarminWatch): Job = backgroundScope.launch {
        val config = GfdiSessionConfig(clientId = 99, zone = zone, hostCapabilities = HostCapabilities.COMPANION)
        GarminDirectSync(w, config, InMemorySyncLedger(), sink, "acc", recorder)
            .stay(services, { FileSyncOptions() }, syncNow, uploads, {}, { syncs += it })
    }.also { settle() }

    private fun TestScope.settle() {
        advanceTimeBy(5_000)
        runCurrent()
    }

    private fun note(text: String, id: Long = 0x1419) =
        WatchNotification(id, "org.example.mail", "Žluťoučký kůň", text, now, app = "Pošta", category = WatchCategory.EMAIL)

    private fun FakeGarminWatch.updates() = received.filter { it.id == GfdiId.NOTIFICATION_UPDATE }.map { it.payload.toHex() }

    private fun FakeGarminWatch.fields(): Map<Int, ByteArray> {
        val r = LeReader(notificationContent, 5)
        return buildMap { while (r.remaining > 0) put(r.u8(), r.bytes(r.u16())) }
    }

    @Test fun `notification is announced and its content goes out as the watch asked, on both transports`() = runTest {
        for (reliable in listOf(false, true)) {
            val short = watch(reliable = reliable)
            val job = stay(short)
            services.post(note("č".repeat(100), id = if (reliable) 2 else 1))
            settle()
            val fields = short.fields()
            assertEquals(listOf(0, 5, 1, 2, 3, 129, 4), fields.keys.toList(), "délka zprávy jde poslední")
            assertEquals("Žluťoučký kůň", fields.getValue(1).decodeToString())
            assertEquals("Pošta", fields.getValue(2).decodeToString())
            assertEquals("č".repeat(41), fields.getValue(3).decodeToString(), "83 bajtů se zkrátí na hranici znaku")
            assertEquals("100", fields.getValue(4).decodeToString())
            assertEquals(emptyList(), short.violations)
            job.cancel()
        }

        val long = watch(full)
        stay(long)
        services.post(note("x".repeat(650), id = 3))
        settle()
        assertTrue(long.notificationContent.size > 650, "dlouhý text jde po částech")
        assertEquals("01" + "62" + "04" + "06" + "Smazat".toByteArray().toHex(), long.fields().getValue(127).toHex())
        assertEquals(emptyList(), long.violations)
        assertFalse(log.toString().contains("x".repeat(20).toByteArray().toHex()), "text upozornění nesmí do záznamu provozu")
    }

    @Test fun `deleting works both ways and an unchanged notification does not ring twice`() = runTest {
        val w = watch()
        stay(w)
        services.post(note("a"))
        settle()
        services.post(note("a"))
        settle()
        assertEquals(listOf("00120601" + "19140000" + "02"), w.updates())
        services.post(note("b"))
        settle()
        services.remove(0x1419)
        settle()
        assertEquals(listOf("01120601" + "19140000" + "02", "02120000" + "19140000" + "02"), w.updates().drop(1))

        services.post(note("c", id = 7))
        settle()
        w.pushUnsolicited(GfdiMessage(GfdiId.NOTIFICATION_CONTROL, "80070000006200".hexToBytes()))
        settle()
        assertEquals(listOf("smazáno 7"), happened)
        assertEquals("02120000" + "07000000" + "02", w.updates().last())

        // Zbytek z doby před restartem aplikace: na dotaz přijde odvolání, ne prázdný obsah.
        w.pushUnsolicited(GfdiMessage(GfdiId.NOTIFICATION_CONTROL, "0009000000".hexToBytes() + preview))
        settle()
        assertEquals("02120000" + "09000000" + "02", w.updates().last())
        assertEquals(emptyList(), w.violations)
    }

    @Test fun `what changed out of range is delivered after the return, but not what is long over`() = runTest {
        services.post(note("staré", id = 1).copy(timeMs = now - 3_600_000))
        services.post(note("zavřené", id = 2))
        services.remove(2)
        services.remove(3)
        services.post(note("nové", id = 4))
        val w = watch()
        stay(w)
        assertEquals(listOf("02120000" + "03000000" + "02", "00120601" + "04000000" + "02"), w.updates())
    }

    @Test fun `finding works in both directions`() = runTest {
        val w = watch { "620412020864".hexToBytes() }
        stay(w)
        w.pushUnsolicited(GfdiMessage(GfdiId.FIND_MY_PHONE_REQUEST, byteArrayOf(30)))
        w.pushUnsolicited(GfdiMessage(GfdiId.FIND_MY_PHONE_CANCEL, ByteArray(0)))
        settle()
        assertEquals(listOf("telefon 30", "telefon null"), happened)

        suspend fun ring() = services.control.ring { happened += "hodinky zvoní" }
        val ringing = launch { ring() }
        settle()
        w.pushUnsolicited(ProtobufPacket(5, 0, 4, "62021a00".hexToBytes()).toMessage())
        settle()
        assertTrue(ringing.isCompleted, "uživatel hodinky našel a utišil je na nich")
        val answer = w.received.last { it.id == GfdiId.RESPONSE }.payload.toHex()
        assertEquals("b313" + "00" + "0500" + "00000000" + "0000", answer)

        val again = launch { ring() }
        settle()
        again.cancel()
        settle()
        assertEquals(listOf("hodinky zvoní", "hodinky zvoní"), happened.drop(2))
        val sent = w.received.filter { it.id == GfdiId.PROTOBUF_REQUEST }.map { ProtobufPacket.parseOrNull(it)!!.payload.toHex() }
        assertEquals(listOf("62040a02083c", "62040a02083c", "62021a00"), sent)
        assertEquals(emptyList(), w.violations)
    }

    @Test fun `files come after linking, on request and when the watch announces them, and the end of the link ends it`() = runTest {
        val w = watch()
        val job = stay(w)
        assertEquals(1, syncs.single().getOrThrow().files.downloaded)
        syncNow.trySend(Unit)
        settle()
        assertEquals(2, syncs.size)
        val announce = GfdiMessage(GfdiId.SYNCHRONIZATION, "00080200000000000000".hexToBytes())
        repeat(20) { w.pushUnsolicited(announce) }
        settle()
        assertEquals(2, syncs.size, "ohlášení hodinek počká na odstup")
        advanceTimeBy(6 * 60_000L)
        runCurrent()
        assertEquals(3, syncs.size)
        // fenix 7 hlásí nový soubor protobufem služby 43; jiné zprávy téže služby (5: soubor předán) stažení nespustí.
        advanceTimeBy(6 * 60_000L)
        w.pushUnsolicited(ProtobufPacket(6, 0, 5, "da02022a00".hexToBytes()).toMessage())
        settle()
        assertEquals(3, syncs.size)
        w.pushUnsolicited(ProtobufPacket(7, 0, 5, "da02026200".hexToBytes()).toMessage())
        settle()
        assertEquals(4, syncs.size)
        w.disconnect()
        settle()
        assertTrue(job.isCompleted)
    }

    @Test fun `a workout goes over the open link between downloads and a broken link is reported`() = runTest {
        val w = watch(reliable = true)
        stay(w)
        val files = listOf(WatchUpload(WatchUpload.SCHEDULE, ByteArray(300) { it.toByte() }), WatchUpload(WatchUpload.WORKOUT, ByteArray(900) { 7 }))
        val sent = UploadJob(files).also { uploads.trySend(it) }
        settle()
        sent.done.await()
        assertEquals(files.map { it.subType to it.bytes.toHex() }, w.uploaded.map { (type, data) -> type to data.toHex() })
        assertEquals(1, syncs.size, "zápis nespustí stahování")
        syncNow.trySend(Unit)
        settle()
        assertEquals(2, syncs.size)
        assertEquals(emptyList(), w.violations)

        val lost = UploadJob(List(20) { files.last() }).also { uploads.trySend(it) }
        advanceTimeBy(1_000)
        w.disconnect()
        settle()
        assertFailsWith<GarminProtocolException> { lost.done.await() }
    }
}
