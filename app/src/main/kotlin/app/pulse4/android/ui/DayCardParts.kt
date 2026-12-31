package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R

private val CARD_BG = Color(0xFF0E1A28)
internal val DAY_CALM = Color(0xFF2DD4BF)
internal val DAY_BELOW = Color(0xFFF59E0B)
internal val DAY_QUIET = Color(0xFF94A3B8)
private val BODY = Color(0xFFE2E8F0)

private val CARD_SHAPE = RoundedCornerShape(20.dp)

/** Sbalení karty; sbalenou otevře klepnutí kamkoli, otevřenou zavře záhlaví. */
internal class DayFold(val open: Boolean, val onToggle: () -> Unit)

/** Klepnutí platí jen tam, kde má karta [open] takto. Čtečka obrazovky díky akcím ohlásí „sbaleno“ nebo „rozbaleno“. */
private fun Modifier.foldTap(fold: DayFold?, open: Boolean): Modifier = if (fold?.open != open) this else
    clickable(role = Role.Button, onClick = fold.onToggle).semantics {
        if (open) collapse { fold.onToggle(); true } else expand { fold.onToggle(); true }
    }

/** Rám karet s jednou zprávou na den („Váš den“, „Dnešní trénink“); s [fold] jde sbalit. */
@Suppress("FunctionNaming")
@Composable
internal fun DayCard(title: String, accent: Color, fold: DayFold? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clip(CARD_SHAPE).foldTap(fold, open = false),
        shape = CARD_SHAPE,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
        colors = CardDefaults.cardColors(containerColor = CARD_BG),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = if (fold?.open == false) 14.dp else 6.dp)) {
            Row(Modifier.fillMaxWidth().foldTap(fold, open = true), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = accent)
                fold?.let { Icon(if (it.open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null, Modifier.size(20.dp), tint = accent) }
            }
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun DayHeadline(text: String) =
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color.White)

@Suppress("FunctionNaming")
@Composable
internal fun DayDetail(text: String) =
    Text(text, Modifier.padding(vertical = 2.dp), style = MaterialTheme.typography.bodyMedium, color = BODY)

/** Popisek a pod ním hodnota; s [onClick] otevře podrobnosti. */
@Suppress("FunctionNaming")
@Composable
internal fun DayRow(label: String, value: String, onClick: (() -> Unit)? = null) {
    val area = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick).heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().then(area).padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = DAY_QUIET)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}

/** Údaje vedle sebe (hodnota a pod ní popisek); na malém displeji se rozdělí do řádků. */
@Suppress("FunctionNaming")
@Composable
internal fun DayFacts(facts: List<Pair<String, String>>) {
    if (facts.isEmpty()) return
    FitColumns(Modifier.fillMaxWidth().padding(vertical = 4.dp), alignTop = true) {
        facts.forEach { (label, value) ->
            Column {
                Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = Color.White)
                Text(label, style = MaterialTheme.typography.labelMedium, color = DAY_QUIET)
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun ExplanationToggle(open: Boolean, onToggle: () -> Unit) {
    TextButton(onClick = onToggle, contentPadding = PaddingValues(0.dp)) {
        Text(stringResource(if (open) R.string.day_hide else R.string.day_how), color = DAY_CALM, fontWeight = FontWeight.SemiBold)
    }
}
