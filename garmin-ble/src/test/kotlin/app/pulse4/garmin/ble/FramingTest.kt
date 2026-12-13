package app.pulse4.garmin.ble

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FramingTest {
    @Test fun `crc matches official FIT SDK implementation`() {
        val rnd = Random(7)
        repeat(50) {
            val data = ByteArray(rnd.nextInt(0, 600)).also(rnd::nextBytes)
            var sdk = 0
            for (b in data) sdk = com.garmin.fit.CRC.get16(sdk, b)
            assertEquals(sdk, GarminCrc.of(data))
        }
    }

    @Test fun `crc is incremental`() {
        val data = "pulse4 garmin ble".toByteArray()
        assertEquals(GarminCrc.of(data), GarminCrc.update(GarminCrc.of(data, 0, 5), data, 5, data.size))
    }

    @Test fun `cobs reference vectors`() {
        // Vektory z původního článku Cheshire & Baker / běžně citované příklady.
        assertContentEquals("0101".hexToBytes(), Cobs.encode("00".hexToBytes()))
        assertContentEquals("010101".hexToBytes(), Cobs.encode("0000".hexToBytes()))
        assertContentEquals("03112202 33".hexToBytes(), Cobs.encode("11220033".hexToBytes()))
        assertContentEquals("0511223344".hexToBytes(), Cobs.encode("11223344".hexToBytes()))
        assertContentEquals("01".hexToBytes(), Cobs.encode(ByteArray(0)))
        val run254 = ByteArray(254) { (it + 1).toByte() }
        assertContentEquals(byteArrayOf(0xFF.toByte()) + run254, Cobs.encode(run254))
        val run255 = ByteArray(255) { (it + 1).toByte() }
        assertContentEquals(byteArrayOf(0xFF.toByte()) + run254 + byteArrayOf(2, 0xFF.toByte()), Cobs.encode(run255))
    }

    @Test fun `cobs round trip never contains zero`() {
        val rnd = Random(11)
        repeat(300) {
            val n = rnd.nextInt(0, 1200)
            val data = ByteArray(n) { if (rnd.nextInt(5) == 0) 0 else rnd.nextInt(1, 256).toByte() }
            val enc = Cobs.encode(data)
            assertTrue(enc.none { it.toInt() == 0 })
            assertContentEquals(data, Cobs.decode(enc))
        }
    }

    @Test fun `cobs decode rejects corrupt input`() {
        assertFailsWith<GarminProtocolException> { Cobs.decode("05112233".hexToBytes()) }
        assertFailsWith<GarminProtocolException> { Cobs.decode("021100".hexToBytes()) }
    }

    @Test fun `assembler joins fragments and splits back to back frames`() {
        val a = Cobs.frame("0102000304".hexToBytes())
        val b = Cobs.frame("ff00ff".hexToBytes())
        val stream = a + b
        val asm = CobsFrameAssembler()
        val got = ArrayList<ByteArray>()
        for (i in stream.indices step 3) got += asm.push(stream.copyOfRange(i, minOf(stream.size, i + 3)))
        assertEquals(2, got.size)
        assertContentEquals("0102000304".hexToBytes(), got[0])
        assertContentEquals("ff00ff".hexToBytes(), got[1])
    }

    @Test fun `assembler ignores bytes before first delimiter and tolerates shared delimiter`() {
        val asm = CobsFrameAssembler()
        val shared = byteArrayOf(0) + Cobs.encode("aa".hexToBytes()) + byteArrayOf(0) + Cobs.encode("bb".hexToBytes()) + byteArrayOf(0)
        val frames = asm.push("1234".hexToBytes() + shared)
        assertEquals(listOf("aa", "bb"), frames.map { it.toHex() })
    }

    @Test fun `gfdi codec round trip and layout`() {
        val msg = GfdiMessage(GfdiId.SYSTEM_EVENT, "0800".hexToBytes())
        val raw = GfdiCodec.encode(msg)
        assertEquals(8, raw.size)
        assertEquals("0800" + "a613" + "0800", raw.copyOfRange(0, 6).toHex())
        val back = GfdiCodec.decode(raw)
        assertEquals(GfdiId.SYSTEM_EVENT, back.id)
        assertContentEquals(msg.payload, back.payload)
    }

    @Test fun `gfdi codec detects crc and length errors`() {
        val raw = GfdiCodec.encode(GfdiMessage(GfdiId.DEVICE_INFORMATION, ByteArray(10) { it.toByte() }))
        val badCrc = raw.copyOf().also { it[6] = (it[6] + 1).toByte() }
        assertFailsWith<GarminProtocolException> { GfdiCodec.decode(badCrc) }
        assertFailsWith<GarminProtocolException> { GfdiCodec.decode(raw.copyOf(raw.size - 1)) }
        assertFailsWith<GarminProtocolException> { GfdiCodec.decode(ByteArray(3)) }
    }

    @Test fun `compressed message id carries sequence number`() {
        // 0x8000 | seq<<8 | (id - 5000)
        val rawId = 0x8000 or (5 shl 8) or (GfdiId.FILE_TRANSFER_DATA - 5000)
        val body = LeWriter().u16(8).u16(rawId).u16(0xBEEF).toByteArray()
        val frame = LeWriter().bytes(body).u16(GarminCrc.of(body)).toByteArray()
        val msg = GfdiCodec.decode(frame)
        assertEquals(GfdiId.FILE_TRANSFER_DATA, msg.id)
        assertEquals(5, msg.sequence)
    }

    @Test fun `le reader reports truncation as protocol error`() {
        assertFailsWith<GarminProtocolException> { LeReader(byteArrayOf(1)).u16() }
        assertFailsWith<GarminProtocolException> { LeReader(byteArrayOf(5, 1, 2)).lpString() }
    }

    @Test fun `lp string truncates long utf8 at character boundary`() {
        val long = "ž".repeat(200) // 400 B
        val enc = LeWriter().lpString(long).toByteArray()
        assertEquals(254, enc[0].toInt() and 0xFF)
        assertEquals("ž".repeat(127), LeReader(enc).lpString())
    }
}
