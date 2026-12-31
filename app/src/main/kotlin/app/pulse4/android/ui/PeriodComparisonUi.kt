package app.pulse4.android.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.domain.MetricType
import app.pulse4.ui.ActivityComparisons
import app.pulse4.ui.ActivityTotals
import app.pulse4.ui.ComparedActivity
import app.pulse4.ui.ComparedPeriod
import app.pulse4.ui.DayWindow
import app.pulse4.ui.MetricDelta
import app.pulse4.ui.SportComparison
import app.pulse4.ui.dates
import java.time.LocalDate

/*
 * Srovnání s minulým obdobím. Celá funkce je v tomto souboru, v MetricComparisonUi.kt, PeriodComparison.kt a strings_period.xml;
 * na obrazovkách ji volá jen jeden řádek v souhrnu Aktivit a jeden v detailu metriky, takže jde odebrat bez zásahu jinam.
 */

private const val WHOLE_KM_FROM = 10.0

/**
 * Jediný řádek pod součty Aktivit pro hlavní sport období: „Běh: o 2,1 km víc než minule touto dobou“. [items] jsou
 * aktivity souhrnu po filtrech sportu a zdroje, [all] všechny. S filtrem data ([wholeHistory] = false) se nesrovnává,
 * předchozí období by bylo oříznuté.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun ActivityPeriodComparison(
    items: List<UnifiedActivityItem>,
    all: List<UnifiedActivityItem>,
    period: SummaryPeriod,
    today: LocalDate,
    wholeHistory: Boolean,
) {
    val compared = comparedPeriod(period)
    val result = remember(items, all, compared, today, wholeHistory) {
        if (compared == null || !wholeHistory) null else compare(items, all, compared, today)
    }
    val line = result?.let { line(it, today) }
    if (line != null) {
        Text(
            line, Modifier.fillMaxWidth().padding(top = 10.dp),
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White,
        )
    }
}

private fun comparedPeriod(period: SummaryPeriod): ComparedPeriod? = when (period) {
    SummaryPeriod.WEEK -> ComparedPeriod.WEEK
    SummaryPeriod.MONTH -> ComparedPeriod.MONTH
    SummaryPeriod.YEAR -> ComparedPeriod.YEAR
    SummaryPeriod.ALL -> null
}

/** Sdílené aktivity mají jen část historie, srovnání by u nich nebylo úplné. */
private fun compare(items: List<UnifiedActivityItem>, all: List<UnifiedActivityItem>, period: ComparedPeriod, today: LocalDate): SportComparison? {
    if (items.any { it.isShared }) return null
    val firstDay = all.filter { !it.isShared }.mapNotNull { DayWindow.parse(it.localDate) }.minOrNull()
    return ActivityComparisons.of(items.mapNotNull { a -> DayWindow.parse(a.localDate)?.let { ComparedActivity(it, a.sport, totals(a)) } }, period, today, firstDay)
}

private fun totals(a: UnifiedActivityItem) = ActivityTotals(1, a.distanceM ?: 0.0, a.movingTimeS ?: 0.0)

/** Když sport minule nebyl, rozdíl nic neříká; místo něj je den, kdy byl naposledy, nebo nic. */
@Composable
private fun line(c: SportComparison, today: LocalDate): String? {
    val sport = c.sport.czechName()
    if (c.previous.count == 0) return c.lastBefore?.let { stringResource(R.string.period_last_before, sport, date(it, today)) }
    val (now, before) = if (c.byDistance) c.current.distanceM to c.previous.distanceM else c.current.timeS to c.previous.timeS
    val size = if (c.byDistance) distance(now - before) else MetricDelta.magnitude(MetricType.SLEEP_DURATION, now - before, "", fmt)
    if (size == null || ActivityComparisons.similar(now, before)) return stringResource(R.string.period_similar, sport)
    return stringResource(if (now > before) R.string.period_more else R.string.period_less, sport, size)
}

private fun date(day: LocalDate, today: LocalDate): String =
    (if (day.year == today.year) dates("d. M.", "d MMM") else dates("d. M. yyyy", "d MMM yyyy")).format(day)

private fun distance(diffM: Double): String? {
    val size = kotlin.math.abs(fmt.convertDistanceKm(diffM))
    val text = if (size >= WHOLE_KM_FROM) fmt.grouped(kotlin.math.round(size).toLong()) else fmt.number(size, 1)
    return if (text.any { it in '1'..'9' }) "$text ${fmt.distanceUnit()}" else null
}
