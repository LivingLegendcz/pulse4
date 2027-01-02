package app.pulse4.withings.watch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/*
 * WPP, protokol hodinek Withings přes Bluetooth. Rozložení zpráv, čísla příkazů a postup přihlášení vycházejí z projektu
 * MitWit (https://github.com/ymollard/mitwit, licence MIT, Copyright (c) 2026 Gareth Dwyer); znění licence a stav
 * ověření jsou v docs/withings-ble.md. Všechna čísla jsou big-endian.
 */

/** Čísla příkazů; horní dva bity čísla na lince jsou kanál ([WppFrame.channel]). */
internal object WppCmd {
    const val ERROR = 256
    const val PROBE = 257
    const val INITIAL_CONNECT = 273
    const val SYNC_OK = 277
    const val CHALLENGE = 296
    const val SYNC_REQUEST = 321
    const val MOTION_GET = 1286
    const val HEART_GET = 2344
    const val NOTIFICATIONS_SET = 2345
    const val NOTIFICATIONS_GET = 2353
    const val NOTICE_APP_GET = 2404
    const val SERIES_GET = 2424
    const val VIBRATE = 2490
}

/** Druhy řad pro [WppCmd.SERIES_GET]. */
internal object WppSeries {
    const val SPO2 = 8
    const val TEMPERATURE = 10
    const val HRV = 11
    const val RESPIRATION = 12
}

/** Čísla položek uvnitř zpráv. */
internal object WppObj {
    const val END = 256
    const val PROBE_REPLY = 257
    const val CMD_ERROR = 272
    const val CHALLENGE = 290
    const val CHALLENGE_ANSWER = 291
    const val APP_PROBE = 298
    const val GET_SINCE = 1286
    const val SERIES_TYPE = 1301
    const val RECORD_HEAD = 1537
    const val DURATION = 1538
    const val MOVEMENT = 1539
    const val SLEEP = 1543
    const val APP_FEATURES = 2344
    const val HEART_RATE = 2345
    const val NOTIFICATIONS = 2346
    const val IMAGE_SIZE = 2397
    const val IMAGE = 2398
    const val VERSION = 2401
    const val NOTICE_APP = 2404
    const val SPO2 = 2453
    const val TEMPERATURE = 2502
    const val VIBRATION = 2511
    const val HRV = 2520
    const val RESPIRATION = 2521
    const val ACTIVITY_TYPE = 2522
}

class WppItem(val type: Int, val data: ByteArray) {
    internal fun read(): ByteBuffer = ByteBuffer.wrap(data)
}

/** Jedna zpráva: `0x01 | příkaz u16 | délka u16 | položky (typ u16 | délka u16 | data)`. */
class WppFrame(private val rawCmd: Int, val items: List<WppItem> = emptyList()) {
    val cmd get() = rawCmd and CMD_MASK

    /** 0 = žádost telefonu a odpověď hodinek, 1 = žádost hodinek, 2 = oznámení. */
    val channel get() = rawCmd ushr CHANNEL_SHIFT

    fun item(type: Int): WppItem? = items.firstOrNull { it.type == type }

    fun encode(): ByteArray {
        val size = items.sumOf { HEAD + it.data.size }
        val out = ByteBuffer.allocate(FRAME_HEAD + size).put(START).putShort(rawCmd.toShort()).putShort(size.toShort())
        items.forEach { out.putShort(it.type.toShort()).putShort(it.data.size.toShort()).put(it.data) }
        return out.array()
    }

    companion object {
        internal const val START: Byte = 1
        internal const val FRAME_HEAD = 5
        internal const val LENGTH_AT = 3
        private const val HEAD = 4
        private const val CMD_MASK = 0x3FFF
        private const val CHANNEL_SHIFT = 14

        fun fromWatch(cmd: Int, items: List<WppItem> = emptyList()) = WppFrame((1 shl CHANNEL_SHIFT) or cmd, items)

        fun decode(bytes: ByteArray): WppFrame {
            val b = ByteBuffer.wrap(bytes)
            b.get()
            val cmd = b.u16()
            val end = minOf(FRAME_HEAD + b.u16(), bytes.size)
            val items = ArrayList<WppItem>()
            while (b.position() + HEAD <= end) {
                val type = b.u16()
                val length = b.u16()
                items += WppItem(type, ByteArray(minOf(length, end - b.position())).also { b.get(it) })
            }
            return WppFrame(cmd, items)
        }
    }
}

/** Skládá zprávy rozdělené do několika oznámení. */
class WppAssembler {
    private val pending = ByteArrayOutputStream()

    fun feed(chunk: ByteArray): List<WppFrame> {
        pending.write(chunk)
        var left = pending.toByteArray()
        pending.reset()
        val out = ArrayList<WppFrame>()
        // Cokoli, co nezačíná značkou zprávy, je zbytek, na který nejde navázat.
        while (left.size >= WppFrame.FRAME_HEAD && left[0] == WppFrame.START) {
            val size = WppFrame.FRAME_HEAD + ByteBuffer.wrap(left).getShort(WppFrame.LENGTH_AT).toUShort().toInt()
            if (left.size < size) break
            out += WppFrame.decode(left.copyOf(size))
            left = left.copyOfRange(size, left.size)
        }
        if (left.isNotEmpty() && left[0] == WppFrame.START) pending.write(left)
        return out
    }
}

internal fun ByteBuffer.u8(): Int = get().toUByte().toInt()
internal fun ByteBuffer.u16(): Int = short.toUShort().toInt()
internal fun ByteBuffer.u32(): Long = int.toUInt().toLong()

/** Řetězce a pole bajtů mají před sebou délku v jednom bajtu. */
internal fun sized(bytes: ByteArray): ByteArray = byteArrayOf(bytes.size.toByte()) + bytes
internal fun ByteBuffer.sized(): ByteArray = ByteArray(u8()).also { get(it) }

internal fun sha1(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(bytes)

/**
 * Hodinky se ohlašují z náhodné adresy. Poznají se podle servisních dat [SERVICE]: dvoubajtová hlavička a pak položky
 * `typ (horní 4 bity), délka (dolní 4 bity), data`. Položka totožnosti nese sůl a otisk klíče.
 */
object WithingsWatchAdvert {
    const val SERVICE = "0000fd77-0000-1000-8000-00805f9b34fb"
    private const val HEADER = 2
    private const val NIBBLE = 4
    private const val LENGTH_MASK = 0xF
    private const val IDENTITY = 3
    private const val SALT = 2

    fun matches(serviceData: ByteArray, key: String): Boolean {
        var at = HEADER
        while (at < serviceData.size) {
            val head = serviceData[at].toUByte().toInt()
            val data = serviceData.drop(at + 1).take(head and LENGTH_MASK)
            if (head ushr NIBBLE == IDENTITY && data.size == 2 * SALT) return key.isNotEmpty() && print(key, data.take(SALT)) == data.drop(SALT)
            at += 1 + (head and LENGTH_MASK)
        }
        return false
    }

    /** SHA-1 klíče zamíchaného se solí, složené operací XOR do dvou bajtů. */
    private fun print(key: String, salt: List<Byte>): List<Byte> {
        val mixed = key.toByteArray().mapIndexed { i, b -> (b.toInt() xor salt[i % SALT].toInt()).toByte() }
        val digest = sha1(mixed.toByteArray())
        return (0 until SALT).map { i -> digest.filterIndexed { j, _ -> j % SALT == i }.fold(0) { a, b -> a xor b.toInt() }.toByte() }
    }
}
