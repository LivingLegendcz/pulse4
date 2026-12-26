package app.pulse4.ui

import app.pulse4.domain.MetricType
import java.time.LocalDate

/**
 * Hodnoty a jednotka jedné řady v porovnání více metrik (Metriky, více vybraných). Jednotka vzniká ve stejné větvi
 * jako hodnoty, takže kg nikdy nedostanou „%“ (H1-08).
 *
 * - Procenta svalů, kostí a beztukové hmoty se počítají z váhy téhož dne (záložně z referenční váhy), stejně jako
 *   kilogramy tuku a vody; dřív se celé období dělilo dnešní váhou. Den bez použitelné váhy v procentech chybí.
 * - „Relativní 0–100“ potřebuje aspoň dvě měření: jediné měření nemá průběh, a dřív se kreslilo jako surová
 *   hodnota se značkou „%“ (7,4 m/s jako „7,4 %“). Taková řada se nekreslí a [Converted.tooFewForRelative] to řekne.
 */
object MultiMetricChart {
    class Converted(val values: List<Double?>, val unit: String, val tooFewForRelative: Boolean)

    private val MASS_SHARE_TYPES = setOf(MetricType.MUSCLE_MASS, MetricType.BONE_MASS, MetricType.FAT_FREE_MASS)
    private val PERCENT_TYPES = setOf(MetricType.BODY_FAT, MetricType.BODY_WATER)
    private val PLAUSIBLE_WEIGHT_KG = 25.0..250.0
    private const val RELATIVE_FLAT = 50.0
    private const val PERCENT = 100.0
    private const val SECONDS_PER_HOUR = 3600.0
    private const val FLAT_SPAN = 1e-6

    @Suppress("LongParameterList")
    fun convert(
        type: MetricType,
        dates: List<LocalDate>,
        values: List<Double?>,
        normalize: Boolean,
        percentBody: Boolean,
        weightsByDate: Map<String, Double>,
        refWeightKg: Double?,
        fmt: Fmt,
        nativeUnit: String,
    ): Converted {
        fun weightOn(i: Int): Double? =
            (dates.getOrNull(i)?.let { weightsByDate[it.toString()] } ?: refWeightKg)?.takeIf { it in PLAUSIBLE_WEIGHT_KG }
        val (physical, unit) = physical(type, values, normalize, percentBody, fmt, nativeUnit, ::weightOn)
        return if (normalize) relative(physical) else Converted(physical, unit, tooFewForRelative = false)
    }

    /** Hodnoty ve fyzikální jednotce řady (h, kg / lb, %, nebo jednotka metriky). */
    @Suppress("LongParameterList")
    private fun physical(
        type: MetricType,
        values: List<Double?>,
        normalize: Boolean,
        percentBody: Boolean,
        fmt: Fmt,
        nativeUnit: String,
        weightOn: (Int) -> Double?,
    ): Pair<List<Double?>, String> = when (type) {
        MetricType.SLEEP_DURATION -> values.map { it?.div(SECONDS_PER_HOUR) } to "h"
        MetricType.WEIGHT -> values.map { it?.let(fmt::convertWeight) } to fmt.weightUnit()
        in MASS_SHARE_TYPES ->
            if (percentBody && !normalize) {
                values.mapIndexed { i, v -> v?.let { kg -> weightOn(i)?.let { w -> kg / w * PERCENT } } } to "%"
            } else {
                values.map { it?.let(fmt::convertWeight) } to fmt.weightUnit()
            }
        in PERCENT_TYPES ->
            if (!normalize && !percentBody) {
                values.mapIndexed { i, v -> v?.let { pct -> weightOn(i)?.let { w -> fmt.convertWeight(w * pct / PERCENT) } } } to
                    fmt.weightUnit()
            } else {
                values to "%"
            }
        else -> values.map { it?.times(fmt.lengthScale(type)) } to nativeUnit
    }

    /** Relativní průběh 0–100 %; s méně než dvěma měřeními se nekreslí nic. */
    private fun relative(physical: List<Double?>): Converted {
        val finite = physical.filterNotNull().filter { it.isFinite() }
        if (finite.size < 2) return Converted(physical.map { null }, "%", tooFewForRelative = finite.isNotEmpty())
        val lo = finite.min()
        val span = finite.max() - lo
        val relative = physical.map { v -> v?.let { if (span > FLAT_SPAN) (it - lo) / span * PERCENT else RELATIVE_FLAT } }
        return Converted(relative, "%", tooFewForRelative = false)
    }
}
