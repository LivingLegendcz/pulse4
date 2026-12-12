@file:Suppress("MagicNumber") // rozložení charakteristiky je dané specifikací Bluetooth SIG

package app.pulse4.ble.hr

import java.util.UUID
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/** UUID standardní služby Heart Rate (Bluetooth SIG Assigned Numbers). */
object HeartRateGatt {
    private fun sig(short: Int): UUID = UUID.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(short))

    val SERVICE: UUID = sig(0x180D)
    val MEASUREMENT: UUID = sig(0x2A37)
    val BODY_SENSOR_LOCATION: UUID = sig(0x2A38)
    val CONTROL_POINT: UUID = sig(0x2A39)
    val CCCD: UUID = sig(0x2902)
}

enum class SensorContact { NOT_SUPPORTED, NOT_DETECTED, DETECTED }

enum class BodySensorLocation(val code: Int) {
    OTHER(0), CHEST(1), WRIST(2), FINGER(3), HAND(4), EAR_LOBE(5), FOOT(6);

    companion object {
        fun parse(bytes: ByteArray): BodySensorLocation? = bytes.firstOrNull()?.toInt()?.and(0xFF)?.let { c -> entries.firstOrNull { it.code == c } }
    }
}

/**
 * Hodnota charakteristiky Heart Rate Measurement (0x2A37):
 * příznaky u8 (bit 0 = tep jako u16, bity 1–2 = kontakt senzoru, bit 3 = energie, bit 4 = RR intervaly),
 * tep u8/u16, volitelně energie u16 (kJ), pak libovolný počet RR intervalů u16 v jednotkách 1/1024 s.
 */
data class HeartRateMeasurement(
    val bpm: Int,
    val contact: SensorContact,
    val energyKj: Int?,
    val rrMs: List<Double>,
) {
    companion object {
        /** Zkrácená nebo nesmyslná data vrátí `null` (senzor je nedůvěryhodný vstup), nikdy nevyhodí výjimku. */
        @Suppress("ReturnCount", "CyclomaticComplexMethod") // větve odpovídají příznakům ze specifikace
        fun parse(bytes: ByteArray): HeartRateMeasurement? {
            if (bytes.isEmpty()) return null
            val flags = bytes[0].toInt() and 0xFF
            var i = 1
            fun u8(): Int? = if (i < bytes.size) (bytes[i++].toInt() and 0xFF) else null
            fun u16(): Int? = if (i + 1 < bytes.size) ((bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)).also { i += 2 } else null
            val bpm = (if (flags and 0x01 != 0) u16() else u8()) ?: return null
            val contact = when ((flags ushr 1) and 0x03) {
                2 -> SensorContact.NOT_DETECTED
                3 -> SensorContact.DETECTED
                else -> SensorContact.NOT_SUPPORTED
            }
            val energy = if (flags and 0x08 != 0) u16() ?: return null else null
            val rr = ArrayList<Double>()
            if (flags and 0x10 != 0) {
                while (true) {
                    val v = u16() ?: break
                    rr += v * 1000.0 / 1024.0
                }
            }
            return HeartRateMeasurement(bpm, contact, energy, rr)
        }
    }
}

/** Výsledek čištění RR řady. */
data class CleanRr(val rrMs: List<Double>, val artifacts: Int, val total: Int) {
    val artifactPct: Double get() = if (total == 0) 0.0 else artifacts * 100.0 / total
}

/**
 * Čištění RR intervalů před výpočtem HRV. Interval je artefakt (vynechaný úder, extrasystola, šum pásu), když
 * (1) je mimo fyziologické meze 300–2000 ms (200–30 tepů/min), nebo
 * (2) se od mediánu okolních 5 intervalů na každou stranu liší o víc než [maxRelativeDeviation] (výchozí 20 %).
 * Artefakty se vynechávají, neinterpolují; RMSSD se pak počítá jen z dvojic sousedních platných úderů
 * (viz [HrvCalculator]), takže vynechání nevytvoří falešný skok.
 */
class RrCleaner(private val maxRelativeDeviation: Double = 0.20, private val window: Int = 5) {
    fun clean(rr: List<Double>): CleanRr {
        val f = flags(rr)
        return CleanRr(rr.filterIndexed { i, _ -> f[i] }, f.count { !it }, rr.size)
    }

    /** `true` = platný interval. */
    fun flags(rr: List<Double>): BooleanArray = BooleanArray(rr.size) { i ->
        val v = rr[i]
        if (!v.isFinite() || v < MIN_RR_MS || v > MAX_RR_MS) return@BooleanArray false
        val neighbours = (maxOf(0, i - window)..minOf(rr.lastIndex, i + window)).filter { it != i }.map { rr[it] }
            .filter { it in MIN_RR_MS..MAX_RR_MS }
        if (neighbours.size < 2) return@BooleanArray true
        val median = neighbours.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
        abs(v - median) / median <= maxRelativeDeviation
    }

    companion object {
        const val MIN_RR_MS = 300.0
        const val MAX_RR_MS = 2000.0
    }
}

data class HrvResult(
    val rmssdMs: Double,
    val lnRmssd: Double,
    val sdnnMs: Double,
    val pnn50Pct: Double,
    val meanRrMs: Double,
    val meanHr: Double,
    val beats: Int,
    val artifactPct: Double,
)

/**
 * Časové ukazatele HRV (Task Force ESC/NASPE 1996): RMSSD z rozdílů po sobě jdoucích platných úderů, SDNN
 * (výběrová směrodatná odchylka), pNN50, průměrný RR a tep. Vyžaduje aspoň [minIntervals] platných intervalů
 * a [minCleanDurationMs] čistého záznamu, jinak vrací `null` (krátký záznam dává zavádějící RMSSD).
 */
class HrvCalculator(
    private val cleaner: RrCleaner = RrCleaner(),
    private val minIntervals: Int = 30,
    private val minCleanDurationMs: Double = 60_000.0,
) {
    @Suppress("ReturnCount")
    fun compute(rr: List<Double>): HrvResult? {
        val flags = cleaner.flags(rr)
        val clean = rr.filterIndexed { i, _ -> flags[i] }
        if (clean.size < minIntervals || clean.sum() < minCleanDurationMs) return null
        // Rozdíly jen mezi skutečně sousedními platnými údery (artefakt mezi nimi dvojici ruší).
        val diffs = (1 until rr.size).filter { flags[it] && flags[it - 1] }.map { rr[it] - rr[it - 1] }
        if (diffs.size < minIntervals - 1) return null
        val rmssd = sqrt(diffs.sumOf { it * it } / diffs.size)
        val mean = clean.average()
        val sdnn = sqrt(clean.sumOf { (it - mean) * (it - mean) } / (clean.size - 1))
        val pnn50 = diffs.count { abs(it) > 50.0 } * 100.0 / diffs.size
        return HrvResult(
            rmssdMs = rmssd,
            lnRmssd = ln(rmssd),
            sdnnMs = sdnn,
            pnn50Pct = pnn50,
            meanRrMs = mean,
            meanHr = 60_000.0 / mean,
            beats = clean.size,
            artifactPct = (rr.size - clean.size) * 100.0 / rr.size,
        )
    }
}
