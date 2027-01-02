@file:Suppress("MagicNumber") // rozložení bajtů je dané protokolem (viz docs/suunto-ble.md)

package app.pulse4.suunto.ble

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/*
 * Rámce protokolu Whiteboard, kterým hodinky Suunto mluví s telefonem. Popis, zdroje a licence: docs/suunto-ble.md.
 */

object SuuntoGatt {
    const val SERVICE = "61353090-8231-49cc-b57a-886370740041"
    /** Zápis bez potvrzení. */
    const val WRITE = "17816557-5652-417f-909f-3aee61e5fa85"
    const val NOTIFY = "34802252-7185-4d5d-b431-630e7050e8f0"
    /** Hodinky nechávají nejmenší MTU, takže rámce chodí po 20 bajtech. */
    const val WRITE_SIZE = 20

    /** Hodinky se hlásí jako „Suunto Race 1234…“; číslo na konci je sériové a do názvu v aplikaci nepatří. */
    fun modelName(advertised: String?): String? {
        val words = advertised?.trim()?.split(Regex("\\s+")).orEmpty()
        if (words.firstOrNull()?.equals("suunto", ignoreCase = true) != true) return null
        val model = if (words.size > 2 && words.last().count(Char::isDigit) >= 4) words.dropLast(1) else words
        return model.joinToString(" ")
    }
}

internal fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF
internal fun u16(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)
internal fun u32(b: ByteArray, at: Int): Long = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)
internal fun u64(b: ByteArray, at: Int): Long = u32(b, at) or (u32(b, at + 4) shl 32)
internal fun f32(b: ByteArray, at: Int): Float = Float.fromBits(u32(b, at).toInt())

/** Číslo jako [size] bajtů od nejnižšího. */
internal fun le(value: Long, size: Int): ByteArray = ByteArray(size) { (value shr (8 * it)).toByte() }

internal fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

internal object FrameType {
    const val BULK = 0x01
    const val GET = 0x0A
    const val RELEASE = 0x0B
    const val FETCH = 0x0D
    const val PUT = 0x0E
    const val STREAM_START = 0x10
    const val STREAM_STOP = 0x11
    const val HANDSHAKE = 0x12
    const val HANDSHAKE_ACK = 0x13

    /** Přijdou-li od hodinek, ptají se samy; nikdy to není odpověď na náš dotaz. */
    val REQUESTS = setOf(GET, RELEASE, FETCH, PUT, STREAM_START, STREAM_STOP, HANDSHAKE)
}

private const val DELIMITER = 0x7E
private const val ESCAPE = 0x7D
private const val SYNC = 0xA5
private const val HEADER = 6
private const val CRC = 4

internal class Frame(val type: Int, val requestId: Int, val body: ByteArray) {
    /** Odpověď nese za šestibajtovým ukazatelem stav podobný HTTP. */
    val status: Int get() = if (body.size >= 8) u16(body, 6) else 0

    fun encode(): ByteArray {
        val inner = bytes(SYNC, type) + le(body.size.toLong(), 2) + le(requestId.toLong(), 2) + body
        val out = ByteArrayOutputStream(inner.size + 8)
        out.write(DELIMITER)
        for (b in inner + le(crc(inner, inner.size), CRC)) {
            val v = b.toInt() and 0xFF
            if (v == DELIMITER || v == ESCAPE) {
                out.write(ESCAPE)
                out.write(v xor 0x20)
            } else {
                out.write(v)
            }
        }
        out.write(DELIMITER)
        return out.toByteArray()
    }
}

private fun crc(data: ByteArray, length: Int): Long = CRC32().apply { update(data, 0, length) }.value

/** Skládá rámce z libovolně rozdělených oznámení; poškozené zahodí. */
internal class FrameDecoder {
    private val buffer = ByteArrayOutputStream()
    private var inFrame = false
    private var escaped = false

    fun feed(data: ByteArray): List<Frame> {
        val frames = ArrayList<Frame>()
        for (byte in data) {
            val b = byte.toInt() and 0xFF
            when {
                b == DELIMITER -> {
                    if (inFrame && buffer.size() > 0) parse(buffer.toByteArray())?.let(frames::add)
                    buffer.reset()
                    inFrame = true // značka jeden rámec končí a další začíná
                    escaped = false
                }
                !inFrame -> Unit
                escaped -> {
                    buffer.write(b xor 0x20)
                    escaped = false
                }
                b == ESCAPE -> escaped = true
                else -> buffer.write(b)
            }
        }
        return frames
    }

    @Suppress("ComplexCondition") // značka, délka a součet musí sedět zároveň
    private fun parse(raw: ByteArray): Frame? {
        val end = raw.size - CRC
        if (end < HEADER || u8(raw, 0) != SYNC || end != HEADER + u16(raw, 2) || crc(raw, end) != u32(raw, end)) return null
        return Frame(u8(raw, 1), u16(raw, 4), raw.copyOfRange(HEADER, end))
    }
}
