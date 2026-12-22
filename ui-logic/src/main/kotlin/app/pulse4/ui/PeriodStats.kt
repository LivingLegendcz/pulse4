package app.pulse4.ui

/**
 * „Statistika období“ v detailu metriky: průměr a rozpětí se formátují stejně jako hodnota metriky (přesnost,
 * jednotka, převod na lb), a období bez dat ukáže „—“ místo nuly (H1-10).
 */
object PeriodStats {
    class Text(val average: String, val range: String)

    const val NO_DATA = "—"

    fun of(values: List<Double?>, format: (Double) -> String): Text {
        val finite = values.filterNotNull().filter { it.isFinite() }
        if (finite.isEmpty()) return Text(NO_DATA, NO_DATA)
        return Text(format(finite.average()), "${format(finite.min())} – ${format(finite.max())}")
    }
}
