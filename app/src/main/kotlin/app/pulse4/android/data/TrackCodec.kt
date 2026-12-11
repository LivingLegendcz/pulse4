package app.pulse4.android.data

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Komprese JSON trasy v tabulce `track` (audit D-24). Body trasy se v JSON hodně opakují, gzip je typicky
 * zmenší 5–10×. Uloženo jako text s předponou [PREFIX], takže staré nekomprimované řádky se dál čtou beze změny
 * a nic se nemusí migrovat; přepíší se při dalším uložení.
 */
object TrackCodec {
    const val PREFIX = "gz1:"
    /** Malé trasy se nekomprimují (režie gzipu a Base64 by převážila). */
    internal const val MIN_COMPRESS_CHARS = 2_048

    fun encode(json: String): String {
        if (json.length < MIN_COMPRESS_CHARS || json.startsWith(PREFIX)) return json
        val bos = ByteArrayOutputStream(json.length / 4)
        GZIPOutputStream(bos).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        val packed = PREFIX + Base64.getEncoder().encodeToString(bos.toByteArray())
        return if (packed.length < json.length) packed else json
    }

    fun decode(stored: String): String {
        if (!stored.startsWith(PREFIX)) return stored
        val bytes = Base64.getDecoder().decode(stored.substring(PREFIX.length))
        return GZIPInputStream(bytes.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8)
    }
}
