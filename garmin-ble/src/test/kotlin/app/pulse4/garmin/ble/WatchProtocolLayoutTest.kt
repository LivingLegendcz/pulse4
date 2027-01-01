package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.runTest

/**
 * Bajtová podoba zpráv telefonu proti rozložením, která skutečným hodinkám posílá Gadgetbridge 0.83
 * (`CommunicatorV2`, `messages/…`). Očekávané bajty jsou tu vypsané ručně podle těch rozložení, ne složené
 * kódem klienta, takže test nepotvrzuje klienta jeho vlastními předpoklady.
 */
class WatchProtocolLayoutTest {
    private val zone = ZoneId.of("Europe/Prague")

    // ---- správa kanálů (CommunicatorV2.registerService / closeAllServices) ----

    @Test fun `register request has the 13-byte layout with the reliability byte`() {
        // 00 | typ 00 | ID klienta u64 LE | služba u16 LE (GFDI = 1) | spolehlivý ? 2 : 0
        assertEquals("00" + "00" + "0200000000000000" + "0100" + "00", MultiLink.encode(MlMgmt.RegisterRequest(2L, MlService.GFDI.code)).toHex())
        assertEquals("00" + "00" + "0200000000000000" + "0100" + "02", MultiLink.encode(MlMgmt.RegisterRequest(2L, 1, reliable = true)).toHex())
    }

    @Test fun `close all request has the 13-byte layout`() {
        // 00 | typ 05 | ID klienta u64 LE | 0000 | 00
        assertEquals("00" + "05" + "0200000000000000" + "0000" + "00", MultiLink.encode(MlMgmt.CloseAllRequest(2L)).toHex())
    }

    @Test fun `close handle request carries the handle in the last byte`() {
        assertEquals("00" + "02" + "0200000000000000" + "0100" + "07", MultiLink.encode(MlMgmt.CloseHandleRequest(2L, 1, 7)).toHex())
    }

    @Test fun `gatt characteristic pairs cover 2810 to 2814 with the write side sixteen higher`() {
        assertEquals(
            (0..4).map { "6a4e281$it-667b-11e3-949a-0800200c9a66" to "6a4e282$it-667b-11e3-949a-0800200c9a66" },
            GarminGatt.V2_PAIRS.map { it.first.toString() to it.second.toString() },
        )
        assertEquals(GarminGatt.RX_NOTIFY_V2 to GarminGatt.TX_WRITE_V2, GarminGatt.V2_PAIRS.first())
    }

    // ---- zprávy GFDI (data za hlavičkou délka + číslo zprávy) ----

    @Test fun `host capabilities advertise sync and time support, not notifications or LiveTrack`() {
        val host = Configuration.host()
        for (bit in listOf(0, 3, 4, 5, 71)) assertTrue(host.has(bit), "schopnost $bit chybí")
        // 6 GNCS (notifikace telefonu), 14 stahování ciferníků Connect IQ, 22 LiveTrack: pulse4 nic z toho neumí.
        for (bit in listOf(6, 14, 22)) assertFalse(host.has(bit), "schopnost $bit se hlásí, ačkoli ji pulse4 nemá")
        // délka u8 = 13, potom maska: bity 0, 3, 4, 5 v prvním bajtu, bit 71 v devátém.
        assertEquals("0d" + "39" + "00".repeat(7) + "80" + "00".repeat(4), host.toMessage().payload.toHex())
        // Trvalé spojení navíc upozornění (6), hledání telefonu (8) i hodinek (9) a nastavení hodinek (92).
        assertEquals("0d" + "79" + "03" + "00".repeat(6) + "80" + "0000" + "10" + "00", Configuration.host(HostCapabilities.COMPANION).toMessage().payload.toHex())
    }

    @Test fun `host information mirrors the protocol generation of the watch in the flags byte`() {
        val host = HostInformation(bluetoothName = "p", manufacturer = "m", model = "d")
        // RESPONSE: 5024 u16 | ACK | protokol 150 | produkt −1 | jednotka −1 | software 7791 | max. paket −1 | 3 řetězce | příznaky
        val fixed = "a013" + "00" + "9600" + "ffff" + "ffffffff" + "6f1e" + "ffff" + "0170" + "016d" + "0164"
        assertEquals(fixed + "01", host.toResponse(watchProtocolVersion = 150).payload.toHex())
        assertEquals(fixed + "00", host.toResponse(watchProtocolVersion = 211).payload.toHex())
    }

    @Test fun `auth negotiation is accepted with an echo of the request`() {
        // žádost: neznámý bajt 03 | příznaky 11000000 → odpověď: 5101 u16 | ACK 00 | výsledek 00 | 03 | 11000000
        val request = GfdiMessage(GfdiId.AUTH_NEGOTIATION, byteArrayOf(3, 0x11, 0, 0, 0))
        assertEquals("ed13" + "00" + "00" + "03" + "11000000", AuthNegotiation.parse(request).ackResponse().payload.toHex())
    }

    @Test fun `system events are a code and a one-byte value`() {
        assertEquals("1000", SystemEvent.TIME_UPDATED.toMessage().payload.toHex())
        assertEquals("0800", SystemEvent.SYNC_READY.toMessage().payload.toHex())
        assertEquals("0000", SystemEvent.SYNC_COMPLETE.toMessage().payload.toHex())
    }

    @Test fun `supported file types request is empty and its answer is read`() {
        assertEquals(GfdiId.SUPPORTED_FILE_TYPES_REQUEST, SupportedFileTypes.request().id)
        assertEquals(0, SupportedFileTypes.request().payload.size)
        // ACK | počet 2 | (128, 4, "ACT") | (128, 32, "MON")
        val extra = byteArrayOf(2, 128.toByte(), 4, 3) + "ACT".toByteArray() + byteArrayOf(128.toByte(), 32, 3) + "MON".toByteArray()
        assertEquals(
            listOf(SupportedFileType(128, 4, "ACT"), SupportedFileType(128, 32, "MON")),
            SupportedFileTypes.parse(GfdiResponse.ack(GfdiId.SUPPORTED_FILE_TYPES_REQUEST, extra)),
        )
        assertTrue(SupportedFileTypes.parse(GfdiResponse.status(GfdiId.SUPPORTED_FILE_TYPES_REQUEST, GfdiStatus.UNSUPPORTED)).isEmpty())
    }

    @Test fun `current time answer is reference, time, offset, transition after next, next transition`() {
        val now = LocalDateTime.of(2026, 12, 12, 21, 0).atZone(zone).toInstant().toEpochMilli()
        val payload = CurrentTimeRequest(0x2A).response(now, zone).payload.toHex()
        fun le32(v: Long) = (0 until 4).joinToString("") { "%02x".format((v shr (8 * it)) and 0xFF) }
        val garminNow = now / 1000 - 631_065_600L
        val march = LocalDateTime.of(2027, 3, 28, 1, 0).atZone(ZoneId.of("UTC")).toEpochSecond() - 631_065_600L
        val october = LocalDateTime.of(2027, 10, 31, 1, 0).atZone(ZoneId.of("UTC")).toEpochSecond() - 631_065_600L
        assertEquals("bc13" + "00" + "2a000000" + le32(garminNow) + "100e0000" + le32(october) + le32(march), payload)
    }

    @Test fun `download request, transfer acknowledgement and archive flag keep their layouts`() {
        // index u16 | posun u32 | typ (1 = nový) | CRC semínko u16 | velikost u32
        assertEquals("0700" + "00000000" + "01" + "0000" + "00000000", DownloadRequest(7).toMessage().payload.toHex())
        // 5004 u16 | ACK | stav přenosu | posun u32
        assertEquals("8c13" + "00" + "00" + "c8000000", FileTransferData.ack(200).payload.toHex())
        // index u16 | příznaky (archivace = bit 4)
        assertEquals("0700" + "10", SetFileFlags(7, SetFileFlags.ARCHIVE).toMessage().payload.toHex())
    }

    // ---- celá relace proti přísnému simulátoru ----

    private class NoSink : GarminDataSink {
        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) = Unit
        override suspend fun observations(items: List<MetricObservation>) = Unit
    }

    private fun watch(reliable: Boolean = false, auth: Boolean = false, unknown: Boolean = false, protocol: Int = 150) = FakeGarminWatch(
        files = listOf(FakeGarminWatch.SimFile(128, 32, 1, FitFixtures.night + 36000, FitFixtures.monitoring())),
        device = DeviceInformation(protocol, 3990, 3_456_789_012L, 1712, 375, "Forerunner 265", "Forerunner 265", "006-B3990-00"),
        reliableTransport = reliable,
        requireAuthNegotiation = auth,
        sendUnknownMessage = unknown,
    )

    @Test fun `whole sync speaks the layouts the watch expects`() = runTest {
        for (protocol in listOf(150, 211)) {
            val w = watch(reliable = true, auth = true, protocol = protocol)
            val r = GarminDirectSync(w, GfdiSessionConfig(clientId = 2, zone = zone, firstPairing = true), InMemorySyncLedger(), NoSink(), "acc").run()
            assertEquals(1, r.files.downloaded)
            assertEquals(emptyList(), w.violations, "protokol $protocol")
            assertTrue(w.hostAckedDeviceInfo && w.hostAckedAuthNegotiation)
            assertTrue(w.timeUpdatedAnnounced, "bez TIME_UPDATED si hodinky o čas neřeknou")
            assertTrue(w.supportedFileTypesAsked)
            assertFalse(w.reliableRequested)
            val caps = Configuration(assertNotNull(w.hostCapabilities))
            assertTrue(caps.has(3) && caps.has(71) && !caps.has(6))
        }
    }

    @Test fun `supported file types of the watch are reported after the handshake`() = runTest {
        val s = GfdiSession(watch(), GfdiSessionConfig(clientId = 2, zone = zone))
        s.start(backgroundScope)
        assertEquals(listOf(SupportedFileType(128, 4, "ACTIVITY"), SupportedFileType(128, 32, "MONITOR")), s.connect().supportedFileTypes)
        s.stop()
    }

    @Test fun `message the phone does not know is answered as unsupported and the sync goes on`() = runTest {
        val w = watch(unknown = true)
        val r = GarminDirectSync(w, GfdiSessionConfig(clientId = 2, zone = zone), InMemorySyncLedger(), NoSink(), "acc").run()
        assertEquals(1, r.files.downloaded)
        assertTrue(w.hostRejectedUnknownMessage, "hodinky čekají na odpověď i u zprávy, kterou telefon nezná")
        assertEquals(emptyList(), w.violations)
    }

    @Test fun `strict watch ignores a register request of the old 12-byte layout`() = runTest {
        val w = watch()
        w.write(MultiLink.encode(MlMgmt.RegisterRequest(2L, MlService.GFDI.code)).copyOf(12))
        assertEquals(1, w.violations.size)
        assertTrue(w.incoming.tryReceive().isFailure, "na vadnou žádost hodinky neodpovídají")
    }

    // ---- hodinky, které mlčí ----

    /** Hodinky, které zápisy přijmou a nikdy neodpoví (např. firmware, který žádost o registraci zahodí). */
    private class SilentLink : GattLink {
        override val maxWriteSize = 20
        override suspend fun write(packet: ByteArray) = Unit
        override val incoming: ReceiveChannel<ByteArray> = Channel(Channel.UNLIMITED)
    }

    @Test fun `watch that never answers the register request ends the sync with a protocol error, not a cancellation`() = runTest {
        val sync = GarminDirectSync(SilentLink(), GfdiSessionConfig(clientId = 7, zone = zone, handshakeTimeoutMs = 1_000), InMemorySyncLedger(), NoSink(), "acc")
        val error = runCatching { sync.run() }.exceptionOrNull()
        assertNotNull(error, "mlčící hodinky musí synchronizaci ukončit chybou")
        assertTrue(error !is CancellationException, "vypršení nesmí vypadat jako zrušení volajícím: ${error::class.simpleName}")
        assertIs<GarminProtocolException>(error)
        assertTrue(error.message!!.contains("registraci"), error.message)
    }

    @Test fun `watch that disconnects during registration ends the sync with a protocol error`() = runTest {
        val link = SilentLink()
        (link.incoming as Channel<ByteArray>).close()
        val sync = GarminDirectSync(link, GfdiSessionConfig(clientId = 7, zone = zone, handshakeTimeoutMs = 1_000), InMemorySyncLedger(), NoSink(), "acc")
        assertIs<GarminProtocolException>(runCatching { sync.run() }.exceptionOrNull())
    }
}
