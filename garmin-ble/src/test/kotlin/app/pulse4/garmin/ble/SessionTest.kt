package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import app.pulse4.garmin.ble.tools.CaptureDecoder
import app.pulse4.garmin.ble.tools.GfdiLogRecorder
import java.io.StringWriter
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SessionTest {
    private val zone = ZoneId.of("Europe/Prague")

    private fun watch(corrupt: Int? = null, mtu: Int = 20) = FakeGarminWatch(
        files = listOf(
            FakeGarminWatch.SimFile(128, 49, 1, FitFixtures.night + 6000, FitFixtures.sleep()),
            FakeGarminWatch.SimFile(128, 68, 2, FitFixtures.night + 30000, FitFixtures.hrv()),
            FakeGarminWatch.SimFile(128, 32, 3, FitFixtures.night + 36000, FitFixtures.monitoring()),
            FakeGarminWatch.SimFile(128, 4, 4, FitFixtures.night + 37000, FitFixtures.activity()),
            FakeGarminWatch.SimFile(128, 2, 5, FitFixtures.night, ByteArray(40) { 1 }), // nastavení: přeskočit
        ),
        maxWriteSize = mtu,
        chunkSize = 200,
        corruptChunkOnce = corrupt,
    )

    private class MemorySink : GarminDataSink {
        val obs = ArrayList<MetricObservation>()
        val activities = ArrayList<ByteArray>()
        val raw = ArrayList<DirectoryEntry>()
        override suspend fun rawFile(entry: DirectoryEntry, bytes: ByteArray) { raw += entry }
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) { activities += bytes }
        override suspend fun observations(items: List<MetricObservation>) { obs += items }
    }

    @Test fun `handshake registers gfdi, acks device info and answers time request`() = runTest {
        val w = watch()
        val s = GfdiSession(w, GfdiSessionConfig(clientId = 99, zone = zone), clock = { 1_797_100_000_000L })
        s.start(backgroundScope)
        val c = s.connect()
        assertEquals("Forerunner 265", c.device.deviceName)
        assertTrue(w.closedAll)
        assertTrue(w.hostAckedDeviceInfo)
        // SYNC_READY → hodinky požádají o čas a ohlásí synchronizaci; obojí relace vyřídí sama.
        s.expect { it.id == GfdiId.SYNCHRONIZATION }
        assertTrue(s.syncRequested)
        val timeResp = w.received.map { it }.filter { it.id == GfdiId.RESPONSE }.map { GfdiResponse.parse(it) }
            .single { it.requestId == GfdiId.CURRENT_TIME_REQUEST }
        assertEquals(42L, LeReader(timeResp.extra).u32())
        assertEquals(emptyList(), w.violations)
        s.stop()
    }

    private suspend fun kotlinx.coroutines.test.TestScope.notify(w: FakeGarminWatch, text: String, capabilities: HostCapabilities = HostCapabilities.NOTIFICATIONS): NotificationOutcome {
        val s = GfdiSession(w, GfdiSessionConfig(clientId = 99, zone = zone, hostCapabilities = capabilities))
        s.start(backgroundScope)
        s.connect()
        return NotificationSender(s, zone = zone).send(WatchNotification(0x1419, "app.pulse4", "Žluťoučký kůň", text, FitFixtures.night * 1000L), insist = capabilities == HostCapabilities.EVERYTHING).also { s.stop() }
    }

    @Test fun `notification is announced and its content goes out as the watch asked`() = runTest {
        // Žádosti zachycené z fenixu 7 vedle Garmin Connect (2026-12-26), bez příkazu a id: náhled a celý text.
        val preview = FakeGarminWatch(emptyList(), notificationQuery = "0005012b00022b0003530081000004".hexToBytes())
        assertEquals(NotificationOutcome.FETCHED, notify(preview, "č".repeat(100)))
        val r = LeReader(preview.notificationContent, 5)
        val fields = buildMap { while (r.remaining > 0) put(r.u8(), r.bytes(r.u16()).decodeToString()) }
        assertEquals(listOf(0, 5, 1, 2, 3, 129, 4), fields.keys.toList(), "délka zprávy jde poslední")
        assertEquals("Žluťoučký kůň", fields[1])
        assertEquals("č".repeat(41), fields[3], "83 bajtů se zkrátí na hranici znaku")
        assertEquals("100", fields[4])
        assertEquals(emptyList(), preview.violations)

        val full = FakeGarminWatch(emptyList(), notificationQuery = "01960002960003bc027f14050104".hexToBytes())
        assertEquals(NotificationOutcome.FETCHED, notify(full, "x".repeat(650)))
        assertTrue(full.notificationContent.size > 650, "dlouhý text jde po částech")
        assertEquals(emptyList(), full.violations)
        assertEquals(NotificationOutcome.REFUSED, notify(FakeGarminWatch(emptyList()), "x", HostCapabilities.EVERYTHING))

        // Fenix 7 vedle Garmin Connect (2026-12-27): odběr nechal vypnutý, ohlášení potvrdil a zahodil.
        fun picky() = FakeGarminWatch(emptyList(), notificationQuery = "0005".hexToBytes(), notificationsNeedAllCapabilities = true)
        val silent = picky()
        assertEquals(NotificationOutcome.NOT_SUBSCRIBED, notify(silent, "x"))
        assertTrue(silent.received.none { it.id == GfdiId.NOTIFICATION_UPDATE }, "bez odběru se nic neposílá")
        assertEquals(NotificationOutcome.FETCHED, notify(picky(), "x", HostCapabilities.EVERYTHING))
    }

    @Test fun `full sync downloads new files, parses health data and imports activity`() = runTest {
        val w = watch()
        val ledger = InMemorySyncLedger()
        val sink = MemorySink()
        val r = GarminDirectSync(w, GfdiSessionConfig(clientId = 1, zone = zone), ledger, sink, "acc").run()
        assertEquals(5, r.files.directorySize)
        assertEquals(4, r.files.downloaded)
        assertEquals(1, r.files.skippedFiltered)
        assertTrue(r.files.failed.isEmpty())
        assertEquals(1, r.activities)
        assertEquals(1, sink.activities.size)
        assertEquals(4, sink.raw.size)
        val types = sink.obs.map { it.type }.toSet()
        for (t in listOf(MetricType.SLEEP_DURATION, MetricType.SLEEP_SCORE, MetricType.HRV, MetricType.STEPS, MetricType.HEART_RATE, MetricType.RESTING_HEART_RATE, MetricType.STRESS)) {
            assertTrue(t in types, "chybí $t")
        }
        assertEquals(48.0, sink.obs.single { it.type == MetricType.HRV }.value)
        assertTrue(sink.obs.all { it.origin?.substringBefore('|') == "Forerunner 265 #3456789012" })
        // Hodinky dostaly SYNC_COMPLETE.
        assertTrue(w.received.any { it.id == GfdiId.SYSTEM_EVENT && it.payload[0].toInt() == SystemEvent.SYNC_COMPLETE.code })
        assertEquals(emptyList(), w.violations)
    }

    @Test fun `second sync skips already synced files`() = runTest {
        val ledger = InMemorySyncLedger()
        GarminDirectSync(watch(), GfdiSessionConfig(clientId = 1, zone = zone), ledger, MemorySink(), "acc").run()
        val w2 = watch()
        val r2 = GarminDirectSync(w2, GfdiSessionConfig(clientId = 1, zone = zone), ledger, MemorySink(), "acc").run()
        assertEquals(0, r2.files.downloaded)
        assertEquals(4, r2.files.skippedAlreadySynced)
        assertEquals(1, w2.downloadsStarted) // jen adresář
    }

    @Test fun `corrupted chunk is re-requested and file still arrives intact`() = runTest {
        val sink = MemorySink()
        val r = GarminDirectSync(watch(corrupt = 2), GfdiSessionConfig(clientId = 1, zone = zone), InMemorySyncLedger(), sink, "acc").run()
        assertEquals(4, r.files.downloaded)
        assertTrue(r.unparsedFiles.isEmpty())
        assertEquals(82.0, sink.obs.single { it.type == MetricType.SLEEP_SCORE }.value)
    }

    @Test fun `large mtu works the same`() = runTest {
        val r = GarminDirectSync(watch(mtu = 244), GfdiSessionConfig(clientId = 1, zone = zone), InMemorySyncLedger(), MemorySink(), "acc").run()
        assertEquals(4, r.files.downloaded)
    }

    @Test fun `notBefore filter limits first sync`() = runTest {
        val opts = FileSyncOptions(notBeforeMs = GarminTime.toEpochMs(FitFixtures.night + 35000))
        val r = GarminDirectSync(watch(), GfdiSessionConfig(clientId = 1, zone = zone), InMemorySyncLedger(), MemorySink(), "acc").run(opts)
        assertEquals(2, r.files.downloaded)
    }

    @Test fun `flood of unsolicited messages ends the session instead of growing memory`() = runTest {
        val w = watch()
        val s = GfdiSession(w, GfdiSessionConfig(clientId = 7, zone = zone))
        s.start(backgroundScope)
        s.connect()
        // Odpověď, na kterou nikdo nečeká, jde do schránky; víc než MAX_INBOX = ukončení relace.
        w.pushUnsolicited(GfdiResponse.ack(GfdiId.SET_FILE_FLAG).toMessage(), GfdiSession.MAX_INBOX + 50)
        val e = assertFailsWith<GarminProtocolException> { s.expect(timeoutMs = 5_000) { it.id == GfdiId.DOWNLOAD_REQUEST } }
        assertTrue(e.message!!.contains("příliš mnoho"), e.message)
        s.stop()
    }

    @Test fun `gfdi held by garmin connect surfaces as channel busy with a note in the traffic log`() = runTest {
        val w = FakeGarminWatch(files = emptyList(), gfdiHeldByOtherClient = true)
        val log = StringWriter()
        val s = GfdiSession(w, GfdiSessionConfig(clientId = 9, zone = zone), GfdiLogRecorder(log) { 0L })
        s.start(backgroundScope)
        val e = assertFailsWith<GarminChannelBusyException> { s.connect() }
        assertEquals(MlService.GFDI.code, e.service)
        assertTrue(log.toString().contains("stav 3"), log.toString())
        s.stop()
    }

    @Test fun `register status names follow the public protocol description`() {
        assertEquals("drží ji jiná aplikace", MlRegisterStatus.describe(3))
        assertEquals("čeká na ověření", MlRegisterStatus.describe(2))
        assertEquals("neznámý stav", MlRegisterStatus.describe(42))
    }

    @Test fun `disconnect during handshake surfaces as protocol error`() = runTest {
        val w = watch()
        val s = GfdiSession(w, GfdiSessionConfig(clientId = 5, zone = zone, handshakeTimeoutMs = 1000))
        s.start(backgroundScope)
        w.disconnect()
        assertFailsWith<Exception> { s.connect() }
        s.stop()
    }

    @Test fun `recorded session decodes back into readable gfdi messages`() = runTest {
        val log = StringWriter()
        var t = 0L
        val rec = GfdiLogRecorder(log) { t++ }
        GarminDirectSync(watch(), GfdiSessionConfig(clientId = 1, zone = zone), InMemorySyncLedger(), MemorySink(), "acc", rec).run()
        val packets = GfdiLogRecorder.parse(log.toString())
        val out = StringBuilder()
        val stats = CaptureDecoder.decode(packets, out)
        assertEquals(0, stats.badFrames)
        assertTrue((stats.counts["DEVICE_INFORMATION"] ?: 0) >= 1)
        assertTrue((stats.counts["FILE_TRANSFER_DATA"] ?: 0) >= 5)
        assertTrue(out.contains("RegisterResponse"))
        assertTrue(log.toString().contains("NOTE GFDI handle=1"))
    }

    @Test fun `full sync over MLR with AUTH_NEGOTIATION succeeds and decodes cleanly`() = runTest {
        val w = FakeGarminWatch(
            files = listOf(
                FakeGarminWatch.SimFile(128, 49, 1, FitFixtures.night + 6000, FitFixtures.sleep()),
                FakeGarminWatch.SimFile(128, 68, 2, FitFixtures.night + 30000, FitFixtures.hrv()),
                FakeGarminWatch.SimFile(128, 32, 3, FitFixtures.night + 36000, FitFixtures.monitoring()),
            ),
            maxWriteSize = 20,
            chunkSize = 180,
            device = DeviceInformation(
                protocolVersion = 150, productNumber = 3906, unitId = 1_122_334_455L, softwareVersion = 1922,
                maxPacketSize = 375, bluetoothName = "fenix 7", deviceName = "fenix 7", deviceModel = "006-B3906-00",
            ),
            reliableTransport = true,
            requireAuthNegotiation = true,
        )
        val log = StringWriter()
        var t = 1000L
        val rec = GfdiLogRecorder(log) { t++ }
        val sink = MemorySink()
        val r = GarminDirectSync(w, GfdiSessionConfig(clientId = 77, zone = zone), InMemorySyncLedger(), sink, "acc", rec).run()
        assertEquals(3, r.files.downloaded)
        assertTrue(r.files.failed.isEmpty())
        assertTrue(w.hostAckedAuthNegotiation)
        assertEquals(emptyList(), w.violations)
        assertEquals(0, r.badFrames)
        assertTrue(log.toString().contains("transport=MLR"))

        val packets = GfdiLogRecorder.parse(log.toString())
        val decoded = StringBuilder()
        val stats = CaptureDecoder.decode(packets, decoded)
        assertEquals(0, stats.badFrames)
        assertTrue(decoded.contains("MLR-ACK"), decoded.toString())
        assertTrue((stats.counts["AUTH_NEGOTIATION"] ?: 0) == 1)
    }
}
