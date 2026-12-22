package app.pulse4.android.ui

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Audit 2026-12-22 (9, findings 16 and 17): a file the user picks is read at most up to [maxBytes]. A longer file
 * gives null before it is held in memory as a whole, so the importer's own size limit is not the first and only check.
 */
internal fun InputStream.readAtMost(maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(BOUNDED_READ_BUFFER)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        if (out.size().toLong() + n > maxBytes) return null
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

private const val BOUNDED_READ_BUFFER = 64 * 1024

/** Withings exports one CSV per measure type; a real export stays far below this. */
internal const val WITHINGS_CSV_MAX_BYTES = 16 * 1024 * 1024
