package app.pulse4.garmin.ble

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MlrAndProtobufTest {
    @Test fun `mlr header encodes and decodes all bit fields cleanly`() {
        for (h in listOf(1, 3, 7)) {
            for (req in listOf(0, 1, 31, 63)) {
                for (seq in listOf(0, 1, 42, 63)) {
                    val payload = byteArrayOf(0x11, 0x22, 0x33)
                    val encoded = MlrHeader(h, req, seq).encode(payload)
                    assertTrue(MlrHeader.isReliable(encoded))
                    val (dec, body) = MlrHeader.decode(encoded)
                    assertEquals(MlrHeader(h, req, seq), dec)
                    assertContentEquals(payload, body)
                }
            }
        }
        assertFalse(MlrHeader.isReliable(byteArrayOf(0x01, 0x02)))
    }

    @Test fun `mlr channel tracks seq wrap-around at 64, cumulative acks and retransmits`() {
        val a = MlrChannel(handle = 2, maxWindow = 8)
        val b = MlrChannel(handle = 2, maxWindow = 8)
        // Přes 70 paketů prověří přetečení 6bitového seq (63 → 0).
        var now = 1000L
        for (i in 0 until 70) {
            val data = byteArrayOf(i.toByte(), (i + 1).toByte())
            val pkts = a.prepareData(data, maxWrite = 20, nowMs = now)
            assertEquals(1, pkts.size)
            val rx = b.onIncoming(pkts[0])
            assertFalse(rx.outOfOrder)
            assertTrue(rx.needsAck)
            assertContentEquals(data, rx.payload)
            // ACK zpět od B uvolní okno A.
            val ackRx = a.onIncoming(b.prepareAck())
            assertFalse(ackRx.needsAck)
            assertEquals(0, a.unackedCount)
            now += 10
        }
        assertEquals(70 and 63, a.nextSendSeq)
        assertEquals(70 and 63, b.nextRcvSeq)
    }

    @Test fun `mlr channel drops out-of-order packets and retransmits unacked after rto`() {
        val sender = MlrChannel(handle = 1)
        val receiver = MlrChannel(handle = 1)
        val pkts = sender.prepareData(ByteArray(36) { it.toByte() }, maxWrite = 20, nowMs = 0L)
        assertEquals(2, pkts.size)
        // Druhý paket dorazí dřív než první → zahodit, ale vyžádat ACK s req=0.
        val ooo = receiver.onIncoming(pkts[1])
        assertTrue(ooo.outOfOrder)
        assertTrue(ooo.needsAck)
        assertTrue(ooo.payload.isEmpty())

        // Před RTO se nic neopakuje; po RTO oba nepotvrzené pakety znovu vyjdou.
        assertTrue(sender.dueRetransmits(nowMs = 500L, rtoMs = 1000L).isEmpty())
        val resent = sender.dueRetransmits(nowMs = 1200L, rtoMs = 1000L, maxRetries = 2)
        assertEquals(2, resent.size)
        // Po doručení obou v pořadí a ACK se okno vyprázdní.
        assertFalse(receiver.onIncoming(resent[0]).outOfOrder)
        assertFalse(receiver.onIncoming(resent[1]).outOfOrder)
        sender.onIncoming(receiver.prepareAck())
        assertEquals(0, sender.unackedCount)
    }

    @Test fun `mlr channel fails after exceeding max retries`() {
        val sender = MlrChannel(handle = 1)
        sender.prepareData(byteArrayOf(1, 2, 3), maxWrite = 20, nowMs = 0L)
        sender.dueRetransmits(nowMs = 2000L, rtoMs = 1000L, maxRetries = 1)
        assertFailsWith<GarminProtocolException> {
            sender.dueRetransmits(nowMs = 4000L, rtoMs = 1000L, maxRetries = 1)
        }
    }

    @Test fun `protobuf wire codec round-trips varint, fixed and nested length-delimited fields`() {
        val nested = ProtobufWire.encode(
            listOf(
                ProtobufWire.Field(1, ProtobufWire.WIRE_VARINT, ProtobufWire.FieldValue.Varint(42)),
                ProtobufWire.Field(2, ProtobufWire.WIRE_LENGTH_DELIMITED, ProtobufWire.FieldValue.Bytes("Fenix 7".toByteArray())),
            ),
        )
        val outer = ProtobufWire.encode(
            listOf(
                ProtobufWire.Field(1, ProtobufWire.WIRE_VARINT, ProtobufWire.FieldValue.Varint(1000)),
                ProtobufWire.Field(3, ProtobufWire.WIRE_FIXED32, ProtobufWire.FieldValue.Fixed32(0x12345678)),
                ProtobufWire.Field(4, ProtobufWire.WIRE_FIXED64, ProtobufWire.FieldValue.Fixed64(0x0102030405060708L)),
                ProtobufWire.Field(10, ProtobufWire.WIRE_LENGTH_DELIMITED, ProtobufWire.FieldValue.Bytes(nested)),
            ),
        )
        val decoded = ProtobufWire.decode(outer)
        assertEquals(4, decoded.size)
        assertEquals(ProtobufWire.FieldValue.Varint(1000), decoded[0].value)
        assertEquals(ProtobufWire.FieldValue.Fixed32(0x12345678), decoded[1].value)
        val summary = ProtobufWire.summarize(outer)
        assertTrue(summary.contains("1000"), summary)
        assertTrue(summary.contains("Fenix 7"), summary)
    }

    @Test fun `refused protobuf request names the request, otherwise the watch keeps repeating it`() {
        assertEquals("b313" + "00" + "c12a" + "00000000" + "01" + "64", ProtobufPacket(10_945, 0, 4, ByteArray(4)).refusal().toMessage().payload.toHex())
    }

    @Test fun `protobuf message carries the length of its part before the bytes`() {
        val packet = ProtobufPacket(1, 0, 4, "6202a200".hexToBytes())
        assertEquals("0100" + "00000000" + "04000000" + "04000000" + "6202a200", packet.toMessage().payload.toHex())
        assertEquals(packet, ProtobufPacket.parseOrNull(packet.toMessage()))
    }

    @Test fun `protobuf wire rejects length-delimited Long MAX_VALUE overflow as GarminProtocolException`() {
        // Tag: field 1, wireType 2 (0x0A), length: Long.MAX_VALUE (9x 0xFF + 0x7F = 0x7FFFFFFFFFFFFFFF)
        val malicious = byteArrayOf(
            0x0A,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F,
        )
        assertFailsWith<GarminProtocolException> { ProtobufWire.decode(malicious) }
    }
}
