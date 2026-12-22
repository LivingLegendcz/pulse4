package app.pulse4.android.reticulum

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MsgPackRoundTripTest {
    private fun roundTrip(v: Any?): Any? {
        val bytes = MsgPack.encode(v)
        val (decoded, consumed) = MsgPack.decode(bytes)
        assertEquals(bytes.size, consumed)
        return decoded
    }

    @Test
    fun scalarsRoundTrip() {
        assertEquals(null, roundTrip(null))
        assertEquals(true, roundTrip(true))
        assertEquals(false, roundTrip(false))
        assertEquals("Žluťoučký kůň", roundTrip("Žluťoučký kůň"))
        assertEquals(1.5, roundTrip(1.5))
    }

    @Test
    fun integersOfAllWidthsRoundTrip() {
        listOf(0L, 1L, 127L, 128L, 255L, 256L, 65_535L, 65_536L, Int.MAX_VALUE.toLong(), Long.MAX_VALUE,
            -1L, -32L, -33L, -128L, -129L, -32_768L, -32_769L, Int.MIN_VALUE.toLong(), Long.MIN_VALUE)
            .forEach { v -> assertEquals(v, (roundTrip(v) as Number).toLong(), "value $v") }
    }

    @Test
    fun binaryStringsAndLongValuesRoundTrip() {
        val bin = ByteArray(70_000) { (it % 251).toByte() }
        assertContentEquals(bin, roundTrip(bin) as ByteArray)
        val longStr = "x".repeat(70_000)
        assertEquals(longStr, roundTrip(longStr))
    }

    @Test
    fun nestedCollectionsRoundTrip() {
        val decoded = roundTrip(listOf(1L, "a", listOf(true, null), mapOf("k" to 2L))) as List<*>
        assertEquals(4, decoded.size)
        assertEquals("a", decoded[1])
        assertEquals(listOf(true, null), decoded[2])
        assertEquals(2L, ((decoded[3] as Map<*, *>)["k"] as Number).toLong())
    }

    @Test
    fun decodingRespectsOffset() {
        val payload = MsgPack.encode("hi")
        val bytes = byteArrayOf(0x01, 0x02) + payload
        val (v, consumed) = MsgPack.decode(bytes, offset = 2)
        assertEquals("hi", v)
        assertEquals(payload.size, consumed)
    }

    @Test
    fun hostileInputIsRejected() {
        var nested: Any = "leaf"
        repeat(MsgPack.MAX_DEPTH + 2) { nested = listOf(nested) }
        val deep = MsgPack.encode(nested)
        assertFailsWith<Exception> { MsgPack.decode(deep) }
        assertFailsWith<Exception> { MsgPack.decode(MsgPack.encode(List(20) { it.toLong() }), maxElements = 5) }
        assertFailsWith<Exception> { MsgPack.decode(byteArrayOf(0xDB.toByte(), 0x7F, 0x00, 0x00, 0x00)) }
        assertTrue(runCatching { MsgPack.decode(byteArrayOf()) }.isFailure)
    }

    /** Vektory z referenčního umsgpack (RNS 1.6.2): `packb(2**32)`, `packb(2**63 - 1)`, `packb(-2**31 - 1)`. */
    @Test
    fun positiveIntegersAboveUint32AreEncodedAsUint64LikeReferenceUmsgpack() {
        assertEquals("cf0000000100000000", RnsCrypto.bytesToHex(MsgPack.encode(4_294_967_296L)))
        assertEquals("cf7fffffffffffffff", RnsCrypto.bytesToHex(MsgPack.encode(Long.MAX_VALUE)))
        assertEquals("ceffffffff", RnsCrypto.bytesToHex(MsgPack.encode(0xFFFFFFFFL)))
        assertEquals("d3ffffffff7fffffff", RnsCrypto.bytesToHex(MsgPack.encode(-2_147_483_649L)))
        assertEquals(1_765_000_000_000L, roundTrip(1_765_000_000_000L))
    }

    /** Referenční `packb(2**63)` = `cf8000000000000000`; `unpackb` vrací 9223372036854775808. */
    @Test
    fun uint64AboveLongMaxIsDecodedAsPositiveNumberAndReencodedToTheSameBytes() {
        val wire = RnsCrypto.hexToBytes("cf8000000000000000")
        val decoded = MsgPack.decode(wire).first
        assertEquals(java.math.BigInteger("9223372036854775808"), decoded)
        assertContentEquals(wire, MsgPack.encode(decoded))
        val max = RnsCrypto.hexToBytes("cfffffffffffffffff")
        assertContentEquals(max, MsgPack.encode(MsgPack.decode(max).first))
        assertFailsWith<IllegalArgumentException> { MsgPack.encode(java.math.BigInteger.ONE.shiftLeft(64)) }
    }
}
