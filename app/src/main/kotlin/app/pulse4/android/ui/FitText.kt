package app.pulse4.android.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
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
