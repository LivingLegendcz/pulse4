package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.domain.TimeRules
import app.pulse4.domain.WatchWindows
import java.time.LocalDate

/**
 * Slučování měření z hodinek s tím, co už je uložené. Hodinky dělí den do více souborů, tentýž soubor se čte znovu,
 * když povyroste, a stejné soubory přijdou přes Bluetooth i přes USB. „Novější přepíše starší“ proto nestačí:
 * - kroky, kalorie, patra a minuty intenzity: vyšší denní stav vyhrává (čítače jsou kumulativní),
 * - 15minutová okna: části okna ze dvou souborů se zváží podle pokrytého času; soubor, který celé uložené pokrytí
 *   obsahuje (opakované čtení povyrostlého souboru), ho nahradí, aby se nic nezapočítalo dvakrát,
 * - klidový tep a HRV: hodnota hodinek (OK) má přednost před odhadem,
 * - spánek: druhý spánek téhož dne noc nenahradí; kratší z nich se uloží jako zdřímnutí.
 */
object GarminDirectMerge {
    /** Sloučení jednoho řádku s uloženým řádkem téhož ID. Řádky, které spolu souvisí (noc), řeší [mergeAll]. */
    fun merge(existing: MetricObservation?, incoming: MetricObservation): MetricObservation = RowRules.merge(existing, incoming)

    /**
     * ID řádků, které je potřeba načíst z úložiště před [mergeAll]: příchozí řádky a k noci spánku i ostatní řádky
     * téže noci a zdřímnutí, kam se může přesunout kratší spánek.
     */
    fun idsToLoad(incoming: List<MetricObservation>): List<String> {
        val ids = LinkedHashSet<String>()
        incoming.mapTo(ids) { it.id }
        for (night in incoming.filter { it.type == MetricType.SLEEP_DURATION }) {
            val date = night.localDate?.let(LocalDate::parse)
            if (date != null) {
                RowRules.NIGHT_TYPES.mapTo(ids) { GarminDirectIds.of(night.accountId, it, date.toString()) }
                // Uložená noc téhož klíče skončila v den klíče, nebo večer předtím; příchozí v den svého konce.
                setOf(date.toString(), date.minusDays(1).toString(), RowRules.endDate(night))
                    .mapTo(ids) { GarminDirectIds.of(night.accountId, MetricType.SLEEP_NAP, it) }
            }
        }
        return ids.toList()
    }

    /**
     * Sloučí řádky jednoho souboru s uloženým stavem ([existing] podle ID z [idsToLoad]). Vrací jen řádky, které se
     * mají zapsat: změněné, nové, smazané (`deleted`) a zdřímnutí vzniklá přesunem kratšího spánku.
     */
    fun mergeAll(existing: Map<String, MetricObservation>, incoming: List<MetricObservation>): List<MetricObservation> =
        Batch(existing).apply { add(incoming) }.changed()
}

/** Časový rozsah řádku včetně obou krajů. */
private class Span(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
    fun covers(other: Span): Boolean = start <= other.start && end >= other.end
    fun overlaps(other: Span): Boolean = start <= other.end && other.start <= end
}

private fun MetricObservation.span() = Span(startUtcMs, endUtcMs ?: startUtcMs)

private object RowRules {
    val NIGHT_TYPES = listOf(
        MetricType.SLEEP_DURATION, MetricType.SLEEP_DEEP, MetricType.SLEEP_LIGHT, MetricType.SLEEP_REM,
        MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT, MetricType.SLEEP_SCORE,
    )

    private val COUNTERS = WatchWindows.RUNNING_TOTALS + MetricType.STEPS

    fun merge(existing: MetricObservation?, incoming: MetricObservation): MetricObservation = when {
        existing == null || existing.deleted || incoming.deleted -> incoming
        incoming.type in COUNTERS -> runningTotal(existing, incoming)
        incoming.type in WatchWindows.TYPES -> bucket(existing, incoming)
        incoming.type == MetricType.SLEEP_NAP -> nap(existing, incoming)
        incoming.type == MetricType.RESTING_HEART_RATE -> if (restingHeartRateWins(existing, incoming)) incoming else existing
        incoming.type == MetricType.HRV -> if (hrvWins(existing, incoming)) incoming else existing
        incoming.type in NIGHT_TYPES -> if (nightWins(existing, incoming)) incoming else existing
        else -> incoming
    }

    /** Místní den, ve kterém řádek skončil. */
    fun endDate(row: MetricObservation): String = TimeRules.localDate(row.endUtcMs ?: row.startUtcMs, row.zoneId).toString()

    /** Kumulativní čítače: starší (dílčí) soubor nesmí přepsat vyšší denní stav z novějšího souboru. */
    private fun runningTotal(existing: MetricObservation, incoming: MetricObservation): MetricObservation =
        if (existing.value > incoming.value) existing.copy(endUtcMs = maxOf(existing.span().end, incoming.span().end)) else incoming

    /**
     * Průměr 15minutového okna. Rozsah řádku je část okna pokrytá vzorky: kdo pokrývá druhého celého, platí sám;
     * jinak jsou to dvě části okna z různých souborů a zváží se podle pokrytého času.
     */
    private fun bucket(existing: MetricObservation, incoming: MetricObservation): MetricObservation {
        val stored = existing.span()
        val fresh = incoming.span()
        return when {
            fresh.covers(stored) -> incoming
            stored.covers(fresh) -> existing
            else -> incoming.copy(
                startUtcMs = minOf(stored.start, fresh.start),
                endUtcMs = maxOf(stored.end, fresh.end),
                value = (existing.value * stored.length + incoming.value * fresh.length) / (stored.length + fresh.length),
                // Poslední vzorek okna nese ta část, která končí později.
                origin = if (stored.end > fresh.end) existing.origin else incoming.origin,
            )
        }
    }

    /** Denní součet zdřímnutí: další zdřímnutí téhož dne se přičte, opakované čtení téhož se nezapočítá dvakrát. */
    private fun nap(existing: MetricObservation, incoming: MetricObservation): MetricObservation {
        val stored = existing.span()
        val fresh = incoming.span()
        return when {
            fresh.covers(stored) -> incoming
            stored.covers(fresh) -> existing
            stored.overlaps(fresh) -> if (fresh.length >= stored.length) incoming else existing
            else -> incoming.copy(
                startUtcMs = minOf(stored.start, fresh.start),
                endUtcMs = maxOf(stored.end, fresh.end),
                value = existing.value + incoming.value,
                quality = if (existing.quality == Quality.OK) incoming.quality else existing.quality,
            )
        }
    }

    /** Hodnota dne (OK) má přednost před odhadem ze sedmidenního průměru; mezi stejně kvalitními vyhrává pozdější záznam. */
    private fun restingHeartRateWins(existing: MetricObservation, incoming: MetricObservation): Boolean {
        val existingIsDayValue = existing.quality == Quality.OK
        val incomingIsDayValue = incoming.quality == Quality.OK
        return if (existingIsDayValue == incomingIsDayValue) incoming.startUtcMs >= existing.startUtcMs else incomingIsDayValue
    }

    /** Noční průměr z hodinek (OK) odhad ze vzorků nikdy nepřepíše; mezi odhady vyhrává delší řada vzorků. */
    private fun hrvWins(existing: MetricObservation, incoming: MetricObservation): Boolean = when {
        incoming.quality == Quality.OK -> true
        existing.quality == Quality.OK -> false
        else -> incoming.span().length >= existing.span().length
    }

    /**
     * Dva spánky téhož dne. Překrývají-li se, je to tatáž noc načtená znovu a platí novější čtení (jen odhad bez fází
     * nepřepíše noc s fázemi). Nepřekrývají-li se, zůstává delší.
     */
    fun nightWins(existing: MetricObservation, incoming: MetricObservation): Boolean {
        val stored = existing.span()
        val fresh = incoming.span()
        val downgrade = incoming.type == MetricType.SLEEP_DURATION && existing.quality == Quality.OK && incoming.quality != Quality.OK
        return if (stored.overlaps(fresh)) !downgrade else fresh.length >= stored.length
    }
}

/** Stav jedné dávky: uložené řádky doplňované o to, co dávka mění. */
private class Batch(existing: Map<String, MetricObservation>) {
    private val state = HashMap(existing)
    private val changed = LinkedHashMap<String, MetricObservation>()

    fun changed(): List<MetricObservation> = changed.values.toList()

    fun add(incoming: List<MetricObservation>) {
        val (night, other) = incoming.partition { it.type in RowRules.NIGHT_TYPES }
        night.groupBy { it.accountId to it.localDate }.values.forEach(::mergeNight)
        other.forEach { put(RowRules.merge(state[it.id], it)) }
    }

    private fun put(row: MetricObservation) {
        if (state[row.id] == row) return
        state[row.id] = row
        changed[row.id] = row
    }

    private fun mergeNight(group: List<MetricObservation>) {
        val night = group.firstOrNull { it.type == MetricType.SLEEP_DURATION }
        val stored = night?.let { state[it.id] }?.takeUnless { it.deleted }
        when {
            night == null -> group.forEach { put(RowRules.merge(state[it.id], it)) }
            stored == null -> replaceNight(group)
            stored.span().overlaps(night.span()) -> if (RowRules.nightWins(stored, night)) replaceNight(group)
            RowRules.nightWins(stored, night) -> {
                demote(stored)
                replaceNight(group)
            }
            else -> demote(night)
        }
    }

    /** Zapíše řádky noci a smaže uložené řádky téže noci, které nová noc nenese (např. skóre z dřívějšího čtení). */
    private fun replaceNight(group: List<MetricObservation>) {
        val first = group.first()
        val date = first.localDate
        val present = group.map { it.type }.toSet()
        group.forEach(::put)
        if (date != null) {
            RowRules.NIGHT_TYPES.filterNot { it in present }
                .mapNotNull { state[GarminDirectIds.of(first.accountId, it, date)] }
                .filterNot { it.deleted }
                .forEach { put(it.copy(deleted = true)) }
        }
    }

    /** Kratší ze dvou nepřekrývajících se spánků téhož dne se uloží jako zdřímnutí v den, kdy skončil. */
    private fun demote(night: MetricObservation) {
        val date = RowRules.endDate(night)
        val nap = night.copy(id = GarminDirectIds.of(night.accountId, MetricType.SLEEP_NAP, date), type = MetricType.SLEEP_NAP, localDate = date)
        put(RowRules.merge(state[nap.id], nap))
    }
}
