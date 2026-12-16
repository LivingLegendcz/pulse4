package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sharing.FamilyLink
import app.pulse4.ui.AdultFamilyLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Review B-V08: family links between adults (an "adult member" link, or a former guardian link after the age
 * release), each with "Zrušit vazbu". Either side can end such a link; nothing of the sharing is touched by it.
 */
@Suppress("FunctionNaming", "MagicNumber")
@Composable
internal fun AdultFamilyLinksSection(
    sl: ServiceLocator,
    selfId: String?,
    links: List<FamilyLink>,
    nameOf: (String) -> String,
    onNotice: (String) -> Unit,
) {
    val rows = selfId?.let { AdultFamilyLinks.rows(it, links) }.orEmpty()
    if (rows.isEmpty()) return
    val scope = rememberCoroutineScope()
    val ended = stringResource(R.string.consent_adult_link_ended)
    val failed = stringResource(R.string.consent_adult_link_end_failed)
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color(0xFF232A3B)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                stringResource(R.string.consent_adult_links_title),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White,
            )
            Text(
                stringResource(R.string.consent_adult_links_note),
                style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8),
            )
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(nameOf(row.otherId), Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Color.White)
                    TextButton(onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { sl.shareService.revokeFamilyLink(row.linkId) }
                            onNotice(res.fold({ ended }, { it.message ?: failed }))
                        }
                    }) { Text(stringResource(R.string.consent_adult_link_end), color = Color(0xFFF43F5E)) }
                }
            }
        }
    }
}
