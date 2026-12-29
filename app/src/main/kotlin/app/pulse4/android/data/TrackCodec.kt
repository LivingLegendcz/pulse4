package app.pulse4.android.data

import app.pulse4.domain.tr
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

    /** Upper bound on a decoded track (a multi-day GPS track is a few MB of JSON). */
    internal const val MAX_DECODED_BYTES = 64 * 1024 * 1024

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
        // Audit 2026-12: bounded inflate, so a crafted "gz1:" value cannot expand without limit.
        return GZIPInputStream(bytes.inputStream()).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                require(out.size() <= MAX_DECODED_BYTES) { tr("Komprimovaná trasa je po rozbalení příliš velká.", "The compressed route is too large after unpacking.") }
            }
            out.toByteArray()
        }.toString(Charsets.UTF_8)
    }
}
