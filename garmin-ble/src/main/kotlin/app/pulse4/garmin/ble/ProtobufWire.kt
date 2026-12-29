@file:Suppress("MagicNumber") // standardní binární wire formát Google Protocol Buffers (veřejná specifikace)

package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import java.io.ByteArrayOutputStream

/**
 * Čistý čteč/zapisovač standardního binárního wire formátu Google Protocol Buffers (bez generovaných `.proto`
 * schémat a bez externí knihovny). Slouží k bezpečnému rozboru zpráv `PROTOBUF_REQUEST (5043)` / `PROTOBUF_RESPONSE (5044)`
 * v diagnostice a k přípravě minimální obálky pro budoucí ověřené služby hodinek.
 */
object ProtobufWire {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    private const val MAX_FIELDS = 512
    private const val MAX_DEPTH = 4

    sealed interface FieldValue {
        data class Varint(val value: Long) : FieldValue
        data class Fixed64(val value: Long) : FieldValue
        data class Fixed32(val value: Int) : FieldValue
        data class Bytes(val value: ByteArray) : FieldValue {
            override fun equals(other: Any?): Boolean = other is Bytes && other.value.contentEquals(value)
            override fun hashCode(): Int = value.contentHashCode()
        }
    }

    data class Field(val number: Int, val wireType: Int, val value: FieldValue)

    /** Přečte všechny pole z binárního Protobuf bufferu; poškozená data končí [GarminProtocolException]. */
    fun decode(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): List<Field> {
        val out = ArrayList<Field>()
        var pos = from
        while (pos < to) {
            if (out.size >= MAX_FIELDS) throw GarminProtocolException(tr(
                "Protobuf obsahuje příliš mnoho polí (>$MAX_FIELDS)",
                "Protobuf contains too many fields (>$MAX_FIELDS)",
            ))
            val (tag, afterTag) = readVarint(bytes, pos, to)
            pos = afterTag
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            if (fieldNumber <= 0) throw GarminProtocolException(tr("Neplatné číslo pole Protobuf: $fieldNumber", "Invalid Protobuf field number: $fieldNumber"))
            val (value, nextPos) = readValue(bytes, pos, to, wireType)
            out += Field(fieldNumber, wireType, value)
            pos = nextPos
        }
        return out
    }

    fun encode(fields: List<Field>): ByteArray {
        val out = ByteArrayOutputStream()
        for (f in fields) {
            writeVarint(out, ((f.number.toLong() shl 3) or (f.wireType.toLong() and 0x07)))
            when (val v = f.value) {
                is FieldValue.Varint -> writeVarint(out, v.value)
                is FieldValue.Fixed64 -> for (i in 0 until 8) out.write(((v.value ushr (8 * i)) and 0xFF).toInt())
                is FieldValue.Fixed32 -> for (i in 0 until 4) out.write((v.value ushr (8 * i)) and 0xFF)
                is FieldValue.Bytes -> {
                    writeVarint(out, v.value.size.toLong())
                    out.write(v.value)
                }
            }
        }
        return out.toByteArray()
    }

    /** Lidsky čitelný souhrn polí pro diagnostický výpis (vnořené zprávy rozbalí do hloubky [MAX_DEPTH]). */
    fun summarize(bytes: ByteArray, depth: Int = 0): String {
        val fields = try {
            decode(bytes)
        } catch (_: GarminProtocolException) {
            null
        }
        return when {
            fields == null -> "raw:${bytes.toHex().take(48)}"
            fields.isEmpty() -> "{}"
            else -> fields.take(16).joinToString(", ", "{", "}") { f ->
                val rendered = when (val v = f.value) {
                    is FieldValue.Varint -> v.value.toString()
                    is FieldValue.Fixed32 -> "0x%08x".format(v.value)
                    is FieldValue.Fixed64 -> "0x%016x".format(v.value)
                    is FieldValue.Bytes -> formatBytes(v.value, depth)
                }
                "${f.number}:$rendered"
            }
        }
    }

    private fun formatBytes(b: ByteArray, depth: Int): String {
        val printable = b.isNotEmpty() && b.size <= 40 && b.all { ch -> val c = ch.toInt() and 0xFF; c in 0x20..0x7E }
        val nested = if (!printable && b.isNotEmpty() && depth < MAX_DEPTH) {
            try {
                decode(b).takeIf { it.isNotEmpty() }
            } catch (_: GarminProtocolException) {
                null
            }
        } else {
            null
        }
        return when {
            b.isEmpty() -> "\"\""
            printable -> "\"${String(b, Charsets.UTF_8)}\""
            nested != null -> summarize(b, depth + 1)
            else -> "bytes(${b.size}:${b.toHex().take(24)})"
        }
    }

    private fun readValue(bytes: ByteArray, pos: Int, to: Int, wireType: Int): Pair<FieldValue, Int> = when (wireType) {
        WIRE_VARINT -> {
            val (v, next) = readVarint(bytes, pos, to)
            FieldValue.Varint(v) to next
        }
        WIRE_FIXED64 -> {
            if (pos + 8 > to) throw GarminProtocolException(tr("Zkrácené fixed64 v Protobuf", "Truncated fixed64 in Protobuf"))
            var v = 0L
            for (i in 0 until 8) v = v or ((bytes[pos + i].toLong() and 0xFF) shl (8 * i))
            FieldValue.Fixed64(v) to (pos + 8)
        }
        WIRE_LENGTH_DELIMITED -> {
            val (len, afterLen) = readVarint(bytes, pos, to)
            if (len < 0 || len > (to - afterLen).toLong()) throw GarminProtocolException(tr("Neplatná délka v Protobuf: $len", "Invalid length in Protobuf: $len"))
            FieldValue.Bytes(bytes.copyOfRange(afterLen, afterLen + len.toInt())) to (afterLen + len.toInt())
        }
        WIRE_FIXED32 -> {
            if (pos + 4 > to) throw GarminProtocolException(tr("Zkrácené fixed32 v Protobuf", "Truncated fixed32 in Protobuf"))
            var v = 0
            for (i in 0 until 4) v = v or ((bytes[pos + i].toInt() and 0xFF) shl (8 * i))
            FieldValue.Fixed32(v) to (pos + 4)
        }
        else -> throw GarminProtocolException(tr("Nepodporovaný wireType Protobuf: $wireType", "Unsupported Protobuf wireType: $wireType"))
    }

    private fun readVarint(bytes: ByteArray, start: Int, to: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < to && shift < 64) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result to pos
            shift += 7
        }
        throw GarminProtocolException(tr("Neukončený varint v Protobuf", "Unterminated varint in Protobuf"))
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }
}
