package app.pulse4.android.ui

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.sharing.PlanRight
import app.pulse4.ui.GarminCalendarHint
import app.pulse4.ui.PlanChanges
import java.time.LocalDate

/* Společné kousky obrazovek spolupráce na tréninkových plánech (H2-04). */

internal val PlanCardColor = Color(0xFF0A101B)
internal val PlanCardBorder = Color(0xFF232A3B)
internal val PlanMuted = Color(0xFF94A3B8)
internal val PlanAccent = Color(0xFF38BDF8)
internal val PlanDanger = Color(0xFFF43F5E)
internal val PlanWarning = Color(0xFFF59E0B)
internal val PlanText = Color(0xFFCBD5E1)
internal val PlanOk = Color(0xFF2DD4BF)
internal val PlanGood = Color(0xFF10B981)

/** Název práva k plánu, jak ho vidí uživatel. */
@Composable
internal fun planRightLabel(right: PlanRight?): String = stringResource(
    when (right ?: PlanRight.VIEW) {
        PlanRight.VIEW -> R.string.plans_right_view
        PlanRight.COPY -> R.string.plans_right_copy
        PlanRight.PROPOSE -> R.string.plans_right_propose
        PlanRight.EDIT -> R.string.plans_right_edit
    },
)

@Composable
internal fun planRightHint(right: PlanRight): String = stringResource(
    when (right) {
        PlanRight.VIEW -> R.string.plans_right_view_hint
        PlanRight.COPY -> R.string.plans_right_copy_hint
        PlanRight.PROPOSE -> R.string.plans_right_propose_hint
        PlanRight.EDIT -> R.string.plans_right_edit_hint
    },
)

/**
 * Potvrzení globálního profilu sdílení: komu uložení dá vyšší právo k tréninkovému plánu, než měl dosud. Nově přidaný
 * příjemce by jinak práva dosavadních příjemců dostal bez jediného slova (šestý audit, nález 43).
 */
@Suppress("FunctionNaming")
@Composable
internal fun PlanRightsGainedLines(gained: Map<String, Map<String, PlanRight>>, nameOf: (String) -> String) {
    gained.forEach { (recipient, rights) ->
        val labels = rights.values.distinct().sortedBy { it.ordinal }.map { planRightLabel(it) }.joinToString(", ")
        Text(
            stringResource(R.string.plans_global_right_gained, nameOf(recipient), labels),
            style = MaterialTheme.typography.bodySmall, color = PlanWarning,
        )
    }
}

/** Systémový výběr dne (stejný jako ve filtru aktivit). */
internal fun pickPlanDate(context: Context, initial: LocalDate, onPick: (LocalDate) -> Unit) {
    android.app.DatePickerDialog(
        context,
        { _, year, month, day -> onPick(LocalDate.of(year, month + 1, day)) },
        initial.year,
        initial.monthValue - 1,
        initial.dayOfMonth,
    ).show()
}

/** Jedna změna z návrhu jako věta: co se s kterým tréninkem stane. */
@Composable
internal fun planChangeText(change: PlanChanges.Change): String {
    val unknown = stringResource(R.string.plans_change_unknown_workout)
    return when (change) {
        is PlanChanges.Added -> stringResource(R.string.plans_change_added, change.workout.workout.name, fmt.date(change.workout.date))
        is PlanChanges.Moved -> stringResource(R.string.plans_change_moved, change.after.workout.name, change.before?.let { fmt.date(it.date) } ?: "?", fmt.date(change.after.date))
        is PlanChanges.Edited -> stringResource(R.string.plans_change_edited, change.after.workout.name, fmt.date(change.after.date))
        is PlanChanges.Removed -> change.before?.let { stringResource(R.string.plans_change_removed, it.workout.name, fmt.date(it.date)) }
            ?: stringResource(R.string.plans_change_removed, unknown, "?")
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun PlanSectionCard(artwork: Artwork = CardArt.Plan, content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, PlanCardBorder),
        colors = CardDefaults.cardColors(containerColor = PlanCardColor),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    ) {
        Column(Modifier.cardArtwork(artwork).padding(14.dp)) { content() }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun PlanSectionTitle(text: String, color: Color = Color.White) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = color)
}

/** Štítek u grantu v přehledu sdílení: grant sdílí tréninkový plán, ne data. */
@Suppress("FunctionNaming")
@Composable
internal fun PlanShareChip(visible: Boolean) {
    if (!visible) return
    Text(
        stringResource(R.string.plans_share_chip),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = PlanAccent,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

/**
 * Upozornění u tréninku vlastního plánu, že se plán a kalendář Garmin Connect po přesunutí rozešly: trénink je tam
 * pořád na starém dni (exportovat znovu), nebo tam po přesunu zůstala stará položka (smazat ručně).
 */
@Suppress("FunctionNaming")
@Composable
internal fun GarminCalendarHintText(hint: GarminCalendarHint?) {
    val text = when (hint) {
        null -> return
        is GarminCalendarHint.MovedSinceExport -> stringResource(R.string.plans_garmin_moved, fmt.date(hint.garminDate))
        is GarminCalendarHint.LeftOnOldDays ->
            pluralStringResource(R.plurals.plans_garmin_left_on_old_days, hint.dates.size, hint.dates.joinToString(", ") { fmt.date(it) })
    }
    PlanHint(text)
}

/** Co uživatel musí srovnat sám v kalendáři mimo Pulse4. */
@Suppress("FunctionNaming")
@Composable
internal fun PlanHint(text: String) {
    Spacer(Modifier.height(2.dp))
    Text(text, style = MaterialTheme.typography.bodySmall, color = PlanWarning)
}
