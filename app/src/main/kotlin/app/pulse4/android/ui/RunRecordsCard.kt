package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.analytics.RunRecords
import app.pulse4.android.R
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.RaceTimes
import kotlinx.coroutines.flow.StateFlow

private val ACCENT = Color(0xFFFBBF24)

/** Karta „Osobní rekordy v běhu“: sbalená ukáže časy, po klepnutí i odhad na dnešek a z čeho je. Bez jediného rekordu se neukáže, ani mezera pod ní. */
@Suppress("FunctionNaming")
@Composable
internal fun RunRecordsCard(ownRuns: StateFlow<List<RunRecords.Run>>, pace: AthleteThresholds.Value?, onOpenActivity: (String) -> Unit) {
    val runs by ownRuns.collectAsStateWithLifecycle()
    val records = RunRecords.DISTANCES_M.map { it to RunRecords.best(runs, it) }
    if (records.all { (_, r) -> r == null }) return
    var open by rememberSaveable { mutableStateOf(false) }
    DayCard(stringResource(R.string.records_title), ACCENT, CardArt.Records, DayFold(open) { open = !open }) {
        if (!open) return@DayCard DayFacts(records.mapNotNull { (d, r) -> r?.let { RaceTimes.distance(d) to recordTime(it) } })
        records.forEach { (d, r) -> DistanceRecord(d, r, pace, onOpenActivity) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = DAY_QUIET.copy(alpha = 0.3f))
        DayNote(stringResource(basis(pace)))
        if (records.any { (_, r) -> r?.effort?.average == true }) DayNote(stringResource(R.string.records_average))
        DayNote(stringResource(R.string.records_tap))
        HowRecordsWork()
    }
    Spacer(Modifier.height(14.dp))
}

@Composable
private fun recordTime(r: RunRecords.Record): String =
    RaceTimes.clock(r.effort.timeS).let { if (r.effort.average) stringResource(R.string.records_about, it) else it }

@Suppress("FunctionNaming")
@Composable
private fun DistanceRecord(distanceM: Double, record: RunRecords.Record?, pace: AthleteThresholds.Value?, onOpenActivity: (String) -> Unit) {
    val open = if (record == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.records_open)) { onOpenActivity(record.run.id) }
    Column(Modifier.fillMaxWidth().then(open).padding(bottom = 4.dp)) {
        DaySection(RaceTimes.distance(distanceM))
        DayFacts(
            listOfNotNull(
                stringResource(R.string.records_best) to (record?.let { recordTime(it) } ?: "–"),
                pace?.let { stringResource(R.string.records_now) to RaceTimes.range(distanceM, it) },
            )
        )
        DayNote(
            if (record == null) stringResource(R.string.records_never)
            else listOfNotNull(
                fmt.dateOf(record.run.startUtcMs),
                fmt.pace(record.effort.timeS / distanceM * M_PER_KM),
                record.previousS?.let { RaceTimes.gain(it, record.effort.timeS) }?.let { stringResource(R.string.records_gain, it) },
            ).joinToString(" · ")
        )
    }
}

private const val M_PER_KM = 1000.0

/** Z čeho je odhad; u nejistého to musí být vidět bez dalšího klepnutí. */
@StringRes
private fun basis(pace: AthleteThresholds.Value?): Int = when {
    pace == null -> R.string.records_basis_none
    pace.manual -> R.string.records_basis_manual
    pace.rough -> R.string.records_basis_rough
    RaceTimes.wide(pace) -> R.string.records_basis_wide
    else -> R.string.records_basis
}

@Suppress("FunctionNaming")
@Composable
private fun HowRecordsWork() {
    var open by rememberSaveable { mutableStateOf(false) }
    if (open) {
        DayRule(R.string.records_how_best_title, R.string.records_how_best)
        DayRule(R.string.records_how_now_title, R.string.records_how_now)
        DayRule(R.string.records_how_skip_title, R.string.records_how_skip)
        Spacer(Modifier.height(4.dp))
    }
    ExplanationToggle(open) { open = !open }
}
