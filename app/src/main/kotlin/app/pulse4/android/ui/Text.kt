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
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import app.pulse4.ui.TextBlocks
import app.pulse4.ui.TextFit
import androidx.compose.material3.Text as MaterialText

/**
 * Text pro celou aplikaci místo `androidx.compose.material3.Text`: hodnoty s jednotkou a data nerozdělí mezi řádky
 * a krátký popisek v úzkém místě (malý displej, velké písmo) raději trochu zmenší, než aby zlomil slovo nebo ho uřízl.
 * Delší text se zápisem podle [TextBlocks] vysází po blocích: odstavce s mezerou, odsazené body a barevné nadpisy.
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
    if (maxLines == Int.MAX_VALUE && full.isSp && TextBlocks.isStructured(text)) {
        MaterialText(
            text = remember(text, full, textAlign) { blocks(text, full, textAlign) },
            modifier = modifier,
            color = color,
            fontSize = fontSize,
            fontStyle = fontStyle,
            fontWeight = fontWeight,
            fontFamily = fontFamily,
            letterSpacing = letterSpacing,
            textAlign = textAlign,
            lineHeight = lineHeight,
            style = style,
        )
        return
    }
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

/** Mezi bloky je mezera menší než celý řádek; body stejného seznamu drží víc u sebe. */
private fun blocks(text: String, size: TextUnit, align: TextAlign?): AnnotatedString = buildAnnotatedString {
    val start = if (align == TextAlign.Center) TextAlign.Center else TextAlign.Start
    TextBlocks.split(TextFit.keepTogether(text)).zipWithPrevious { before, block ->
        if (before != null) {
            val near = before.kind == TextBlocks.Kind.HEADING || (before.kind == block.kind && block.kind == TextBlocks.Kind.POINT)
            val gap = size * if (near) NEAR_GAP else if (block.kind == TextBlocks.Kind.HEADING) SECTION_GAP else GAP
            withStyle(ParagraphStyle(lineHeight = gap)) { withStyle(SpanStyle(fontSize = gap * GAP_GLYPH)) { append(" ") } }
        }
        val indent = if (block.kind == TextBlocks.Kind.POINT) TextIndent(restLine = size * POINT_INDENT) else TextIndent.None
        withStyle(ParagraphStyle(textAlign = if (block.kind == TextBlocks.Kind.POINT) TextAlign.Start else start, textIndent = indent)) {
            when (block.kind) {
                TextBlocks.Kind.HEADING -> withStyle(SpanStyle(color = HEADING_COLOR, fontWeight = FontWeight.Bold)) { append(block.text) }
                TextBlocks.Kind.PARAGRAPH -> append(block.text)
                TextBlocks.Kind.POINT -> {
                    append("•\u00A0\u00A0")
                    withStyle(SpanStyle(color = LABEL_COLOR, fontWeight = FontWeight.SemiBold)) { append(block.text.take(block.label)) }
                    append(block.text.drop(block.label))
                }
            }
        }
    }
}

private fun List<TextBlocks.Block>.zipWithPrevious(each: (TextBlocks.Block?, TextBlocks.Block) -> Unit) = forEachIndexed { i, b -> each(getOrNull(i - 1), b) }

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
private val HEADING_COLOR = Color(0xFF7DD3FC)
private val LABEL_COLOR = Color(0xFFE2E8F0)
private const val GAP = 0.7f
private const val SECTION_GAP = 1.1f
private const val NEAR_GAP = 0.3f
private const val GAP_GLYPH = 0.6f
private const val POINT_INDENT = 0.88f
private const val LABEL_CHARS = 60
private const val SMALLEST = 0.75f
private const val STEP = 0.05f
