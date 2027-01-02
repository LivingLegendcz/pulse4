package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.R
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.tr
import app.pulse4.training.ExportLevel
import app.pulse4.training.ExportRecord
import app.pulse4.training.ExportRunner
import app.pulse4.training.PlanRevision
import app.pulse4.training.ScheduledWorkout
import app.pulse4.ui.GarminCalendarHint
import app.pulse4.ui.Labels
import app.pulse4.ui.PlanAgenda
import java.time.LocalDate

/** Den tréninku v plánu: nejbližší slovem, ostatní datem. */
internal fun planDay(date: String, today: LocalDate): String = when (date) {
    today.toString() -> tr("Dnes", "Today")
    today.plusDays(1).toString() -> tr("Zítra", "Tomorrow")
    else -> fmt.date(date)
}

/** Naplánované tréninky od dneška; minulé jsou až na klepnutí, ať nezakryjí, co teprve přijde. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun PlannedWorkouts(
    agenda: PlanAgenda.Split,
    head: PlanRevision?,
    records: Map<String, ExportRecord>,
    today: LocalDate,
    link: WatchLink,
    sending: WatchSend?,
    status: String?,
    busy: Boolean,
    vm: TrainingViewModel,
) = Column(Modifier.fillMaxWidth()) {
    var past by rememberSaveable { mutableStateOf(false) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.ui_naplanovane_jednotky_v_kalendari),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = PlanMuted, letterSpacing = 1.1.sp,
        )
        head?.let {
            Text(
                tr("VERZE ${it.revision}", "VERSION ${it.revision}"),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily), fontWeight = FontWeight.Bold, color = PlanMuted, fontSize = 10.sp,
            )
        }
    }
    status?.let { Text(it, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = PlanOk) }
    if (agenda.upcoming.isEmpty()) {
        PlanSectionCard {
            Text(stringResource(R.string.ui_plan_je_zatim_prazdny), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            Text(stringResource(R.string.ui_ulozte_pripravenou_sablonu_vyse_do_kalendare), style = MaterialTheme.typography.bodySmall, color = PlanMuted)
        }
    } else {
        if (link.any) ButtonNote(link.planNote()) else ConnectWatchHint()
    }
    val shown = agenda.upcoming + if (past) agenda.past else emptyList()
    shown.forEach { sw -> PlannedCard(sw, records[sw.id], today, link, sending?.takeIf { it.workout?.id == sw.id }, busy, vm) }
    if (agenda.past.isNotEmpty()) {
        TextButton(onClick = { past = !past }) {
            Text(if (past) tr("Skrýt minulé", "Hide past ones") else tr("Ukázat minulé (${agenda.past.size})", "Show past ones (${agenda.past.size})"), color = PlanAccent)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
private fun PlannedCard(sw: ScheduledWorkout, stored: ExportRecord?, today: LocalDate, link: WatchLink, sending: WatchSend?, busy: Boolean, vm: TrainingViewModel) {
    // Trénink přesunutý v plánu nebo do jiné aktivity: starý stav neplatí, dokud se znovu nepošle (ExportRecord.current).
    val rec = stored?.current(sw)
    val look = sw.workout.look()
    val watch = WatchDelivery(link, busy, sending, sw, rec, onSend = {}, onSendPlanned = vm::sendPlanned, onAccount = vm::sendViaAccount, onActivity = vm::watchActivity)
    Card(
        shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF080E18)),
        border = BorderStroke(1.dp, look.accent.copy(alpha = 0.40f)), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(res = look.art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize(), alpha = 0.42f)
            Canvas(Modifier.matchParentSize()) { drawRect(Brush.horizontalGradient(listOf(Color(0xE6060B14), Color(0xB3070D17), Color(0x88070D17)))) }
            Column(Modifier.padding(15.dp)) {
                ContentWithActions(Modifier.fillMaxWidth(), below = Alignment.Start, rowSpacing = 6.dp, actions = { LevelLabel(rec?.level ?: ExportLevel.LOCAL_ONLY, watch.inCoros, look.accent) }) {
                    Column {
                        FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(look.icon, contentDescription = null, tint = look.accent, modifier = Modifier.size(14.dp))
                            Text(planDay(sw.date, today), style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily), fontWeight = FontWeight.ExtraBold, color = look.accent)
                            Text("· " + pluralStringResource(R.plurals.ui2_steps, sw.workout.nodes.size, sw.workout.nodes.size), style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily), color = PlanText)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(sw.workout.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    }
                }
                if (rec?.blocked == true) {
                    Text(stringResource(R.string.ui_vysledek_nejasny_nutno_overit_v_garmin), Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (sending != null) WatchResult(watch) else ExportMessage(rec)
                stored?.corosDate?.takeIf { it != sw.date }?.let {
                    PlanHint(tr("V kalendáři Coros zůstal na ${planDay(it, today)}. Smažte ho tam v aplikaci Coros.", "It is still in the COROS calendar on ${planDay(it, today)}. Delete it there in the COROS app."))
                }
                GarminCalendarHintText(GarminCalendarHint.of(stored, sw.date))
                if (link.garmin && rec?.blocked != true && sw.date >= today.toString()) WatchActivityRow(sw.workout, !busy, inAccount = stored?.garminWorkoutId != null) { vm.watchActivity(sw, it) }
                ContentWithActions(Modifier.fillMaxWidth().padding(top = 6.dp), actions = {
                    // U nejasného zápisu by další odeslání mohlo trénink zdvojit, nejdřív se musí ověřit.
                    if (rec?.blocked != true && link.reaches(LocalDate.parse(sw.date), today)) SendToWatchButton(watch.sent, !busy) { vm.sendPlanned(sw) }
                }) {
                    OwnWorkoutActions(sw, today, busy, inGarmin = stored?.garminWorkoutId != null, inCoros = stored?.corosDate != null, onMove = { vm.moveWorkout(sw, it) }, onDelete = { vm.deleteWorkout(sw) })
                }
                if (rec?.blocked == true) WithNote(stringResource(R.string.note_export_recheck)) {
                    OutlinedButton(enabled = !busy, onClick = { vm.recheck(sw) }) { Text(stringResource(R.string.garmin_export_recheck), color = look.accent, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun LevelLabel(level: ExportLevel, inCoros: Boolean, accent: Color) {
    val shape = RoundedCornerShape(8.dp)
    Text(
        if (inCoros && level < ExportLevel.SCHEDULED) tr("V kalendáři Coros", "In the COROS calendar") else Labels.export(level),
        Modifier.clip(shape).background(Color(0xCC0D1826)).border(BorderStroke(1.dp, accent.copy(alpha = 0.35f)), shape).padding(horizontal = 8.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily), color = accent, fontWeight = FontWeight.Bold, fontSize = 10.sp,
    )
}

/** Požádat Garmin o předání ještě neznamená, že trénink v hodinkách je. */
@Suppress("FunctionNaming")
@Composable
private fun ExportMessage(rec: ExportRecord?) {
    val message = rec?.message ?: ExportRunner.DEVICE_SYNC_HINT.takeIf { rec?.level == ExportLevel.DEVICE_REQUESTED } ?: return
    Text(
        if (message == ExportRunner.DEVICE_SYNC_HINT) stringResource(R.string.garmin_export_device_sync_hint) else message,
        Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = PlanText,
    )
}
