@file:Suppress("MagicNumber") // tabulka CRC a konstanty COBS jsou dané formátem

package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import java.io.ByteArrayOutputStream

/**
 * CRC-16 používané Garminem ve formátu FIT (veřejně popsané v FIT SDK, „FIT File Protocol“, kapitola CRC).
 * Stejný výpočet chrání rámce GFDI i data přenášených souborů. Počítá se po půlbajtech přes 16prvkovou tabulku.
 */
object GarminCrc {
    private val TABLE = intArrayOf(
        0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
        0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400,
    )

    fun update(seed: Int, data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = seed and 0xFFFF
        for (i in from until to) {
            val b = data[i].toInt() and 0xFF
            var tmp = TABLE[crc and 0xF]
            crc = (crc ushr 4) and 0x0FFF
            crc = crc xor tmp xor TABLE[b and 0xF]
            tmp = TABLE[crc and 0xF]
            crc = (crc ushr 4) and 0x0FFF
            crc = crc xor tmp xor TABLE[(b ushr 4) and 0xF]
        }
        return crc
    }

    fun of(data: ByteArray, from: Int = 0, to: Int = data.size): Int = update(0, data, from, to)
}

/**
 * Consistent Overhead Byte Stuffing (Cheshire & Baker, 1999). Rámec GFDI na drátě: `0x00 | COBS(data) | 0x00`,
 * takže nulový bajt jednoznačně odděluje zprávy i při rozdělení do více BLE paketů.
 */
object Cobs {
    fun encode(data: ByteArray): ByteArray {
        val buf = ByteArray(data.size + data.size / 254 + 2)
        var codeIndex = 0
        var w = 1
        var code = 1
        var closedFullBlock = false
        for (b in data) {
            closedFullBlock = false
            if (b.toInt() == 0) {
                buf[codeIndex] = code.toByte()
                codeIndex = w++
                code = 1
            } else {
                buf[w++] = b
                code++
                if (code == 0xFF) {
                    buf[codeIndex] = code.toByte()
                    codeIndex = w++
                    code = 1
                    closedFullBlock = true
                }
            }
        }
        // Kanonické COBS: data končící plným 254bajtovým blokem už nemají koncový kódový bajt.
        if (closedFullBlock) return buf.copyOf(w - 1)
        buf[codeIndex] = code.toByte()
        return buf.copyOf(w)
    }

    fun decode(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            val code = data[i].toInt() and 0xFF
            if (code == 0) throw GarminProtocolException(tr("COBS: nečekaný nulový bajt", "COBS: unexpected zero byte"))
            i++
            val end = i + code - 1
            if (end > data.size) throw GarminProtocolException(tr("COBS: blok přesahuje data", "COBS: the block exceeds the data"))
            out.write(data, i, code - 1)
            i = end
            if (code < 0xFF && i < data.size) out.write(0)
        }
        return out.toByteArray()
    }

    /** Celý rámec s oddělovači. */
    fun frame(data: ByteArray): ByteArray = byteArrayOf(0) + encode(data) + byteArrayOf(0)
}

/**
 * Skládá rámce GFDI z proudu bajtů (BLE notifikace mají omezenou délku, jedna zpráva přijde v několika částech).
 * Vrací dekódované (COBS) zprávy bez oddělovačů. Prázdné úseky mezi oddělovači se ignorují.
 */
class CobsFrameAssembler(private val maxFrameBytes: Int = 64 * 1024) {
    private val buf = ByteArrayOutputStream()
    private var inFrame = false

    fun push(chunk: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(1)
        for (b in chunk) {
            if (b.toInt() == 0) {
                if (inFrame && buf.size() > 0) {
                    out += Cobs.decode(buf.toByteArray())
                    buf.reset()
                    // Koncový oddělovač může zároveň začínat další rámec (hodinky někdy posílají jediný 0x00 mezi zprávami).
                }
                inFrame = true
            } else if (inFrame) {
                if (buf.size() >= maxFrameBytes) {
                    buf.reset()
                    inFrame = false
                    throw GarminProtocolException(tr("Rámec delší než $maxFrameBytes B", "Frame longer than $maxFrameBytes B"))
                }
                buf.write(b.toInt())
            }
        }
        return out
    }

    fun reset() {
        buf.reset()
        inFrame = false
    }
}
