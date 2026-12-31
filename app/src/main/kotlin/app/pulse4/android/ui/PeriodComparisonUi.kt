package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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

private val STRONG = Color(0xFFE2E8F0)
private const val WHOLE_KM_FROM = 10.0

/**
 * Pod součty Aktivit každý sport zvlášť: „Běh: o 6 km víc“. [items] jsou aktivity souhrnu po filtrech sportu a zdroje,
 * [all] všechny. S filtrem data ([wholeHistory] = false) se nesrovnává, předchozí období by bylo oříznuté.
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
        if (compared == null || !wholeHistory) emptyList() else compare(items, all, compared, today)
    }
    if (result.isEmpty() || compared == null) return
    val title = when (compared) {
        ComparedPeriod.WEEK -> R.string.period_vs_week
        ComparedPeriod.MONTH -> R.string.period_vs_month
        ComparedPeriod.YEAR -> R.string.period_vs_year
    }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.bodySmall, color = STRONG)
        result.forEach { Text(headline(it, today), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White) }
        val details = result.singleOrNull()?.let { details(it) }.orEmpty()
        if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall, color = STRONG)
    }
}

private fun comparedPeriod(period: SummaryPeriod): ComparedPeriod? = when (period) {
    SummaryPeriod.WEEK -> ComparedPeriod.WEEK
    SummaryPeriod.MONTH -> ComparedPeriod.MONTH
    SummaryPeriod.YEAR -> ComparedPeriod.YEAR
    SummaryPeriod.ALL -> null
}

/** Sdílené aktivity mají jen část historie a nemají energii, srovnání by u nich nebylo úplné. */
private fun compare(items: List<UnifiedActivityItem>, all: List<UnifiedActivityItem>, period: ComparedPeriod, today: LocalDate): List<SportComparison> {
    if (items.any { it.isShared }) return emptyList()
    val firstDay = all.filter { !it.isShared }.mapNotNull { DayWindow.parse(it.localDate) }.minOrNull()
    return ActivityComparisons.of(items.mapNotNull { a -> DayWindow.parse(a.localDate)?.let { ComparedActivity(it, a.sport, totals(a)) } }, period, today, firstDay)
}

private fun totals(a: UnifiedActivityItem) =
    ActivityTotals(1, a.distanceM ?: 0.0, a.movingTimeS ?: 0.0, a.ascentM ?: 0.0, a.caloriesKcal ?: 0.0)

@Composable
private fun headline(c: SportComparison, today: LocalDate): String {
    val sport = c.sport.czechName()
    val (now, before) = if (c.byDistance) c.current.distanceM to c.previous.distanceM else c.current.timeS to c.previous.timeS
    val size = if (c.byDistance) distance(now - before) else time(now - before)
    val last = c.lastBefore
    return when {
        c.previous.count == 0 && last == null -> stringResource(R.string.period_first, sport)
        c.previous.count == 0 && last != null -> stringResource(R.string.period_none_then, sport, date(last, today))
        c.current.count == 0 -> if (size == null) stringResource(R.string.period_none_now, sport) else stringResource(R.string.period_only_then, sport, size)
        size == null || ActivityComparisons.similar(now, before) -> stringResource(R.string.period_similar, sport)
        else -> stringResource(if (now > before) R.string.period_more else R.string.period_less, sport, size)
    }
}

private fun date(day: LocalDate, today: LocalDate): String =
    (if (day.year == today.year) dates("d. M.", "d MMM") else dates("d. M. yyyy", "d MMM yyyy")).format(day)

@Composable
private fun details(c: SportComparison): String {
    if (c.previous.count == 0 || c.current.count == 0) return ""
    val now = c.current
    val before = c.previous
    val parts = listOf(
        if (c.byDistance) difference(R.string.period_time_more, R.string.period_time_less, now.timeS, before.timeS, ::time) else null,
        difference(R.string.period_ascent_more, R.string.period_ascent_less, now.ascentM, before.ascentM) {
            number(fmt.convertElevation(it), fmt.elevationUnit())
        },
        difference(R.string.period_energy_more, R.string.period_energy_less, now.kcal, before.kcal) { number(it, "kcal") },
    )
    return parts.filterNotNull().joinToString(" · ").replaceFirstChar(Char::uppercaseChar)
}

/** `null`, když je rozdíl zanedbatelný; o podobných hodnotách se nemluví. */
@Composable
private fun difference(more: Int, less: Int, now: Double, before: Double, format: (Double) -> String?): String? {
    val size = format(now - before)
    return if (size == null || ActivityComparisons.similar(now, before)) null else stringResource(if (now > before) more else less, size)
}

private fun distance(diffM: Double): String? {
    val size = kotlin.math.abs(fmt.convertDistanceKm(diffM))
    return number(size, fmt.distanceUnit(), if (size >= WHOLE_KM_FROM) 0 else 1)
}

private fun time(diffS: Double): String? = MetricDelta.magnitude(MetricType.SLEEP_DURATION, diffS, "", fmt)

private fun number(value: Double, unit: String, decimals: Int = 0): String? {
    val size = kotlin.math.abs(value)
    val text = if (decimals == 0) fmt.grouped(kotlin.math.round(size).toLong()) else fmt.number(size, decimals)
    return if (text.any { it in '1'..'9' }) "$text $unit" else null
}
