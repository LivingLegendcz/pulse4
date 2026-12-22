package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import app.pulse4.ui.ActivityComparison
import app.pulse4.ui.ActivityComparisons
import app.pulse4.ui.ActivityTotals
import app.pulse4.ui.ComparedPeriod
import app.pulse4.ui.DayWindow
import app.pulse4.ui.MetricDelta
import java.time.LocalDate

/*
 * Srovnání s minulým obdobím. Celá funkce je v tomto souboru, v MetricComparisonUi.kt, PeriodComparison.kt a strings_period.xml;
 * na obrazovkách ji volá jen jeden řádek v souhrnu Aktivit a jeden v detailu metriky, takže jde odebrat bez zásahu jinam.
 */

private val STRONG = Color(0xFFE2E8F0)
private const val WHOLE_KM_FROM = 10.0

/**
 * Věta pod součty Aktivit: „O 6 km víc než minulý týden touto dobou“. [items] jsou aktivity souhrnu po filtrech
 * sportu a zdroje, [all] všechny. S filtrem data ([wholeHistory] = false) se nesrovnává, předchozí období by bylo oříznuté.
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
    if (result == null || compared == null) return
    val then = stringResource(
        when (compared) {
            ComparedPeriod.WEEK -> R.string.period_last_week
            ComparedPeriod.MONTH -> R.string.period_last_month
            ComparedPeriod.YEAR -> R.string.period_last_year
        }
    )
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(headline(result, then), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White)
        val details = details(result)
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
private fun compare(items: List<UnifiedActivityItem>, all: List<UnifiedActivityItem>, period: ComparedPeriod, today: LocalDate): ActivityComparison? {
    if (items.any { it.isShared }) return null
    val firstDay = all.filter { !it.isShared }.mapNotNull { DayWindow.parse(it.localDate) }.minOrNull()
    return ActivityComparisons.of(items.mapNotNull { a -> DayWindow.parse(a.localDate)?.let { it to totals(a) } }, period, today, firstDay)
}

private fun totals(a: UnifiedActivityItem) =
    ActivityTotals(1, a.distanceM ?: 0.0, a.movingTimeS ?: 0.0, a.ascentM ?: 0.0, a.caloriesKcal ?: 0.0)

/** Hlavní veličina je vzdálenost; u sportů bez ní (posilovna, jóga) čas. */
private fun byDistance(c: ActivityComparison) = c.current.distanceM > 0.0 || c.previous.distanceM > 0.0

@Composable
private fun headline(c: ActivityComparison, then: String): String {
    val (now, before) = if (byDistance(c)) c.current.distanceM to c.previous.distanceM else c.current.timeS to c.previous.timeS
    val size = if (byDistance(c)) distance(now - before) else time(now - before)
    return when {
        c.previous.count == 0 -> stringResource(R.string.period_none_then, then)
        size == null || ActivityComparisons.similar(now, before) -> stringResource(R.string.period_similar, then)
        else -> stringResource(if (now > before) R.string.period_more else R.string.period_less, size, then)
    }
}

@Composable
private fun details(c: ActivityComparison): String {
    if (c.previous.count == 0) return ""
    val now = c.current
    val before = c.previous
    val parts = listOf(
        if (byDistance(c)) difference(R.string.period_time_more, R.string.period_time_less, now.timeS, before.timeS, ::time) else null,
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
