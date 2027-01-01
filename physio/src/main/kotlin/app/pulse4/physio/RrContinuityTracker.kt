package app.pulse4.physio

import kotlin.math.roundToInt

/**
 * Hlídá, jestli součet doručených RR intervalů drží krok s časem příchodu zpráv ze senzoru.
 *
 * Úder, který se do aplikace nedostal (zpráva bez RR, zahozená zpráva, výpadek přenosu), není
 * v řadě RR vidět: další interval se zařadí hned za poslední doručený a rozdíl mezi nimi by se
 * počítal jako rozdíl sousedních úderů. Čas ale chybí: od posledního doručeného úderu do příchodu
 * zprávy uplyne o délku ztracených úderů víc než obvykle.
 *
 * Zpoždění `čas příchodu − součet RR` se měří vůči nejmenší hodnotě z posledních zpráv (tím se
 * vyruší neznámý posun hodin i pomalý drift). Bez ztráty je zpoždění po doručení úderu nejvýš
 * jeden interval; mezera se hlásí, až když přesáhne nejdelší nedávný interval o [toleranceMs]
 * (příchod zpráv kolísá o interval spojení a vytížení telefonu). Výpadek dvou a více úderů se
 * tak pozná vždy, výpadek jediného úderu ve většině případů.
 */
internal class RrContinuityTracker(private val toleranceMs: Double = DEFAULT_TOLERANCE_MS) {
    private val offsets = ArrayDeque<Double>()
    private val recentRr = ArrayDeque<Double>()
    private var deliveredMs = 0.0

    /**
     * Kolik úderů chybí před zprávou [m]: přesně, když to zdroj ví, jinak odhad. Měří se časem příchodu zprávy, ne
     * zpracování: dávka zpráv zpracovaná po zdržení není výpadek úderů.
     */
    fun lostBefore(m: HeartRateMeasurement, nowMs: Long): Int {
        val estimated = onIntervals(m.receivedAtMs ?: nowMs, m.rrIntervalsMs)
        return m.lostBeats ?: estimated
    }

    /**
     * Zaznamená zprávu s RR intervaly doručenou v čase [nowMs].
     * @return odhad počtu úderů, které chybí před intervaly této zprávy (0 = řada navazuje).
     */
    fun onIntervals(nowMs: Long, rrMs: List<Double>): Int {
        val plausible = rrMs.filter { it.isFinite() && it > 0 }
        if (plausible.isEmpty()) return 0
        deliveredMs += plausible.sum()
        plausible.forEach { push(recentRr, it.coerceAtMost(MAX_REFERENCE_RR_MS), RECENT_RR) }
        val offset = nowMs - deliveredMs
        val lag = offset - (offsets.minOrNull() ?: offset)
        var missing = 0
        if (lag > recentRr.max() + toleranceMs) {
            // Proti obvyklému (průměrnému) zpoždění posledních zpráv chybí právě čas ztracených úderů;
            // podle fáze úderu vůči zprávě se odhad může lišit o jeden úder.
            val typicalRr = recentRr.sorted()[recentRr.size / 2]
            missing = ((offset - offsets.average()) / typicalRr).roundToInt().coerceAtLeast(1)
            offsets.clear()
        }
        push(offsets, offset, RECENT_MESSAGES)
        return missing
    }

    private fun push(queue: ArrayDeque<Double>, value: Double, limit: Int) {
        queue.addLast(value)
        if (queue.size > limit) queue.removeFirst()
    }

    companion object {
        const val DEFAULT_TOLERANCE_MS = 250.0
        private const val RECENT_MESSAGES = 30
        private const val RECENT_RR = 10
        private const val MAX_REFERENCE_RR_MS = 2000.0
    }
}
