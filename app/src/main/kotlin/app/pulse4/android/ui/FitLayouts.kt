package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.domain.Provider

/**
 * Stejně široké sloupce vedle sebe. Když by se v některém muselo zlomit slovo nebo hodnota (malý displej, velké
 * písmo, delší překlad) nebo by byl užší než [minColumnWidth] zvětšené s písmem,
 * rozdělí se do více řádků: čtyři na dva a dva, a kdyby nestačilo ani to, pod sebe.
 */
@Composable
internal fun FitColumns(
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    rowSpacing: Dp = 8.dp,
    minColumnWidth: Dp = 0.dp,
    /** Zarovná nahoru, aby tlačítka s různě dlouhým popisem byla ve stejné výšce. */
    alignTop: Boolean = false,
    content: @Composable () -> Unit,
) {
    Layout(content, modifier) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val width = constraints.maxWidth
        fun columnWidth(columns: Int) = ((width - gap * (columns - 1)) / columns).coerceAtLeast(0)
        val wanted = (minColumnWidth * fontScale.coerceAtLeast(1f)).roundToPx()
        val widest = measurables.maxOfOrNull { maxOf(wanted, it.minIntrinsicWidth(Constraints.Infinity)) } ?: 0
        val columns = generateSequence(measurables.size.coerceAtLeast(1)) { if (it > 1) (it + 1) / 2 else null }
            .firstOrNull { widest <= columnWidth(it) } ?: 1
        val cell = columnWidth(columns)
        val rows = measurables.map { it.measure(Constraints(minWidth = cell, maxWidth = cell)) }.chunked(columns)
        val heights = rows.map { row -> row.maxOf { it.height } }
        layout(width, heights.sum() + rowSpacing.roundToPx() * (rows.size - 1).coerceAtLeast(0)) {
            var y = 0
            rows.forEachIndexed { r, row ->
                row.forEachIndexed { c, item -> item.placeRelative(c * (cell + gap), if (alignTop) y else y + (heights[r] - item.height) / 2) }
                y += heights[r] + rowSpacing.roundToPx()
            }
        }
    }
}

/**
 * Obsah a vedle něj tlačítka, stavový štítek nebo hodnota; když by na obsah zbylo málo místa, přejdou pod něj
 * k okraji [below] s mezerou [rowSpacing].
 */
@Composable
internal fun ContentWithActions(
    modifier: Modifier = Modifier,
    minContentWidth: Dp = 150.dp,
    spacing: Dp = 8.dp,
    below: Alignment.Horizontal = Alignment.End,
    rowSpacing: Dp = 0.dp,
    actions: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    Layout(listOf(content, actions), modifier) { (main, side), constraints ->
        val gap = spacing.roundToPx()
        val width = constraints.maxWidth
        val buttons = side.map { it.measure(Constraints(maxWidth = width)) }
        val buttonsWidth = buttons.sumOf { it.width }
        val left = width - buttonsWidth - gap
        val wanted = (minContentWidth * fontScale.coerceAtLeast(1f)).roundToPx()
        val beside = left >= main.sumOf { minOf(maxOf(wanted, it.minIntrinsicWidth(Constraints.Infinity)), it.maxIntrinsicWidth(Constraints.Infinity)) }
        val body = main.map { it.measure(Constraints(maxWidth = if (beside) left else width)) }
        val bodyHeight = body.maxOfOrNull { it.height } ?: 0
        val buttonsHeight = buttons.maxOfOrNull { it.height } ?: 0
        val height = if (beside) maxOf(bodyHeight, buttonsHeight) else bodyHeight + rowSpacing.roundToPx() + buttonsHeight
        layout(width, height) {
            body.forEach { it.placeRelative(0, if (beside) Alignment.CenterVertically.align(it.height, height) else 0) }
            var x = if (beside) width - buttonsWidth else below.align(buttonsWidth, width, layoutDirection)
            buttons.forEach {
                it.placeRelative(x, if (beside) Alignment.CenterVertically.align(it.height, height) else height - buttonsHeight)
                x += it.width
            }
        }
    }
}

/** Zdroj měření slovy, která zná uživatel, místo vnitřního názvu. */
@Composable
internal fun sourceName(provider: Provider): String = when (provider) {
    Provider.GARMIN_PERSONAL, Provider.GARMIN_EXTENDED -> "Garmin"
    Provider.GARMIN_DIRECT -> stringResource(R.string.source_garmin_watch)
    Provider.WITHINGS_API -> "Withings"
    Provider.WITHINGS_DIRECT -> stringResource(R.string.source_withings_watch)
    Provider.POLAR_DIRECT -> "Polar"
    Provider.COROS -> "Coros"
    Provider.SUUNTO_DIRECT -> "Suunto"
    Provider.HEALTH_CONNECT -> "Health Connect"
    Provider.MANUAL -> stringResource(R.string.source_manual)
    Provider.BLE_HEART_RATE -> stringResource(R.string.source_bluetooth)
}
