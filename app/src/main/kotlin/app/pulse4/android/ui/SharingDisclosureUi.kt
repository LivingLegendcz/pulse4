package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.ui.RevealedHistory
import java.time.format.DateTimeFormatter

private val disclosureDate: DateTimeFormatter get() = app.pulse4.ui.dates("d. M. yyyy", "d MMM yyyy")

/** Věta pro potvrzovací dialog: které starší dny uložení příjemci [name] hned zpřístupní. */
@Composable
internal fun revealedHistoryText(name: String, history: RevealedHistory): String {
    val days = pluralStringResource(R.plurals.sharing_days, history.days.toInt(), history.days.toInt())
    return if (history.untilYesterday) {
        stringResource(R.string.sharing_reveals_history, name, history.from.format(disclosureDate), days)
    } else {
        stringResource(R.string.sharing_reveals_history_until, name, history.from.format(disclosureDate), days, history.to.format(disclosureDate))
    }
}
