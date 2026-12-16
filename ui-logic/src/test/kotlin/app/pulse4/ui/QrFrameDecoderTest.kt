package app.pulse4.ui

import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingPayload
import app.pulse4.sync.PairingResult
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Místní skener QR kódů: snímky kamery jsou jen jasové roviny (Y), čte je ZXing v paměti telefonu.
 * Snímky se tu skládají z QR kódů, které vytvoří [QrEncoder] stejně jako obrazovka „Můj QR kód“.
 */
class QrFrameDecoderTest {
    private val pairingText = Pairing.encode(
        PairingPayload(
            Pairing.FORMAT,
            Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() }),
            "0123456789abcdef0123456789abcdef",
            "Jiří Šťastný",
        ),
    )

    /** Kamera vidí QR kód [scale] pixelů na modul, posunutý o [left]/[top], na šedém pozadí. */
    private fun frame(
        matrix: QrMatrix,
        width: Int = 640,
        height: Int = 480,
        scale: Int = 4,
        left: Int = 120,
        top: Int = 60,
        rowStride: Int = width,
        inverted: Boolean = false,
        noise: Int = 0,
        rotateQuarterTurns: Int = 0,
    ): LuminanceFrame {
        val light = 210
        val dark = 35
        val random = Random(7)
        val data = ByteArray(rowStride * height) { light.toByte() }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val mx = (x - left) / scale
                val my = (y - top) / scale
                val inside = x >= left && y >= top && mx < matrix.size && my < matrix.size
                var isDark = inside && rotated(matrix, mx, my, rotateQuarterTurns)
                if (inverted && inside) isDark = !isDark
                val base = if (isDark) dark else light
                val value = (base + if (noise > 0) random.nextInt(-noise, noise + 1) else 0).coerceIn(0, 255)
                data[y * rowStride + x] = value.toByte()
            }
        }
        return LuminanceFrame(data, width, height, rowStride)
    }

    private fun rotated(m: QrMatrix, x: Int, y: Int, quarterTurns: Int): Boolean = when (quarterTurns % 4) {
        1 -> m.dark(y, m.size - 1 - x)
        2 -> m.dark(m.size - 1 - x, m.size - 1 - y)
        3 -> m.dark(m.size - 1 - y, x)
        else -> m.dark(x, y)
    }

    @Test
    fun `the pairing code shown on the other phone is read back exactly, including Czech letters`() {
        val text = QrFrameDecoder().decode(frame(QrEncoder.encode(pairingText)))

        assertEquals(pairingText, text)
        val parsed = assertIs<PairingResult.Ok>(Pairing.parse(assertNotNull(text)))
        assertEquals("Jiří Šťastný", parsed.payload.name)
    }

    @Test
    fun `a code held at an angle, inverted or in a noisy frame is still read`() {
        val matrix = QrEncoder.encode(pairingText)
        val decoder = QrFrameDecoder()

        assertEquals(pairingText, decoder.decode(frame(matrix, rotateQuarterTurns = 1)), "rotated by 90 degrees")
        assertEquals(pairingText, decoder.decode(frame(matrix, rotateQuarterTurns = 2)), "upside down")
        assertEquals(pairingText, decoder.decode(frame(matrix, inverted = true)), "light code on a dark background")
        assertEquals(pairingText, decoder.decode(frame(matrix, noise = 40)), "sensor noise")
        assertEquals(pairingText, decoder.decode(frame(matrix, scale = 3, left = 20, top = 30)), "small and off-centre")
    }

    @Test
    fun `rows padded by the camera are read with their row stride`() {
        val matrix = QrEncoder.encode(pairingText)
        val padded = frame(matrix, width = 600, rowStride = 640)

        assertEquals(pairingText, QrFrameDecoder().decode(padded))
    }

    @Test
    fun `the luminance plane of a camera image is packed before decoding`() {
        val node = """{"v":1,"name":"Uzel"}"""
        val matrix = QrEncoder.encode(node)
        val padded = frame(matrix, width = 600, rowStride = 640)
        // The camera's last row may stop at the frame width.
        val plane = ByteBuffer.wrap(padded.data.copyOf(640 * 479 + 600))
        val decoder = QrFrameDecoder()

        assertEquals(node, decoder.decode(plane, width = 600, height = 480, rowStride = 640))
        // the same decoder takes the next frame of another size
        val small = frame(matrix, width = 320, height = 240, scale = 2, left = 40, top = 20)
        assertEquals(node, decoder.decode(ByteBuffer.wrap(small.data), width = 320, height = 240, rowStride = 320))
    }

    @Test
    fun `a plane with interleaved pixels is read pixel by pixel`() {
        val matrix = QrEncoder.encode(pairingText)
        val plain = frame(matrix)
        val interleaved = ByteArray(plain.data.size * 2)
        for (i in plain.data.indices) interleaved[i * 2] = plain.data[i]

        val text = QrFrameDecoder().decode(ByteBuffer.wrap(interleaved), width = 640, height = 480, rowStride = 1280, pixelStride = 2)

        assertEquals(pairingText, text)
    }

    @Test
    fun `a frame without a code gives nothing`() {
        val decoder = QrFrameDecoder()
        val blank = LuminanceFrame(ByteArray(640 * 480) { 128.toByte() }, 640, 480)
        val random = Random(3)
        val noise = LuminanceFrame(ByteArray(640 * 480) { random.nextInt(256).toByte() }, 640, 480)

        assertNull(decoder.decode(blank))
        assertNull(decoder.decode(noise))
        // and a frame with a code right after still works (the reader is reset between frames)
        assertEquals(pairingText, decoder.decode(frame(QrEncoder.encode(pairingText))))
    }

    @Test
    fun `a scan delivers the first accepted code once and reports another code only when it changes`() {
        val session = QrScanSession { Pairing.parse(it) is PairingResult.Ok }

        assertEquals(QrScanSession.Step.Nothing, session.onDecoded(null))
        assertEquals(QrScanSession.Step.Rejected("https://example.org"), session.onDecoded("https://example.org"))
        assertEquals(QrScanSession.Step.Nothing, session.onDecoded("https://example.org"), "the same foreign code does not blink the hint")
        assertEquals(QrScanSession.Step.Accepted(pairingText), session.onDecoded(pairingText))
        assertEquals(QrScanSession.Step.Nothing, session.onDecoded(pairingText), "a code is delivered only once")
    }
}
