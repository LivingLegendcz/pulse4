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
    }

    @Test fun `rejects non btsnoop input`() {
        assertFailsWith<GarminProtocolException> { BtSnoopReader.read(ByteArray(20)) }
        assertEquals(false, BtSnoopReader.isBtSnoop("1 TX 00".toByteArray()))
    }
}
