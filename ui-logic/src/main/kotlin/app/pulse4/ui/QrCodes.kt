package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.nio.ByteBuffer

/**
 * Čtverec QR kódu jako mřížka modulů včetně tichého okraje: `dark(x, y)` je tmavý modul.
 * Aplikace z něj kreslí bitmapu; JVM testy z něj skládají snímky pro [QrFrameDecoder].
 */
class QrMatrix internal constructor(val size: Int, private val modules: BooleanArray) {
    fun dark(x: Int, y: Int): Boolean = modules[y * size + x]
}

/** Vytváření QR kódů aplikace (párovací kód, konfigurace uzlu). */
object QrEncoder {
    /** Tichý okraj v modulech; čtyři moduly doporučuje norma, dva stačí na displeji a kód je větší. */
    private const val QUIET_ZONE = 2

    /**
     * Text se kóduje v UTF-8 s označením ECI, takže jméno s diakritikou („Jiří“) přečte každá čtečka beze změny.
     * (Dřívější kódování ISO-8859-1 nahradilo znaky mimo Latin-1 otazníkem.) Oprava chyb M snese odlesk displeje.
     */
    fun encode(text: String): QrMatrix {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to Charsets.UTF_8.name(),
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to QUIET_ZONE,
        )
        // Rozměr 0 = jeden pixel na modul; vykreslení zvětšuje bez rozmazání.
        val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val size = bits.width
        return QrMatrix(size, BooleanArray(size * size) { i -> bits.get(i % size, i / size) })
    }
}

/**
 * Jasová rovina jednoho snímku kamery (rovina Y formátu YUV_420_888). Řádek má [rowStride] bajtů, z nichž
 * platných je [width]; poslední řádek smí být kratší než [rowStride].
 */
class LuminanceFrame(val data: ByteArray, val width: Int, val height: Int, val rowStride: Int = width) {
    init {
        require(width > 0 && height > 0) { tr("prázdný snímek", "empty frame") }
        require(rowStride >= width) { "rowStride < width" }
        require(data.size >= rowStride * (height - 1) + width) { tr("snímek je kratší, než říkají rozměry", "the frame is shorter than its dimensions say") }
    }
}

/**
 * Čtení QR kódu ze snímků kamery jen v paměti telefonu (ZXing, bez Google Play služeb, ML Kitu a sítě).
 * Jedna instance patří jednomu vláknu analýzy: drží čtečku a vyrovnávací paměť pro další snímek.
 */
class QrFrameDecoder {
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
                // Světlý kód na tmavém pozadí (inverzní QR) z jiných aplikací.
                DecodeHintType.ALSO_INVERTED to true,
            ),
        )
    }
    private var packed = ByteArray(0)
    private var turned = ByteArray(0)

    /**
     * Text QR kódu ve snímku, nebo `null`, když v něm žádný čitelný kód není. Několik kódů ze sta ZXing nepřečte,
     * když jsou ve snímku přesně rovně; tentýž snímek vzhůru nohama už ano, proto druhý pokus.
     */
    fun decode(frame: LuminanceFrame): String? = read(frame) ?: read(upsideDown(frame))

    private fun upsideDown(frame: LuminanceFrame): LuminanceFrame {
        val size = frame.width * frame.height
        if (turned.size != size) turned = ByteArray(size)
        for (y in 0 until frame.height) {
            for (x in 0 until frame.width) turned[size - 1 - y * frame.width - x] = frame.data[y * frame.rowStride + x]
        }
        return LuminanceFrame(turned, frame.width, frame.height)
    }

    private fun read(frame: LuminanceFrame): String? {
        val source = PlanarYUVLuminanceSource(
            frame.data, frame.rowStride, frame.height, 0, 0, frame.width, frame.height, false,
        )
        // ZXing hlásí „kód nenalezen“ výjimkou; na neobvyklém obraze výjimečně i jinou. Snímek se pak jen přeskočí.
        val result = runCatchingCancellable { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))) }.getOrNull()
        reader.reset()
        return result?.text?.takeIf { it.isNotEmpty() }
    }

    /**
     * Rovina Y tak, jak ji vydá kamera: [plane] začíná prvním pixelem, řádky jsou po [rowStride] bajtech a
     * sousední pixely po [pixelStride] bajtech. Rovina se zkopíruje do souvislé paměti (opakovaně použité).
     * Snímek, jehož rozměry neodpovídají datům, se přeskočí (`null`): výjimka ve vlákně analýzy by shodila aplikaci.
     */
    fun decode(plane: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int = 1): String? {
        if (!fits(plane.remaining(), width, height, rowStride, pixelStride)) return null
        val needed = width * height
        if (packed.size != needed) packed = ByteArray(needed)
        val src = plane.duplicate()
        val base = src.position()
        for (y in 0 until height) {
            val rowStart = base + y * rowStride
            if (pixelStride == 1) {
                src.position(rowStart)
                src.get(packed, y * width, width)
            } else {
                for (x in 0 until width) packed[y * width + x] = src.get(rowStart + x * pixelStride)
            }
        }
        return decode(LuminanceFrame(packed, width, height))
    }

    private fun fits(available: Int, width: Int, height: Int, rowStride: Int, pixelStride: Int): Boolean {
        val sized = width in 1..MAX_SIDE && height in 1..MAX_SIDE
        if (!sized || pixelStride <= 0) return false
        val lastRow = (width.toLong() - 1) * pixelStride + 1
        return rowStride >= lastRow && available >= rowStride.toLong() * (height - 1) + lastRow
    }

    private companion object {
        /** Větší snímek čtečka nežádá (analýza běží kolem 720p); strop chrání před nesmyslnými rozměry. */
        const val MAX_SIDE = 8192
    }
}

/**
 * Jedno skenování: kód, který volající přijme, se vydá jednou; nepřijatý kód (jiný QR) se ohlásí jen při první
 * změně, aby nápověda neblikala s každým snímkem.
 */
class QrScanSession(private val accepts: (String) -> Boolean) {
    sealed interface Step {
        /** Kód je ten, který volající čeká; skenování končí. */
        data class Accepted(val text: String) : Step

        /** Čitelný kód, ale jiný, než volající čeká (např. adresa webu místo párovacího kódu). */
        data class Rejected(val text: String) : Step

        /** Nic nového: žádný kód, opakovaný nepřijatý kód, nebo skenování už skončilo. */
        data object Nothing : Step
    }

    private var done = false
    private var lastRejected: String? = null

    fun onDecoded(text: String?): Step = when {
        done || text == null || text == lastRejected -> Step.Nothing
        accepts(text) -> {
            done = true
            Step.Accepted(text)
        }
        else -> {
            lastRejected = text
            Step.Rejected(text)
        }
    }
}
