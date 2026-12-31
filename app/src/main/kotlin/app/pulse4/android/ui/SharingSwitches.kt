@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.ui.SharingChoice

private val Warm = Color(0xFFFDE68A)
private val Soft = Color(0xFFCBD5E1)

/** Popisky podrobností aktivit, v pořadí podle citlivosti. */
@Composable
private fun activityDetails(): List<Pair<Field, String>> = listOf(
    Field.ACT_ROUTE to stringResource(R.string.ui_gps_trasa_muze_odhalit_polohu),
    Field.ACT_EXACT_TIME to stringResource(R.string.ui_presny_cas_startu_a_konce),
    Field.ACT_CHARTS to stringResource(R.string.sharing_activity_charts_option),
)

/** „Zapnout vše“ a „Vypnout vše“; stejně všude, kde se vybírá, co posílat. Samy nic neuloží. */
@Composable
internal fun AllOrNothing(onChoice: (SharingChoice) -> Unit) = FitColumns(Modifier.fillMaxWidth(), spacing = 8.dp) {
    Button({ onChoice(SharingChoice.ALL) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_zapnout_vse), textAlign = TextAlign.Center) }
    OutlinedButton({ onChoice(SharingChoice()) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_vypnout_vse), textAlign = TextAlign.Center) }
}

/** Zaškrtávací podrobnosti aktivit; ukazují se, jen když se aktivity posílají. */
@Composable
internal fun ActivityDetailChecks(extras: Set<Field>, onChange: (Set<Field>) -> Unit) = Column {
    Text(stringResource(R.string.ui_citlive_detaily_aktivit_vychozi_je_pouze), style = MaterialTheme.typography.labelSmall, color = Warm)
    activityDetails().forEach { (field, label) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = field in extras, onCheckedChange = { on -> onChange(if (on) extras + field else extras - field) })
            Text(label, style = MaterialTheme.typography.labelSmall, color = Soft)
        }
    }
}

/** V potvrzení: které podrobnosti aktivit příjemci uvidí, trasa vždy jmenovitě. */
@Composable
internal fun ActivityDetailsLine(extras: Set<Field>) {
    val named = activityDetails().filter { it.first in extras }.joinToString("\n") { "• " + it.second }
    if (named.isNotEmpty()) Text(stringResource(R.string.sharing_details_too) + "\n" + named, style = MaterialTheme.typography.bodySmall, color = Warm)
}

@DrawableRes
internal fun sharingArtwork(category: Category): Int = when (category) {
    Category.SLEEP -> R.drawable.img_motif_sleep_night
    Category.HRV -> R.drawable.img_motif_hrv_autonomic
    Category.BODY_BATTERY -> R.drawable.img_motif_body_battery
    Category.HEART_RATE -> R.drawable.img_motif_heart_pulse
    Category.ACTIVITY -> R.drawable.img_alpine_trail_hero
    Category.BODY_COMPOSITION -> R.drawable.img_motif_body_silhouette
    Category.STEPS -> R.drawable.img_motif_steps_trail
}

/** Přepínač jednoho druhu dat; klepnout jde na celý řádek. [subtitle] říká, co přesně se posílá. */
@Composable
internal fun SharingSwitch(category: Category, title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val color = category.unifiedColor()
    Card(
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (checked) color.copy(alpha = 0.55f) else Color(0xFF1E293B)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1524)),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(sharingArtwork(category), null, Modifier.matchParentSize(), ContentScale.Crop, alpha = if (checked) 0.28f else 0.12f)
            Row(
                Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(Color(0xE60A101C), Color(0xCC0E1524)))).padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(38.dp).background(color.copy(alpha = if (checked) 0.22f else 0.08f), RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                    Icon(category.unifiedIcon(), contentDescription = null, tint = if (checked) color else MutedText, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Soft)
                }
                Switch(checked = checked, onCheckedChange = null)
            }
        }
    }
}
