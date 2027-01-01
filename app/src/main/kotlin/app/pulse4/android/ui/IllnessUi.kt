package app.pulse4.android.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.Illness
import app.pulse4.android.R
import java.time.LocalDate
import java.time.ZoneId

/** Změna označené nemoci; dostane současný stav a vrátí nový, `null` = žádná nemoc. */
internal typealias ChangeIllness = ((Illness?) -> Illness?) -> Unit

/** Karta „Dnešní trénink“, dokud označená nemoc trvá. */
@Suppress("FunctionNaming")
@Composable
internal fun IllnessBody(ill: DailyTraining.Result.Ill, zone: ZoneId, today: LocalDate, change: ChangeIllness) {
    DayHeadline(stringResource(R.string.daily_ill))
    DayDetail(stringResource(R.string.daily_ill_since, fmt.dateOf(ill.illness.from.atStartOfDay(zone).toInstant().toEpochMilli()), ill.day))
    ill.planned?.let { DayDetail(stringResource(R.string.daily_ill_planned, it.name)) }
    Spacer(Modifier.height(8.dp))
    WithNote(stringResource(R.string.daily_ill_well_note)) {
        Button(onClick = { change { it?.copy(wellFrom = today) } }) { Text(stringResource(R.string.daily_ill_well)) }
    }
    DayLink(R.string.daily_ill_earlier) { change { it?.copy(from = it.from.minusDays(1)) } }
    DayLink(R.string.daily_ill_mistake) { change { null } }
    DayNote(stringResource(R.string.daily_ill_doctor))
}

@Suppress("FunctionNaming")
@Composable
internal fun MarkIllness(today: LocalDate, change: ChangeIllness) =
    DayLink(R.string.daily_ill_mark) { change { Illness.marked(it, today) } }
