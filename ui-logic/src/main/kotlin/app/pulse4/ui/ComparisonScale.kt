package app.pulse4.ui

/**
 * Osy Y srovnávacího grafu (MultiSeriesLineChart).
 *
 * - „Společná osa“: všechny řady na jednom měřítku; jednotka u popisků jen tehdy, když je pro všechny řady stejná.
 * - „Jen tvar změn“: každá řada má vlastní měřítko. Popisky osy pak patří jedné řadě a hodnoty i jednotka jsou její
 *   (dřív byly hodnoty z první řady v kg a jednotka z první řady vůbec, např. „80,45 ms“, H1-06).
 * - Výchozí režim určují jednotky všech řad: stejná veličina (tep dvou běhů, segmenty těla) je na společné ose, aby
 *   rozdíl úrovní byl vidět; vlastní měřítka jen pro různé jednotky (H1-V05). Počítá se ze všech řad, ne jen
 *   z viditelných, aby skrytí řady v legendě nepřepnulo režim.
 */
object ComparisonScale {
    class Series(val id: String, val unit: String, val values: List<Double?>)

    data class Scale(val lo: Double, val hi: Double) {
        val span: Double get() = (hi - lo).takeIf { it > 1e-9 } ?: 1.0

        /** Poloha hodnoty v grafu: 0 = spodní okraj, 1 = horní. */
        fun fraction(v: Double): Double = (v - lo) / span
    }

    /** [axisSeriesId] = řada, ke které patří popisky osy v režimu vlastních měřítek (null na společné ose). */
    class Plan(
        val scales: Map<String, Scale>,
        val axisSeriesId: String?,
        val axisScale: Scale,
        val axisUnit: String,
        val axisDecimals: Int,
    )

    private val WEIGHT_UNITS = setOf("kg", "lb")
    private val NON_NEGATIVE_UNITS = setOf("%", "h", "kg", "lb", "bpm", "ms", "b.")

    fun units(series: List<Series>): List<String> = series.map { it.unit }.filter { it.isNotBlank() }.distinct()

    fun defaultIndependent(all: List<Series>): Boolean = units(all).size > 1

    fun shared(visible: List<Series>): Scale {
        val finite = visible.flatMap { s -> s.values.filterNotNull().filter { it.isFinite() } }
        val rawLo = finite.minOrNull() ?: 0.0
        val rawHi = finite.maxOrNull() ?: 100.0
        val units = units(visible)
        val minSpan = when (units.singleOrNull()) {
            "kg", "lb" -> 1.0
            "%" -> 2.0
            "bpm", "ms" -> 6.0
            "h" -> 1.0
            else -> 2.0
        }
        val pad = maxOf((rawHi - rawLo).coerceAtLeast(0.0) * 0.14, minSpan / 2.0)
        val nonNegative = units.isNotEmpty() && units.all { it in NON_NEGATIVE_UNITS }
        return Scale((rawLo - pad).coerceAtLeast(if (nonNegative) 0.0 else -10000.0), rawHi + pad)
    }

    fun independent(s: Series): Scale {
        val f = s.values.filterNotNull().filter { it.isFinite() }
        val sMin = f.minOrNull() ?: 0.0
        val sMax = f.maxOrNull() ?: 1.0
        val minSpanForUnit = when (s.unit) {
            "kg", "lb" -> 0.80
            "%" -> 2.0
            "bpm" -> 6.0
            "ms" -> 6.0
            else -> 1.0
        }
        val pad = maxOf((sMax - sMin) * 0.22, minSpanForUnit / 2.0)
        return Scale((sMin - pad).coerceAtLeast(if (s.unit == "%") 0.0 else -10000.0), sMax + pad)
    }

    fun plan(visible: List<Series>, independent: Boolean): Plan {
        val shared = shared(visible)
        val scales = visible.associate { it.id to if (independent) independent(it) else shared }
        // Osa ukazuje přednostně váhu (rozlišení 200 g), jinak první viditelnou řadu; hodnoty i jednotka jsou její.
        val axisSeries = if (independent) visible.firstOrNull { it.unit in WEIGHT_UNITS } ?: visible.firstOrNull() else null
        val axisScale = axisSeries?.let { scales[it.id] } ?: shared
        val axisUnit = axisSeries?.unit ?: units(visible).singleOrNull().orEmpty()
        return Plan(scales, axisSeries?.id, axisScale, axisUnit, decimals(axisUnit, axisScale.span))
    }

    fun decimals(unit: String, span: Double): Int = when {
        unit in WEIGHT_UNITS -> if (span <= 5.0) 2 else 1
        span <= 4.0 -> 2
        unit == "bpm" || unit == "ms" || unit == "b." -> 0
        else -> 1
    }
}
