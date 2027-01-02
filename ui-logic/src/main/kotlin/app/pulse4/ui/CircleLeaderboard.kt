package app.pulse4.ui

import app.pulse4.domain.tr

/**
 * Žebříček členů kruhu pro jednu metriku (H1-V08).
 *
 * Dřív se řadilo podle poslední hodnoty každého člena v okně, i když byla z jiného dne (týden stará HRV porazila
 * dnešní). Teď se řadí podle hodnot jednoho dne: posledního dne, kdy hodnotu mají všichni členové s daty. Když takový
 * den není, řadí se podle průměru za okno. U každého člena je vidět den jeho poslední hodnoty a prázdný stav říká
 * proč: metriku nesdílí, v okně nic nepřišlo, nebo zatím nesdílí žádná denní data.
 */
object CircleLeaderboard {
    enum class Basis { COMMON_DAY, WINDOW_AVERAGE, NONE }

    /** Proč člen nemá v okně žádnou hodnotu. */
    enum class Gap { NONE, NO_DATA_IN_WINDOW, NOT_SHARING_FIELD, NOTHING_SHARED }

    /** Vstup: hodnoty člena po dnech osy [build] (už v jednotkách zobrazení). */
    class Member(
        val id: String,
        val values: List<Double?>,
        val gap: Gap = Gap.NONE,
        /** Nejnovější den mimo okno, kdy člen metriku sdílel (u [Gap.NO_DATA_IN_WINDOW]). */
        val lastSharedDay: String? = null,
    )

    data class Entry(
        val memberId: String,
        /** Hodnota pro pořadí a zobrazení: hodnota společného dne, nebo průměr za okno. */
        val shown: Double?,
        /** Den hodnoty [shown]; `null` = průměr za okno. */
        val shownDay: String?,
        val latestDay: String?,
        val average: Double?,
        val min: Double?,
        val max: Double?,
        val count: Int,
        val rank: Int?,
        val gap: Gap,
        val lastSharedDay: String?,
    )

    data class Board(val entries: List<Entry>, val basis: Basis, val commonDay: String?)

    /**
     * [ranked] = metrika se řadí (u složení těla ne: pořadí zůstane podle vstupu a [Entry.shown] je poslední hodnota).
     * [lowerIsBetter] = nižší hodnota je lepší (klidový tep).
     */
    fun build(dates: List<String>, members: List<Member>, ranked: Boolean, lowerIsBetter: Boolean): Board {
        val withData = members.filter { m -> m.values.any { it.isUsable() } }
        val commonIdx = if (ranked) commonDayIndex(dates, withData) else null
        val basis = when {
            withData.isEmpty() -> Basis.NONE
            !ranked -> Basis.NONE
            commonIdx != null -> Basis.COMMON_DAY
            else -> Basis.WINDOW_AVERAGE
        }
        val entries = members.map { m -> entry(m, dates, ranked, commonIdx) }
        if (!ranked) return Board(entries, basis, null)
        val order = compareBy<Entry> { it.shown == null }
            .thenBy { e -> e.shown?.let { if (lowerIsBetter) it else -it } ?: 0.0 }
        return Board(withRanks(entries.sortedWith(order)), basis, commonIdx?.let { dates.getOrNull(it) })
    }

    /** Stejná hodnota je stejné místo (1., 1., 3.); pořadí vstupu nesmí rozhodnout, kdo z dvojice „vyhrál“. */
    private fun withRanks(sorted: List<Entry>): List<Entry> {
        var position = 0
        var rank = 0
        var previous: Double? = null
        return sorted.map { e ->
            val shown = e.shown ?: return@map e
            position++
            if (shown != previous) rank = position
            previous = shown
            e.copy(rank = rank)
        }
    }

    private fun Double?.isUsable(): Boolean = this != null && isFinite()

    /** Poslední den osy, kdy mají hodnotu všichni členové s daty. */
    private fun commonDayIndex(dates: List<String>, withData: List<Member>): Int? {
        if (withData.isEmpty()) return null
        return dates.indices.reversed().firstOrNull { i -> withData.all { it.values.getOrNull(i).isUsable() } }
    }

    private fun entry(m: Member, dates: List<String>, ranked: Boolean, commonIdx: Int?): Entry {
        val usable = m.values.withIndex().filter { it.value.isUsable() }
        val finite = usable.mapNotNull { it.value }
        val latest = usable.lastOrNull()
        val average = finite.takeIf { it.isNotEmpty() }?.average()
        val (shown, shownDay) = when {
            finite.isEmpty() -> null to null
            !ranked -> latest?.value to latest?.let { dates.getOrNull(it.index) }
            commonIdx != null -> m.values.getOrNull(commonIdx) to dates.getOrNull(commonIdx)
            else -> average to null
        }
        return Entry(
            memberId = m.id,
            shown = shown,
            shownDay = shownDay,
            latestDay = latest?.let { dates.getOrNull(it.index) },
            average = average,
            min = finite.minOrNull(),
            max = finite.maxOrNull(),
            count = finite.size,
            rank = null,
            gap = if (finite.isEmpty()) m.gap.takeIf { it != Gap.NONE } ?: Gap.NO_DATA_IN_WINDOW else Gap.NONE,
            lastSharedDay = m.lastSharedDay,
        )
    }

    /** Podtitulek člena: odkud hodnoty jsou a proč chybí. */
    fun memberStatus(e: Entry, isMe: Boolean, windowDays: Int, fmt: Fmt): String = when {
        e.count > 0 && isMe -> tr("Moje měření · poslední ${fmt.date(e.latestDay)}", "My measurements · last ${fmt.date(e.latestDay)}")
        e.count > 0 -> tr(
            "Sdíleno ${e.count}/${CzechPlural.days(windowDays)} · poslední ${fmt.date(e.latestDay)}",
            "Shared ${e.count}/${CzechPlural.days(windowDays)} · last ${fmt.date(e.latestDay)}",
        )
        isMe -> tr("Bez vlastního měření za ${CzechPlural.days(windowDays)}", "No measurement of your own in ${CzechPlural.days(windowDays)}")
        e.gap == Gap.NOT_SHARING_FIELD -> tr("Tuto metriku nesdílí", "Does not share this metric")
        e.gap == Gap.NOTHING_SHARED -> tr("Zatím nesdílí denní data", "Does not share daily data yet")
        else -> tr(
            "Žádná data za ${CzechPlural.days(windowDays)}",
            "No data in ${CzechPlural.days(windowDays)}",
        ) + (e.lastSharedDay?.let { tr(" · naposledy ${fmt.date(it)}", " · last ${fmt.date(it)}") } ?: "")
    }

    /** Pod hodnotou: ke kterému dni patří, nebo že jde o průměr. */
    fun valueNote(e: Entry, fmt: Fmt): String? = when {
        e.shown == null -> null
        e.shownDay != null -> fmt.date(e.shownDay)
        else -> tr("Ø za období", "Avg. for the period")
    }

    /** Vysvětlení pořadí pod nadpisem žebříčku. */
    fun basisNote(board: Board, fmt: Fmt): String? = when (board.basis) {
        Basis.COMMON_DAY -> tr(
            "Pořadí podle hodnot ze dne ${fmt.date(board.commonDay)}, kdy mají data všichni, kdo je sdílí.",
            "Ranking by the values of ${fmt.date(board.commonDay)}, when everyone who shares them has data.",
        )
        Basis.WINDOW_AVERAGE -> tr(
            "Členové nemají společný den s daty, pořadí je podle průměru za období.",
            "The members have no common day with data, the ranking uses the average for the period.",
        )
        Basis.NONE -> null
    }
}
