package app.pulse4.physio

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MorningHrvDay
import app.pulse4.domain.Quality
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Trend ranní HRV vůči osobnímu pásmu. Pracuje s lnRMSSD (rozdělení RMSSD je pravostranně zešikmené).
 *
 * Hodnotí se **7denní klouzavý průměr**, ne jedno ráno: jednotlivé ranní měření kolísá ze dne na den
 * o zhruba 10 % i beze změny stavu (Buchheit 2014, Front Physiol 5:73), takže jedna hodnota proti
 * úzkému pásmu by „pod pásmem“ hlásila skoro každé třetí běžné ráno (31 % při ±0,5 SD).
 * - Osobní pásmo = průměr ± 0,5 SD denních hodnot za posledních [BASELINE_DAYS] dní bez dneška
 *   (nejmenší smysluplná změna, SWC), aspoň [MIN_HISTORY] dní.
 * - Stav = poloha 7denního průměru (aspoň [MIN_RECENT] hodnoty za 7 dní) vůči pásmu. Tak pracují
 *   Plews et al. 2012 (Eur J Appl Physiol 112:3729) a studie tréninku řízeného HRV
 *   (Vesterinen et al. 2016, Javaloyes et al. 2019).
 * - Dnešní hodnota je jen informace. Samostatně vede k doporučení jen tehdy, když je dva dny po sobě
 *   pod průměrem − 1 SD (denní pravidlo podle Kiviniemi et al. 2007, Eur J Appl Physiol 101:743).
 *
 * Na ustálených datech (bez jakékoli změny stavu) hlásí 7denní průměr „pod pásmem“ asi v 9 % dní
 * při denním měření a nezávislých dnech; při měření 4 dny v týdnu nebo při běžné závislosti
 * sousedních dní (autokorelace 0,3–0,5) ve 14–21 % dní.
 */
object MorningHrvTrend {
    enum class Status { BELOW, WITHIN, ABOVE, NOT_ENOUGH_DATA }

    data class Evaluation(
        /** Poloha 7denního průměru vůči osobnímu pásmu. */
        val status: Status,
        /** Průměr posledních 7 dní (geometrický, ms) včetně dneška, pokud jsou aspoň [MIN_RECENT] hodnoty. */
        val baseline7Ms: Double?,
        val normalLowMs: Double?,
        val normalHighMs: Double?,
        /** Počet dní s měřením v základním období (bez dneška). */
        val historyCount: Int,
        /** Počet dní s měřením za posledních 7 dní včetně dneška. */
        val recentCount: Int = 0,
        /** Dnešní hodnota (ms); jen pro zobrazení, stav se z ní neurčuje. */
        val todayMs: Double? = null,
        /** Dnes i včera byla denní hodnota pod průměrem − 1 SD základního období. */
        val twoLowDays: Boolean = false,
    ) {
        /** Doporučení ubrat: jen při 7denním průměru pod pásmem, nebo po dvou výrazně nízkých dnech za sebou. */
        val adviseEasierDay: Boolean get() = status == Status.BELOW || twoLowDays
    }

    /** Nejmenší počet dní základního období, od kterého je pásmo stabilní (SD ze 14 hodnot má chybu kolem 19 %). */
    const val MIN_HISTORY = 14

    /** Nejmenší počet měření za 7 dní pro klouzavý průměr. */
    const val MIN_RECENT = 3

    /** Délka základního období ve dnech. */
    const val BASELINE_DAYS = 60

    private const val RECENT_DAYS = 7L
    private const val BAND_SD = 0.5
    private const val LOW_DAY_SD = 1.0

    /**
     * @param dailyRmssd denní hodnoty RMSSD (ms) podle data, nejvýše jedna na den, včetně dneška
     *   (viz [dailyValues]; podezřelá měření do nich nepatří).
     */
    fun evaluate(
        dailyRmssd: Map<LocalDate, Double>,
        today: LocalDate,
        baselineDays: Int = BASELINE_DAYS,
    ): Evaluation {
        val ln = dailyRmssd.filterValues { it.isFinite() && it > 0 }.mapValues { ln(it.value) }
        val recent = week(ln, today)
        val rolling = if (recent.size >= MIN_RECENT) recent.average() else null
        val history = ln.filterKeys { it.isBefore(today) && !it.isBefore(today.minusDays(baselineDays.toLong())) }.values
        val todayMs = dailyRmssd[today]?.takeIf { today in ln }
        if (history.size < MIN_HISTORY) {
            return Evaluation(Status.NOT_ENOUGH_DATA, rolling?.let(::exp), null, null, history.size, recent.size, todayMs)
        }
        val mean = history.average()
        val sd = sqrt(history.sumOf { (it - mean) * (it - mean) } / (history.size - 1))
        val low = mean - BAND_SD * sd
        val high = mean + BAND_SD * sd
        val status = when {
            rolling == null -> Status.NOT_ENOUGH_DATA
            rolling < low -> Status.BELOW
            rolling > high -> Status.ABOVE
            else -> Status.WITHIN
        }
        val lowDay = mean - LOW_DAY_SD * sd
        val twoLowDays = listOf(today, today.minusDays(1)).all { day -> ln[day]?.let { it < lowDay } == true }
        return Evaluation(status, rolling?.let(::exp), exp(low), exp(high), history.size, recent.size, todayMs, twoLowDays)
    }

    private fun week(ln: Map<LocalDate, Double>, day: LocalDate): Collection<Double> =
        ln.filterKeys { !it.isAfter(day) && it.isAfter(day.minusDays(RECENT_DAYS)) }.values

    /** Stejný 7denní průměr (ms) jako v [evaluate] pro každý den s měřením, podle data; den s méně než [MIN_RECENT] hodnotami chybí. */
    fun rollingAverages(dailyRmssd: Map<LocalDate, Double>): Map<LocalDate, Double> {
        val ln = dailyRmssd.filterValues { it.isFinite() && it > 0 }.mapValues { ln(it.value) }.toSortedMap()
        return ln.keys.mapNotNull { day -> week(ln, day).takeIf { it.size >= MIN_RECENT }?.let { day to exp(it.average()) } }.toMap()
    }

    /**
     * Jedno měření na den pro trend, jen z ranních měření ([MorningHrvDay]). Podezřelá měření ([Quality.SUSPECT]) se do trendu nepočítají vůbec: jinak by týden
     * posouvala 7denní průměr a rozšiřovala pásmo, přestože je aplikace sama označila za nespolehlivá.
     */
    fun dailySamples(observations: List<MetricObservation>, zone: ZoneId): Map<LocalDate, MetricObservation> =
        observations.filter { !it.deleted && it.quality != Quality.SUSPECT }
            .groupBy { localDay(it, zone) }
            .mapNotNull { (day, list) -> MorningHrvDay.of(list)?.let { day to it } }.toMap()

    /** Hodnoty [dailySamples]. */
    fun dailyValues(observations: List<MetricObservation>, zone: ZoneId): Map<LocalDate, Double> = dailySamples(observations, zone).mapValues { it.value.value }

    private fun localDay(o: MetricObservation, zone: ZoneId): LocalDate {
        val stored = o.localDate?.let {
            try {
                LocalDate.parse(it)
            } catch (_: DateTimeParseException) {
                null
            }
        }
        return stored ?: Instant.ofEpochMilli(o.startUtcMs).atZone(zone).toLocalDate()
    }
}
