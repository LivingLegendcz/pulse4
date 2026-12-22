package app.pulse4.garmin.ble

import app.pulse4.garmin.ble.tools.BtSnoopReader
import app.pulse4.garmin.ble.tools.CaptureDecoder
import app.pulse4.garmin.ble.tools.Dir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Syntetický btsnoop (RFC 1761, datalink 1002 = H4) s ACL → L2CAP → ATT, jako ho vytvoří Android. */
class BtSnoopTest {
    private class Snoop {
        private val bos = ByteArrayOutputStream()
        private val out = DataOutputStream(bos)
        private var tsUs = 0x00dcddb30f2f8000L + 1_797_000_000_000_000L

        init {
            out.write("btsnoop\u0000".toByteArray(Charsets.ISO_8859_1))
            out.writeInt(1)
            out.writeInt(1002)
        }

        fun record(received: Boolean, h4: ByteArray) {
            out.writeInt(h4.size); out.writeInt(h4.size); out.writeInt(if (received) 1 else 0); out.writeInt(0)
            out.writeLong(tsUs); tsUs += 1000
            out.write(h4)
        }

        fun acl(received: Boolean, conn: Int, pb: Int, payload: ByteArray) {
            val hdr = conn or (pb shl 12)
            record(received, byteArrayOf(0x02, hdr.toByte(), (hdr ushr 8).toByte(), payload.size.toByte(), (payload.size ushr 8).toByte()) + payload)
        }

        fun att(received: Boolean, op: Int, handle: Int, value: ByteArray, fragmentAt: Int? = null) {
            val att = byteArrayOf(op.toByte(), handle.toByte(), (handle ushr 8).toByte()) + value
            val l2 = byteArrayOf(att.size.toByte(), (att.size ushr 8).toByte(), 4, 0) + att
            if (fragmentAt == null) acl(received, 0x40, 0, l2) else {
                acl(received, 0x40, 0, l2.copyOfRange(0, fragmentAt))
                acl(received, 0x40, 1, l2.copyOfRange(fragmentAt, l2.size))
            }
        }

        fun bytes(): ByteArray = bos.toByteArray()
    }

    @Test fun `extracts att writes and notifications including fragmented l2cap`() {
        val s = Snoop()
        val reg = MultiLink.encode(MlMgmt.RegisterRequest(7, MlService.GFDI.code))
        val regResp = MultiLink.encode(MlMgmt.RegisterResponse(7, 1, 0, 2, 0))
        val info = DeviceInformation(150, 3990, 1, 1712, 375, "a", "b", "c").toMessage()
        val wire = byteArrayOf(2) + GfdiCodec.toWire(info)
        s.att(false, 0x52, 0x0e, reg)
        s.record(true, byteArrayOf(0x04, 0x13, 0x00)) // HCI událost: ignorovat
        s.att(true, 0x1B, 0x10, regResp)
        s.att(true, 0x1B, 0x10, wire, fragmentAt = 9)
        s.att(false, 0x0A, 0x10, ByteArray(0)) // Read Request: ignorovat
        val packets = BtSnoopReader.read(s.bytes())
        assertEquals(3, packets.size)
        assertEquals(Dir.TX, packets[0].dir)
        assertEquals(0x0e, packets[0].attHandle)
        assertContentEquals(reg, packets[0].value)
        assertContentEquals(wire, packets[2].value)
        assertTrue(packets[0].tMs > 1_700_000_000_000L)

        val out = StringBuilder()
        val stats = CaptureDecoder.decode(packets, out)
        assertEquals(1, stats.counts["DEVICE_INFORMATION"])
        assertTrue(out.contains("RegisterRequest"))
        // Souhrn platí pro každý počet: dřív „3 paketů, 1 zpráv GFDI, 0 chybných rámců“.
        assertTrue(out.contains("\n# Souhrn: pakety: ${packets.size}, zprávy GFDI: 1, chybné rámce: 0\n"), out.toString().takeLast(200))
    }

    @Test fun `summary reads right for one two and many`() {
        for (n in listOf(0, 1, 2, 4, 5, 21)) {
            val line = CaptureDecoder.summaryLine(CaptureDecoder.Stats(packets = n, messages = n, badFrames = n))
            assertEquals("Souhrn: pakety: $n, zprávy GFDI: $n, chybné rámce: $n", line)
            // Žádný tvar, který platí jen pro některá čísla („1 paketů“, „2 zpráv“, „1 chybných rámců“).
            for (fixed in listOf("paketů", "zpráv GFDI", "chybných rámců")) assertTrue(fixed !in line, line)
        }
    }

    private fun Snoop.encryptionChange(enabled: Boolean, status: Int = 0) =
        record(true, byteArrayOf(0x04, 0x08, 0x04, status.toByte(), 0x40, 0x00, if (enabled) 1 else 0))

    @Test fun `security report confirms encryption before first garmin packet`() {
        val s = Snoop()
        s.encryptionChange(true)
        s.att(false, 0x52, 0x0e, MultiLink.encode(MlMgmt.RegisterRequest(7, MlService.GFDI.code)))
        val bytes = s.bytes()
        val events = BtSnoopReader.securityEvents(bytes)
        assertEquals(listOf(true), events.map { it.encrypted })
        assertEquals(0x40, events.single().connHandle)
        assertTrue(CaptureDecoder.securityReport(events, BtSnoopReader.read(bytes)).contains("ANO"))
    }

    @Test fun `security report flags data sent before encryption or failed encryption`() {
        val early = Snoop()
        early.att(false, 0x52, 0x0e, MultiLink.encode(MlMgmt.RegisterRequest(7, MlService.GFDI.code)))
        early.encryptionChange(true)
        val b1 = early.bytes()
        assertTrue(CaptureDecoder.securityReport(BtSnoopReader.securityEvents(b1), BtSnoopReader.read(b1)).contains("NE – první paket"))

        val failed = Snoop()
        failed.encryptionChange(true, status = 0x06) // PIN or Key Missing
        val b2 = failed.bytes()
        assertTrue(CaptureDecoder.securityReport(BtSnoopReader.securityEvents(b2), emptyList()).contains("nezapnulo"))
        assertTrue(CaptureDecoder.securityReport(emptyList(), emptyList()).contains("nelze ověřit"))
    }

    @Test fun `rejects non btsnoop input`() {
        assertFailsWith<GarminProtocolException> { BtSnoopReader.read(ByteArray(20)) }
        assertEquals(false, BtSnoopReader.isBtSnoop("1 TX 00".toByteArray()))
    }
}

class BoundedLogWriterTest {
    @Test fun `stops at limit and notes truncation once`() {
        val w = app.pulse4.garmin.ble.tools.BoundedLogWriter(maxChars = 100)
        val rec = app.pulse4.garmin.ble.tools.GfdiLogRecorder(w) { 1L }
        repeat(50) { rec.rx(ByteArray(8)) }
        val text = w.toString()
        assertTrue(w.truncated)
        assertTrue(text.length < 200, "délka ${text.length}")
        assertEquals(1, Regex("záznam zkrácen").findAll(text).count())
        // Co se vešlo, jde dál normálně rozebrat.
        assertTrue(app.pulse4.garmin.ble.tools.GfdiLogRecorder.parse(text).isNotEmpty())
    }

    @Test
    fun `audit8 a note with a carriage return cannot forge a record`() {
        val w = java.io.StringWriter()
        val rec = app.pulse4.garmin.ble.tools.GfdiLogRecorder(w) { 1L }
        rec.note("ok\r2 TX 0102")
        assertTrue(app.pulse4.garmin.ble.tools.GfdiLogRecorder.parse(w.toString()).none { it.dir.name == "TX" })
    }
}
