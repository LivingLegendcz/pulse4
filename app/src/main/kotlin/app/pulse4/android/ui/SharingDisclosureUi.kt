package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.ui.RevealedHistory
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val disclosureDate: DateTimeFormatter = DateTimeFormatter.ofPattern("d. M. yyyy")

/** Věta pro potvrzovací dialog: které starší dny uložení příjemci [name] hned zpřístupní. */
@Composable
internal fun revealedHistoryText(name: String, history: RevealedHistory): String {
    val days = pluralStringResource(R.plurals.sharing_days, history.days.toInt(), history.days.toInt())
    val untilYesterday = !history.to.isBefore(LocalDate.now().minusDays(1))
    return if (untilYesterday) {
        stringResource(R.string.sharing_reveals_history, name, history.from.format(disclosureDate), days)
    } else {
        stringResource(R.string.sharing_reveals_history_until, name, history.from.format(disclosureDate), days, history.to.format(disclosureDate))
    }
}
