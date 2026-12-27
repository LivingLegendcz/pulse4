package app.pulse4.android.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/** Jednořádkový popisek, který se v úzkém místě nebo při velkém systémovém písmu zmenší, místo aby se uřízl. */
@Composable
internal fun FitText(
    text: String,
    style: TextStyle,
    color: Color,
    minFontSize: TextUnit,
    maxFontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = style,
        color = { color },
        maxLines = 1,
        softWrap = false,
        autoSize = TextAutoSize.StepBased(minFontSize = minFontSize / LocalDensity.current.fontScale.coerceAtLeast(1f), maxFontSize = maxFontSize, stepSize = 0.5.sp),
    )
}

/** Největší společná velikost do [max], při které se do [width] vejde každý z popisků, aby vedle sebe nebyly různě velké. */
@Composable
internal fun sharedLabelSize(labels: List<String>, style: TextStyle, width: Dp, max: TextUnit): TextUnit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(labels, style, width, max, density) {
        val widest = labels.maxOf { measurer.measure(it, style.copy(fontSize = max), softWrap = false, maxLines = 1, density = density).size.width }
        max * minOf(1f, with(density) { width.toPx() } / widest)
    }
}
