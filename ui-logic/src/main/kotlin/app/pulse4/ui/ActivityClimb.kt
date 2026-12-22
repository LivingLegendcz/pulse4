package app.pulse4.ui

/**
 * Stoupání a klesání v detailu aktivity. Sdílené grafy jsou u odesílatele zředěné na desítky bodů na řadu, takže
 * stoupání sečtené z nich vychází výrazně menší než skutečné (kopce se zahladí). U sdílené aktivity proto platí jen
 * souhrn odesílatele; pro vybraný úsek a pro klesání, které sdílený souhrn nenese, se ukáže pomlčka, ne zavádějící
 * číslo. U vlastní aktivity patří k vybranému úseku stoupání i klesání téhož úseku (dřív klesání celé aktivity).
 */
object ActivityClimb {
    data class Climb(val ascentM: Double?, val descentM: Double?)

    /**
     * [trackAscentM] a [trackDescentM] jsou spočítané z bodů (celé trasy, nebo vybraného úseku, když [rangeSelected]),
     * [recordAscentM] a [recordDescentM] pocházejí ze souhrnu záznamu (hodinky, u sdílené aktivity odesílatel).
     */
    @Suppress("LongParameterList") // dvě dvojice hodnot a tři přepínače; datová třída navíc by jen přesunula seznam
    fun of(
        isShared: Boolean,
        rangeSelected: Boolean,
        hasTrack: Boolean,
        trackAscentM: Double?,
        trackDescentM: Double?,
        recordAscentM: Double?,
        recordDescentM: Double?,
    ): Climb = when {
        isShared && rangeSelected -> Climb(null, null)
        isShared -> Climb(recordAscentM, recordDescentM)
        rangeSelected && hasTrack -> Climb(trackAscentM, trackDescentM)
        else -> Climb(recordAscentM ?: trackAscentM, recordDescentM ?: trackDescentM)
    }

    /** Rozpětí výšek trasy pro legendu mapy: nejnižší bod, nejvyšší bod a rozdíl, v jednotkách uživatele. */
    data class Span(val low: String, val high: String, val gain: String)

    /**
     * Legenda mapy psala výšky pevně v metrech i při imperiálních jednotkách (zbytek H1-14). Krajní hodnoty se
     * zaokrouhlí v jednotkách uživatele a rozdíl se počítá z nich, aby tři čísla vedle sebe seděla.
     */
    fun span(elevationsM: List<Double>, fmt: Fmt): Span? {
        val finite = elevationsM.filter { it.isFinite() }
        if (finite.isEmpty()) return null
        val low = Math.round(fmt.convertElevation(finite.min()))
        val high = Math.round(fmt.convertElevation(finite.max()))
        val unit = fmt.elevationUnit()
        return Span("$low $unit", "$high $unit", "+${high - low} $unit")
    }

    /** „+120 m“, bez hodnoty pomlčka (ne „+—“ ani „+0 m“). */
    fun up(m: Double?, fmt: Fmt): String = m?.takeIf { it.isFinite() }?.let { "+${fmt.elevation(it)}" } ?: "—"

    /** „-115 m“, bez hodnoty pomlčka. */
    fun down(m: Double?, fmt: Fmt): String = m?.takeIf { it.isFinite() }?.let { "-${fmt.elevation(it)}" } ?: "—"
}
