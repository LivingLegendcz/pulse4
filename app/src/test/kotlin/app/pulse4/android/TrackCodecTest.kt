package app.pulse4.android

import app.pulse4.android.data.TrackCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TrackCodecTest {
    private val bigTrack = (0 until 2_000).joinToString(",", "[", "]") {
        """{"tMs":${it * 1000},"lat":50.${1000 + it},"lon":14.${2000 + it},"heartRate":${120 + it % 30}}"""
    }

    @Test
    fun `large tracks are compressed and round trip exactly`() {
        val stored = TrackCodec.encode(bigTrack)
        assertTrue(stored.startsWith(TrackCodec.PREFIX))
        assertTrue(stored.length * 3 < bigTrack.length, "komprese aspoň 3×: ${stored.length} vs ${bigTrack.length}")
        assertEquals(bigTrack, TrackCodec.decode(stored))
    }

    @Test
    fun `small and legacy rows stay plain and readable`() {
        val small = """[{"tMs":0}]"""
        assertEquals(small, TrackCodec.encode(small))
        assertEquals(small, TrackCodec.decode(small))
        // Už zakódovaný řádek se nekóduje podruhé.
        val once = TrackCodec.encode(bigTrack)
        assertEquals(once, TrackCodec.encode(once))
    }

    @Test
    fun `a crafted gz1 value cannot inflate without limit`() {
        // ~65 MB of zeros compresses to a few tens of kB; decoding must stop at the bound (audit 2026-12)
        val bos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(bos).use { gz ->
            val chunk = ByteArray(1 shl 20)
            repeat(TrackCodec.MAX_DECODED_BYTES / chunk.size + 1) { gz.write(chunk) }
        }
        val bomb = TrackCodec.PREFIX + java.util.Base64.getEncoder().encodeToString(bos.toByteArray())
        assertFailsWith<IllegalArgumentException> { TrackCodec.decode(bomb) }
    }
}
