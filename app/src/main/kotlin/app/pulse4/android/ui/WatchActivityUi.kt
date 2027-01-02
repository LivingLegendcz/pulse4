package app.pulse4.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.domain.tr
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind

/** Aktivita, ve které trénink v hodinkách bude, když je z čeho vybírat; u běhu, kola a plavání `null`. */
internal fun Workout.activityInWatch(): WorkoutKind? = watchKind?.takeIf { (kind?.watchKinds?.size ?: 0) > 1 }

/** Co výběr změní: hodinky se při síle ptají na opakování a váhu, jinde ne, a podle aktivity se cvičení i uloží. */
private fun activityNote(own: WorkoutKind?, chosen: WorkoutKind): String = when {
    chosen == WorkoutKind.STRENGTH -> tr("Po každé sérii můžete v hodinkách upravit opakování a váhu.", "After each set you can correct the reps and weight on the watch.")
    chosen == WorkoutKind.MOBILITY -> tr("Mobilitu mají jen novější hodinky. Když ji v těch svých nenajdete, vyberte Jógu, zapamatuje se to.", "Only newer watches have Mobility. If yours does not, choose Yoga, it will be remembered.")
    own == WorkoutKind.STRENGTH -> tr("Cviky uvidíte, ale na opakování a váhu se hodinky po sérii nezeptají. Uloží se jako ${chosen.title}, ne jako posilování.", "You will see the exercises, but the watch will not ask about reps and weight after a set. It is saved as ${chosen.title}, not as strength training.")
    own == WorkoutKind.MOBILITY -> tr("Mobilitu mají jen novější hodinky. Takhle se cvičení uloží jako ${chosen.title}.", "Only newer watches have Mobility. This way the session is saved as ${chosen.title}.")
    own == chosen -> tr("Obvyklá volba pro tenhle trénink.", "The usual choice for this workout.")
    else -> tr("Cvičení se uloží jako ${chosen.title}.", "The session is saved as ${chosen.title}.")
}

/** Ve které aktivitě se trénink v hodinkách spustí. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming")
@Composable
internal fun WatchActivityChoice(workout: Workout, title: Boolean = true, onPick: (WorkoutKind) -> Unit) {
    val chosen = workout.activityInWatch() ?: return
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        if (title) Text(tr("Aktivita v hodinkách", "Activity on the watch"), Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            workout.kind?.watchKinds.orEmpty().forEach { k -> KindChip(k.title, k.look(), k == chosen) { onPick(k) } }
        }
        Spacer(Modifier.height(4.dp))
        ButtonNote(activityNote(workout.kind, chosen))
    }
}

/** Totéž jedním řádkem, výběr se otevře klepnutím. [inAccount] = změna nahradí i trénink, který už v účtu Garmin je. */
@Suppress("FunctionNaming")
@Composable
internal fun WatchActivityRow(workout: Workout, enabled: Boolean, inAccount: Boolean, onPick: (WorkoutKind) -> Unit) {
    val chosen = workout.activityInWatch() ?: return
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        FlowRow(
            Modifier.fillMaxWidth().clickable(enabled, onClickLabel = tr("Vybrat aktivitu v hodinkách", "Choose the activity on the watch")) { open = !open }.padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(tr("V hodinkách:", "On the watch:"), style = MaterialTheme.typography.bodyMedium, color = Color(0xFFCBD5E1))
            Text(chosen.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White)
            Text(if (open) tr("Hotovo", "Done") else tr("Změnit", "Change"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = PlanAccent)
        }
        if (!open) return@Column
        WatchActivityChoice(workout, title = false) { if (enabled) onPick(it) }
        if (inAccount) ButtonNote(tr("Po změně trénink pošlete znovu. V Garmin Connect nahradí ten předchozí.", "Send the workout again after a change. It replaces the previous one in Garmin Connect."))
    }
}
