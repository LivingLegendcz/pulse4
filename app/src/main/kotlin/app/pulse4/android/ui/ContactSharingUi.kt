package app.pulse4.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.isPlanOnly
import app.pulse4.ui.HistoryDisclosure
import java.time.LocalDate

private val Out = Color(0xFF2DD4BF)
private val In = Color(0xFF38BDF8)

/** Jeden směr sdílení jako obyčejný řádek se šipkou: nahoru posílám já ([out]), dolů přichází ke mně. */
@Composable
internal fun DirectionLine(out: Boolean, text: String) = Row(
    Modifier.padding(vertical = 2.dp),
    verticalAlignment = Alignment.Top,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
) {
    Icon(if (out) Icons.Outlined.Upload else Icons.Outlined.Download, contentDescription = null, tint = if (out) Out else In, modifier = Modifier.padding(top = 1.dp).size(15.dp))
    Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFFE2E8F0))
}

/** Co přišlo ke mně: od kolika lidí ([dailyFrom]) mám denní data a kolik aktivit. */
@Composable
internal fun ReceivedLine(dailyFrom: Int, activities: Int) {
    val what = listOfNotNull(
        pluralStringResource(R.plurals.circle_daily_from, dailyFrom, dailyFrom).takeIf { dailyFrom > 0 },
        pluralStringResource(R.plurals.ui2_activities, activities, activities).takeIf { activities > 0 },
    )
    DirectionLine(false, if (what.isEmpty()) stringResource(R.string.contact_receives_nothing) else stringResource(R.string.contact_receives, what.joinToString(", ")))
}

/**
 * Na kartě kontaktu: co mu posílám ([sent], `null` = ještě se čte) a co posílá on. Klepnutí na řádky i na tlačítko
 * otevře sdílení s ním. Dřívější štítek „Sdílíte“ klepnout nešel a ukazoval opačný směr: svítil, když kontakt něco
 * poslal mně.
 */
@Composable
internal fun ContactSharingLine(sent: List<ShareGrant>?, sendsDaily: Boolean, activities: Int, onOpen: () -> Unit) {
    val received = listOfNotNull(
        stringResource(R.string.contact_daily).takeIf { sendsDaily },
        pluralStringResource(R.plurals.ui2_activities, activities, activities).takeIf { activities > 0 },
    )
    ContentWithActions(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        actions = { TextButton(onClick = onOpen) { Text(stringResource(R.string.contact_sharing_open), color = Out, fontWeight = FontWeight.Bold) } },
    ) {
        Column {
            SentLine(sent)
            DirectionLine(false, if (received.isEmpty()) stringResource(R.string.contact_receives_nothing) else stringResource(R.string.contact_receives, received.joinToString(", ")))
        }
    }
}

@Composable
private fun SentLine(sent: List<ShareGrant>?) {
    if (sent == null) return
    val names = sent.flatMap { it.fields }.map { it.category }.distinct().sorted().map(::categoryLabel) +
        listOfNotNull(stringResource(R.string.plans_share_chip).takeIf { sent.any { it.isPlanOnly } })
    DirectionLine(true, if (names.isEmpty()) stringResource(R.string.contact_sends_nothing) else stringResource(R.string.contact_sends, names.joinToString(", ")))
}

/** Řádek v „Co sdílím“: komu teď co odchází. */
@Composable
internal fun ContactSendingRow(name: String, sent: List<ShareGrant>?, onOpen: () -> Unit) = ContentWithActions(
    Modifier.fillMaxWidth().clickable(onClick = onOpen),
    actions = { TextButton(onClick = onOpen) { Text(stringResource(R.string.contact_sharing_open), color = Out, fontWeight = FontWeight.Bold) } },
) {
    Column {
        Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
        SentLine(sent)
    }
}

/** Pruh dole, dokud jsou v „Co sdílím“ neuložené volby: říká, že ještě neplatí, a co chybí k uložení ([missing]). */
@Composable
internal fun UnsavedSharingBar(missing: String?, onDiscard: () -> Unit, onSave: () -> Unit) = Column(
    Modifier.fillMaxWidth().background(Color(0xFF0F1B2D)).padding(horizontal = 14.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
) {
    Text(missing ?: stringResource(R.string.sharing_unsaved), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFDE68A))
    FitColumns(Modifier.fillMaxWidth()) {
        OutlinedButton(onDiscard, Modifier.fillMaxWidth()) { Text(stringResource(R.string.sharing_discard)) }
        Button(onSave, Modifier.fillMaxWidth(), enabled = missing == null) { Text(stringResource(R.string.ui_ulozit_globalni_profil_sdileni)) }
    }
}

/** Založí sdílení jen pro jeden kontakt; [first] = zatím mu nejde nic. */
@Composable
internal fun StartSendingButton(first: Boolean, enabled: Boolean, onClick: () -> Unit) = Column(Modifier.padding(top = 8.dp)) {
    Button(onClick, Modifier.fillMaxWidth(), enabled = enabled) {
        Text(stringResource(if (first) R.string.sharing_contact_start else R.string.sharing_contact_start_more))
    }
    ButtonNote(stringResource(R.string.sharing_contact_start_note))
}

/** Které starší dny nové sdílení [grant] příjemci hned zpřístupní. */
@Composable
internal fun NewSharingHistory(grant: ShareGrant, contacts: List<ContactRow>, today: LocalDate) =
    HistoryDisclosure.revealed(grant.scope, grant.recipients, today).forEach { history ->
        val name = contacts.firstOrNull { it.identity == history.recipient }?.displayName ?: history.recipient.take(10)
        Text(revealedHistoryText(name, history), style = MaterialTheme.typography.labelSmall, color = Color(0xFFF59E0B))
    }
