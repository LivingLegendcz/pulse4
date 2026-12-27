package app.pulse4.android.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.modifiers.TextAutoSizeLayoutScope
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import app.pulse4.ui.TextFit
import androidx.compose.material3.Text as MaterialText

/**
 * Text pro celou aplikaci místo `androidx.compose.material3.Text`: hodnoty s jednotkou a data nerozdělí mezi řádky
 * a krátký popisek v úzkém místě (malý displej, velké písmo) raději trochu zmenší, než aby zlomil slovo nebo ho uřízl.
 */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    style: TextStyle = LocalTextStyle.current,
) {
    val full = fontSize.takeIf { it.isSpecified } ?: style.fontSize.takeIf { it.isSpecified } ?: DEFAULT_SIZE
    MaterialText(
        text = remember(text) { TextFit.keepTogether(text) },
        modifier = modifier,
        color = color,
        autoSize = if (text.length <= LABEL_CHARS && full.isSp) remember(full) { WholeWords(full) } else null,
        fontSize = fontSize,
        fontStyle = fontStyle,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
        letterSpacing = letterSpacing,
        textDecoration = textDecoration,
        textAlign = textAlign,
        lineHeight = lineHeight,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        minLines = minLines,
        style = style,
    )
}

/** Text dialogu; delší, než se vejde na malý displej s velkým písmem, jde posunout. */
@Composable
internal fun DialogText(text: String, style: TextStyle = LocalTextStyle.current) = Text(text, Modifier.verticalScroll(rememberScrollState()), style = style)

/**
 * Největší velikost od [full] dolů, při které zůstanou slova celá a nic se neuřízne; nejméně [SMALLEST]
 * běžné velikosti, takže popisek při zvětšeném písmu nikdy není menší než nejmenší popisek při běžném.
 */
private data class WholeWords(private val full: TextUnit) : TextAutoSize {
    override fun TextAutoSizeLayoutScope.getFontSize(constraints: Constraints, text: AnnotatedString): TextUnit {
        val smallest = SMALLEST / fontScale.coerceAtLeast(1f)
        var scale = 1f
        while (scale > smallest && !fits(performLayout(constraints, text, full * scale))) scale -= STEP
        return full * scale
    }

    private fun fits(layout: TextLayoutResult): Boolean =
        !layout.hasVisualOverflow && !layout.isLineEllipsized(layout.lineCount - 1) &&
            !TextFit.breaksWord(layout.layoutInput.text.text, List(layout.lineCount) { layout.getLineEnd(it) })
}

private val DEFAULT_SIZE = 14.sp
private const val LABEL_CHARS = 60
private const val SMALLEST = 0.75f
private const val STEP = 0.05f
