@file:Suppress("MagicNumber") // bitové posuny a masky little-endian kódování

package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import java.io.ByteArrayOutputStream

/** Chybná nebo zkrácená zpráva z hodinek. Hodinky jsou nedůvěryhodný vstup: nikdy nesmí shodit aplikaci. */
open class GarminProtocolException(message: String) : RuntimeException(message)

/**
 * Hodinky odmítly kanál, protože ho drží jiná aplikace (stav registrace ML 3 = „už používá jiný klient“).
 * U GFDI to v praxi znamená připojený Garmin Connect: přenos souborů hodinky povolí jen jednomu klientovi naráz.
 */
class GarminChannelBusyException(val service: Int, val tryOn: java.util.UUID? = null) :
    GarminProtocolException(tr(
        "Kanál služby $service drží jiná aplikace (stav registrace ${MlRegisterStatus.ALREADY_IN_USE})",
        "Another app holds the channel of service $service (registration status ${MlRegisterStatus.ALREADY_IN_USE})",
    ))

/** Čtení little-endian hodnot s kontrolou mezí (zkrácená data vyhodí [GarminProtocolException], ne IndexOutOfBounds). */
class LeReader(private val data: ByteArray, start: Int = 0, private val end: Int = data.size) {
    var position: Int = start
        private set

    val remaining: Int get() = end - position

    private fun need(n: Int) {
        if (n < 0 || position + n > end) throw GarminProtocolException(tr("Zkrácená data: chybí ${position + n - end} B", "Data cut short: ${position + n - end} B missing"))
    }

    fun u8(): Int {
        need(1)
        return data[position++].toInt() and 0xFF
    }

    fun u16(): Int {
        need(2)
        val v = (data[position].toInt() and 0xFF) or ((data[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return v
    }

    fun u32(): Long {
        need(4)
        var v = 0L
        for (i in 0 until 4) v = v or ((data[position + i].toLong() and 0xFF) shl (8 * i))
        position += 4
        return v
    }

    fun s32(): Int = u32().toInt()

    fun u64(): Long {
        need(8)
        var v = 0L
        for (i in 0 until 8) v = v or ((data[position + i].toLong() and 0xFF) shl (8 * i))
        position += 8
        return v
    }

    fun bytes(n: Int): ByteArray {
        need(n)
        val out = data.copyOfRange(position, position + n)
        position += n
        return out
    }

    /** Řetězec s délkou v prvním bajtu (UTF-8). */
    fun lpString(): String {
        val len = u8()
        return String(bytes(len), Charsets.UTF_8)
    }

    fun rest(): ByteArray = bytes(remaining)
}

/** Zápis little-endian hodnot. */
class LeWriter {
    private val out = ByteArrayOutputStream()

    fun u8(v: Int) = apply { out.write(v and 0xFF) }

    fun u16(v: Int) = apply {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    fun u32(v: Long) = apply { for (i in 0 until 4) out.write(((v ushr (8 * i)) and 0xFF).toInt()) }

    fun s32(v: Int) = u32(v.toLong() and 0xFFFF_FFFFL)

    fun u64(v: Long) = apply { for (i in 0 until 8) out.write(((v ushr (8 * i)) and 0xFF).toInt()) }

    fun bytes(b: ByteArray) = apply { out.write(b) }

    /** Řetězec s délkou v prvním bajtu; delší než 255 B se zkrátí na hranici znaku. */
    fun lpString(s: String) = apply {
        var b = s.toByteArray(Charsets.UTF_8)
        if (b.size > 255) {
            var cut = s
            while (cut.toByteArray(Charsets.UTF_8).size > 255) cut = cut.dropLast(1)
            b = cut.toByteArray(Charsets.UTF_8)
        }
        out.write(b.size)
        out.write(b)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexToBytes(): ByteArray {
    val clean = filter { !it.isWhitespace() }
    require(clean.length % 2 == 0) { "Lichý počet hex znaků" }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
