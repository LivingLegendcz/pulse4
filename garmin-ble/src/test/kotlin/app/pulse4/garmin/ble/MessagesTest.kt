package app.pulse4.garmin.ble

import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessagesTest {
    @Test fun `multilink management round trip`() {
        val all = listOf(
            MlMgmt.RegisterRequest(0x1122334455667788, MlService.GFDI.code),
            MlMgmt.RegisterRequest(7, MlService.GFDI.code, reliable = true),
            MlMgmt.RegisterResponse(42, MlService.GFDI.code, 0, 3, 0),
            MlMgmt.CloseAllRequest(42),
            MlMgmt.CloseAllResponse(42, 0),
            MlMgmt.CloseHandleRequest(42, 1, 3),
            MlMgmt.CloseHandleResponse(42, 1, 3, 0),
        )
        for (m in all) assertEquals(m, MultiLink.decodeMgmt(MultiLink.encode(m)))
        // Bajtová podoba registrace: handle 0, typ 0, ID klienta LE, služba LE, bajt spolehlivosti.
        assertEquals("00" + "00" + "8877665544332211" + "0100" + "00", MultiLink.encode(all[0]).toHex())
    }

    @Test fun `split prefixes every packet with handle and respects mtu`() {
        val data = ByteArray(50) { it.toByte() }
        val packets = MultiLink.split(3, data, 20)
        assertTrue(packets.all { it.size <= 20 && it[0].toInt() == 3 })
        assertContentEquals(data, packets.fold(ByteArray(0)) { acc, p -> acc + p.copyOfRange(1, p.size) })
    }

    @Test fun `device information round trip`() {
        val info = DeviceInformation(150, 3990, 3_456_789_012L, 1712, 375, "FR 265", "Forerunner 265", "006-B3990-00")
        assertEquals(info, DeviceInformation.parse(GfdiCodec.decode(GfdiCodec.encode(info.toMessage()))))
        assertEquals("17.12", info.softwareVersionLabel)
    }

    @Test fun `host information is an ack of device information`() {
        val r = GfdiResponse.parse(HostInformation().toResponse())
        assertEquals(GfdiId.DEVICE_INFORMATION, r.requestId)
        assertTrue(r.ack)
    }

    @Test fun `directory entries round trip and ledger key is stable`() {
        val e = DirectoryEntry(7, 128, 32, 12, 0, 0, 4321, 1_100_000_000)
        val parsed = DirectoryEntry.parseAll(DirectoryEntry.encodeAll(listOf(e, e.copy(fileIndex = 8))))
        assertEquals(listOf(e, e.copy(fileIndex = 8)), parsed)
        assertEquals(FitFileTypes.Kind.MONITORING, e.kind)
        assertEquals(e.ledgerKey, e.copy(fileIndex = 99).ledgerKey)
        assertEquals(GarminTime.toEpochMs(1_100_000_000), e.dateEpochMs)
    }

    @Test fun `garmin epoch`() {
        assertEquals(631_065_600_000L, GarminTime.toEpochMs(0))
        assertEquals(1_000L, GarminTime.fromEpochMs(GarminTime.toEpochMs(1_000L)))
    }

    @Test fun `current time response carries offset and dst transitions`() {
        val zone = ZoneId.of("Europe/Prague")
        val now = LocalDateTime.of(2026, 12, 12, 21, 0).atZone(zone).toInstant().toEpochMilli()
        val r = GfdiResponse.parse(CurrentTimeRequest(77).response(now, zone))
        assertEquals(GfdiId.CURRENT_TIME_REQUEST, r.requestId)
        val rd = LeReader(r.extra)
        assertEquals(77, rd.u32())
        assertEquals(GarminTime.fromEpochMs(now), rd.u32())
        assertEquals(3600, rd.s32())
        val afterNext = GarminTime.toEpochMs(rd.u32())
        val next = GarminTime.toEpochMs(rd.u32())
        // Nejbližší přechod (začátek letního času 28. 3. 2027) je poslední pole, ten po něm (31. 10.) předposlední.
        assertEquals(LocalDateTime.of(2027, 3, 28, 1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli(), next)
        assertEquals(LocalDateTime.of(2027, 10, 31, 1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli(), afterNext)
    }

    @Test fun `current time response in summer keeps the reference order of transitions`() {
        // V létě je nejbližší přechod konec letního času (25. 10. 2026) a ten po něm jeho další začátek (28. 3. 2027).
        val zone = ZoneId.of("Europe/Prague")
        val now = LocalDateTime.of(2026, 7, 1, 12, 0).atZone(zone).toInstant().toEpochMilli()
        val rd = LeReader(GfdiResponse.parse(CurrentTimeRequest(1).response(now, zone)).extra)
        rd.u32(); rd.u32()
        assertEquals(7200, rd.s32())
        assertEquals(LocalDateTime.of(2027, 3, 28, 1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli(), GarminTime.toEpochMs(rd.u32()))
        assertEquals(LocalDateTime.of(2026, 10, 25, 1, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli(), GarminTime.toEpochMs(rd.u32()))
    }

    @Test fun `current time without dst sends zeros`() {
        val r = GfdiResponse.parse(CurrentTimeRequest(1).response(1_800_000_000_000, ZoneId.of("UTC")))
        val rd = LeReader(r.extra)
        rd.u32(); rd.u32()
        assertEquals(0, rd.s32())
        assertEquals(0, rd.u32())
        assertEquals(0, rd.u32())
    }

    @Test fun `configuration bits`() {
        val c = Configuration.host()
        for (b in HostCapabilities.SYNC_AND_TIME.bits) assertTrue(c.has(b))
        assertEquals(c, Configuration.parse(c.toMessage()))
    }

    @Test fun `synchronization request mask`() {
        val msg = GfdiMessage(GfdiId.SYNCHRONIZATION, LeWriter().u8(0).u8(8).u64(0x22).toByteArray())
        val req = SynchronizationRequest.parse(msg)
        assertEquals(0x22, req.bitmask)
        assertTrue(req.wantsSync)
    }

    @Test fun `gatt transport recognition`() {
        assertEquals(GarminGatt.Transport.V2_MULTILINK, GarminGatt.transportOf(listOf(GarminGatt.SERVICE_V2)))
        assertEquals(GarminGatt.Transport.V1_UNSUPPORTED, GarminGatt.transportOf(listOf(GarminGatt.SERVICE_V1)))
        assertEquals(GarminGatt.Transport.NOT_GARMIN, GarminGatt.transportOf(emptyList()))
    }

    @Test fun `message names`() {
        assertEquals("DEVICE_INFORMATION", GfdiId.name(5024))
        assertEquals("UNKNOWN_4999", GfdiId.name(4999))
    }

    @Test fun `watch clock follows the phone zone at the moment of the request unless a zone is pinned`() {
        val original = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Prague"))
            val config = GfdiSessionConfig(clientId = 1)
            assertEquals("Europe/Prague", config.watchZone().id)
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
            assertEquals("America/New_York", config.watchZone().id)
            assertEquals("Asia/Tokyo", GfdiSessionConfig(clientId = 1, zone = ZoneId.of("Asia/Tokyo")).watchZone().id)
        } finally {
            java.util.TimeZone.setDefault(original)
        }
    }
}
