package app.pulse4.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.Wire
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.PlanAgenda
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutPreset
import app.pulse4.ui.kindTitle
import java.time.LocalDate
import kotlinx.serialization.Serializable

/** Trénink otevřený na vlastní stránce: jak vypadal při otevření ([from]), jak vypadá teď a na který je den. */
@Serializable
internal data class OpenedWorkout(val fromWorkout: Workout, val workout: Workout, val day: String) {
    constructor(from: WorkoutDraft, draft: WorkoutDraft, day: String) : this(from.workout, draft.workout, day)

    val draft get() = WorkoutDraft(workout)
    val edited get() = workout != fromWorkout

    /** Hotový trénink, kterého se nikdo nedotkl, převezme nové prahové hodnoty. */
    fun retarget(from: AthleteThresholds, to: AthleteThresholds): OpenedWorkout {
        val next = WorkoutPreset.retarget(draft, from, to).workout
        return if (next == workout) this else OpenedWorkout(next, next, day)
    }
}

internal val OpenedWorkoutSaver: Saver<OpenedWorkout?, String> = Saver(
    save = { o -> o?.let { Wire.json.encodeToString(OpenedWorkout.serializer(), it) } },
    restore = { raw -> runCatchingCancellable { Wire.json.decodeFromString(OpenedWorkout.serializer(), raw) }.getOrNull() },
)

/** Proč se trénink neuložil ani do plánu; ostatní výsledky ukazuje trénink v plánu. */
internal fun WatchSend?.unsaved(): String? = (this as? WatchSend.Failed)?.takeIf { it.workout == null }?.reason

/**
 * Jeden trénink na vlastní stránce: z čeho se skládá, na který je den, a co s ním. Otevírá se z hotových tréninků,
 * vlastních šablon, z návrhu na „Dnešním tréninku“ i prázdná. Dokud se neuloží nebo nepošle, nikde jinde neplatí.
 */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
internal fun WorkoutPage(
    opened: OpenedWorkout,
    today: LocalDate,
    thresholds: AthleteThresholds,
    recent: List<WorkoutNode.Step>,
    agenda: PlanAgenda.Split,
    link: WatchLink,
    ready: Boolean,
    message: String?,
    collab: PlanCollaborationViewModel,
    onChange: (OpenedWorkout) -> Unit,
    onClose: () -> Unit,
    onSaveTemplate: (Workout) -> Unit,
    onSave: (Workout, LocalDate) -> Unit,
    onSend: (Workout, LocalDate) -> Unit,
) {
    val draft = opened.draft
    val look = draft.workout.look()
    val day = LocalDate.parse(opened.day)
    val confirm = rememberConfirmAction()
    fun leave() {
        if (!opened.edited) return onClose()
        confirm.ask(
            tr("Zahodit úpravy?", "Discard your changes?"),
            tr("Trénink jste upravili, ale neuložili. Když odejdete, úpravy zmizí.", "You changed the workout but did not save it. If you leave, the changes are lost."),
            tr("Zahodit a odejít", "Discard and leave"), onClose,
        )
    }
    BackHandler(onBack = ::leave)
    ConfirmActionHost(confirm)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = ::leave) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, tr("Zpět na Tréninky", "Back to Workouts"), tint = Color.White) }
            // Druh se vybírá jen u prázdného tréninku, u hotového by jeho změna smazala kroky.
            if (opened.fromWorkout.nodes.isEmpty()) {
                Text(tr("Vlastní trénink", "Your own workout"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
            } else {
                Icon(look.icon, contentDescription = null, tint = look.accent, modifier = Modifier.size(22.dp))
                Text(draft.workout.kindTitle(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = look.accent)
            }
        }
        Spacer(Modifier.height(6.dp))
        WorkoutEditor(draft, thresholds, recent, pickKind = opened.fromWorkout.nodes.isEmpty()) { onChange(opened.copy(workout = it.workout)) }

        Spacer(Modifier.height(18.dp))
        Text(tr("Na který den", "For which day"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
        WorkoutDayPicker(day, today) { onChange(opened.copy(day = it.toString())) }
        if (day < today) Text(stringResource(R.string.ui_poznamka_zvolene_datum_je_v_minulosti), style = MaterialTheme.typography.labelSmall, color = PlanWarning)
        agenda.upcoming.firstOrNull { it.date == opened.day }?.let {
            Text(tr("Na ten den už máte v plánu „${it.workout.name}“. Tenhle trénink k němu přibude.", "You already have “${it.workout.name}” planned for that day. This workout will be added to it."), style = MaterialTheme.typography.bodySmall, color = PlanWarning)
        }
        Spacer(Modifier.height(10.dp))
        when {
            link.reaches(day, today) -> {
                WatchActivityChoice(draft.workout) {
                    link.onActivity(draft.workout, it)
                    onChange(opened.copy(workout = draft.workout.inWatchAs(it)))
                }
                SendToWatchRow(link.note(day, today, planned = false), sent = false, enabled = draft.valid && ready) { onSend(draft.workout, day) }
            }
            link.any && day >= today -> ButtonNote(tr("Do hodinek ho půjde poslat nejdřív 6 dní předem. Zatím ho uložte do plánu.", "You can send it to the watch at most 6 days ahead. Save it to the plan for now."))
            !link.any -> ConnectWatchHint()
        }
        OutlinedButton(
            enabled = draft.valid && ready, onClick = { onSave(draft.workout, day) },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp), shape = RoundedCornerShape(12.dp),
        ) { Text(stringResource(R.string.ui_ulozit_do_planu), fontWeight = FontWeight.Bold, color = Color.White) }
        ProposeWorkout(collab, draft.workout.takeIf { draft.valid }, day)
        TextButton(enabled = draft.valid, onClick = { onSaveTemplate(draft.workout) }) { Text(stringResource(R.string.plans_template_save), color = PlanMuted) }
        ButtonNote(stringResource(R.string.note_training_save))
        message?.let { Text(it, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White) }
    }
}

/** Bez hodinek i účtu není kam posílat: tlačítko otevře rovnou místo, kde se připojují. */
@Suppress("FunctionNaming")
@Composable
internal fun ConnectWatchHint() {
    ButtonNote(tr("Do hodinek půjde trénink poslat, až připojíte hodinky nebo účet Garmin.", "You can send a workout to the watch once you connect a Garmin watch or account."))
    PlaceButton(tr("Připojit Garmin", "Connect Garmin")) { openSettings(SettingsPage.GARMIN) }
}
