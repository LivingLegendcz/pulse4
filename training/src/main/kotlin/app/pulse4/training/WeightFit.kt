@file:Suppress("MagicNumber") // čísla zpráv a polí jsou daná formátem FIT

package app.pulse4.training

import kotlin.math.roundToInt

/** Jedno vážení i se složením těla; co váha nezměřila, je `null`. [key] je stálý klíč vážení v Pulse4. */
data class BodyWeighIn(
    val key: String,
    val atMs: Long,
    val localDate: String,
    val zoneId: String,
    val kg: Double,
    val fatPct: Double? = null,
    val waterPct: Double? = null,
    val muscleKg: Double? = null,
    val boneKg: Double? = null,
)

/**
 * Soubor s váženími pro účet Garmin Connect: jediná cesta, kterou Garmin přijme i tuk, vodu, svaly a kosti. Zprávy a pole
 * jsou stejné, jaké posílají veřejné projekty withings-sync a python-garminconnect (výrobce a zařízení se neuvádějí).
 */
object WeightFit {
    private const val WEIGHT_FILE = 9
    private const val EMPTY_U16 = 0xFFFF

    fun file(weighIns: List<BodyWeighIn>): ByteArray {
        require(weighIns.isNotEmpty())
        val out = FitFile(bigEndian = false, protocol = 0x10, profile = 108)
        out.message(
            0, u32z(3, 0), u32(4, seconds(weighIns.maxOf { it.atMs })), u16(1, EMPTY_U16), u16(2, EMPTY_U16), u16(5, EMPTY_U16),
            enum(0, WEIGHT_FILE),
        )
        out.message(49, u16(0, EMPTY_U16), u8(1, 0xFF))
        for (w in weighIns.sortedBy { it.atMs }) {
            out.message(23, u32(253, seconds(w.atMs)))
            out.message(
                30, u32(253, seconds(w.atMs)), hundredths(0, w.kg), hundredths(1, w.fatPct), hundredths(2, w.waterPct),
                hundredths(4, w.boneKg), hundredths(5, w.muscleKg),
            )
        }
        return out.toByteArray()
    }

    private fun hundredths(num: Int, v: Double?) = u16(num, v?.let { (it * 100).roundToInt() }?.takeIf { it in 1 until EMPTY_U16 - 1 } ?: EMPTY_U16)
    private fun seconds(ms: Long) = ms / 1000 - EPOCH_S
}
