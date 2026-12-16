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
        val (physical, unit) = when {
            type == MetricType.SLEEP_DURATION -> values.map { it?.div(3600.0) } to "h"
            type == MetricType.WEIGHT -> values.map { it?.let(fmt::convertWeight) } to fmt.weightUnit()
            type in MASS_SHARE_TYPES && percentBody && !normalize ->
                values.mapIndexed { i, v -> v?.let { kg -> weightOn(i)?.let { w -> kg / w * 100.0 } } } to "%"
            type in MASS_SHARE_TYPES -> values.map { it?.let(fmt::convertWeight) } to fmt.weightUnit()
            type in PERCENT_TYPES && !normalize && !percentBody ->
                values.mapIndexed { i, v -> v?.let { pct -> weightOn(i)?.let { w -> fmt.convertWeight(w * pct / 100.0) } } } to fmt.weightUnit()
            type in PERCENT_TYPES -> values to "%"
            else -> values to nativeUnit
        }
        if (!normalize) return Converted(physical, unit, tooFewForRelative = false)
        val finite = physical.filterNotNull().filter { it.isFinite() }
        if (finite.size < 2) return Converted(physical.map { null }, "%", tooFewForRelative = finite.isNotEmpty())
        val lo = finite.min()
        val span = finite.max() - lo
        val relative = physical.map { v -> v?.let { if (span > 1e-6) (it - lo) / span * 100.0 else RELATIVE_FLAT } }
        return Converted(relative, "%", tooFewForRelative = false)
    }
}
