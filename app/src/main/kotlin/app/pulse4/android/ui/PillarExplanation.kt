package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.domain.tr

/** Jak číslo v kruhu vzniklo: krátký úvod, řádek na každý vliv, výsledek a poznámka. */
data class PillarExplanation(val lead: String, val rows: List<Row> = emptyList(), val total: Row? = null, val note: String? = null) {
    /** [points] je příspěvek k číslu; bez něj řádek ukáže jen [value]. */
    data class Row(val label: String, val detail: String?, val value: String, val points: Int? = null)
}

/** „−4 b.“, „+1 b.“, beze změny „0 b.“. */
internal fun signedPoints(points: Int): String {
    val sign = if (points > 0) "+" else if (points < 0) "−" else ""
    return tr("$sign${kotlin.math.abs(points)} b.", "$sign${kotlin.math.abs(points)} pts")
}

@Composable
internal fun PillarExplanationView(explanation: PillarExplanation, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(explanation.lead, style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
        explanation.rows.forEach { ExplanationRow(it) }
        explanation.total?.let {
            HorizontalDivider(color = Color.White.copy(alpha = 0.14f))
            ExplanationRow(it, strong = true)
        }
        explanation.note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = SettingsMuted) }
    }
}

@Composable
private fun ExplanationRow(row: PillarExplanation.Row, strong: Boolean = false) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(row.label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (strong) FontWeight.Bold else FontWeight.SemiBold, color = Color.White)
            row.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsMuted) }
        }
        val color = when {
            row.points == null || row.points == 0 -> if (strong) Color.White else SettingsSoft
            row.points > 0 -> DAY_CALM
            else -> DAY_BELOW
        }
        Text(row.value, style = if (strong) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = color)
    }
}
