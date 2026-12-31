package app.pulse4.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DirectionsBike
import androidx.compose.material.icons.automirrored.outlined.DirectionsRun
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Pool
import androidx.compose.material.icons.outlined.SelfImprovement
import androidx.compose.material.icons.outlined.SportsGymnastics
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind

/** Ikona, barva a obrázek druhu tréninku, stejné v editoru, u předvoleb i v kalendáři. */
internal class WorkoutLook(val icon: ImageVector, val accent: Color, @param:DrawableRes val art: Int)

internal fun Workout.look(): WorkoutLook = (kind ?: WorkoutKind.OTHER).look()

internal fun WorkoutKind.look(): WorkoutLook = when (this) {
    WorkoutKind.RUN -> WorkoutLook(Icons.AutoMirrored.Outlined.DirectionsRun, Color(0xFF2DD4BF), R.drawable.img_motif_running_stride)
    WorkoutKind.RIDE -> WorkoutLook(Icons.AutoMirrored.Outlined.DirectionsBike, Color(0xFF38BDF8), R.drawable.img_sport_cycling_hero)
    WorkoutKind.STRENGTH -> WorkoutLook(Icons.Outlined.FitnessCenter, Color(0xFFF97316), R.drawable.img_sport_strength_hero)
    WorkoutKind.CARDIO -> WorkoutLook(Icons.Outlined.MonitorHeart, Color(0xFFF43F5E), R.drawable.img_motif_heart_pulse)
    WorkoutKind.HIIT -> WorkoutLook(Icons.Outlined.Bolt, Color(0xFFF59E0B), R.drawable.img_sport_tactical_hero)
    WorkoutKind.SWIM -> WorkoutLook(Icons.Outlined.Pool, Color(0xFF38BDF8), R.drawable.img_sport_swimming_hero)
    WorkoutKind.YOGA -> WorkoutLook(Icons.Outlined.SelfImprovement, Color(0xFFA78BFA), R.drawable.img_nordic_wellness_hero)
    WorkoutKind.PILATES -> WorkoutLook(Icons.Outlined.SportsGymnastics, Color(0xFFF472B6), R.drawable.img_motif_body_silhouette)
    WorkoutKind.MOBILITY -> WorkoutLook(Icons.Outlined.Accessibility, Color(0xFF34D399), R.drawable.img_nordic_wellness_hero)
    WorkoutKind.OTHER -> WorkoutLook(Icons.Outlined.Timer, Color(0xFF94A3B8), R.drawable.img_alpine_trail_hero)
}

/** Výběr druhu tréninku. Všechny druhy jsou vidět najednou, nic se neschovává do posouvání. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming")
@Composable
internal fun WorkoutKindPicker(selected: WorkoutKind?, onPick: (WorkoutKind) -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        WorkoutKind.entries.forEach { kind -> KindChip(kind.title, kind.look(), kind == selected) { onPick(kind) } }
    }
}

/** Jeden druh ve výběru; vybraný je vybarvený. */
@Suppress("FunctionNaming")
@Composable
internal fun KindChip(title: String, look: WorkoutLook, on: Boolean, onPick: () -> Unit) {
    val shape = RoundedCornerShape(11.dp)
    Surface(
        shape = shape,
        color = if (on) look.accent else Color(0xFF060B13),
        border = BorderStroke(1.dp, if (on) look.accent else Color.White.copy(alpha = 0.10f)),
        modifier = Modifier.clip(shape).selectable(on, role = Role.RadioButton, onClick = onPick),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val ink = if (on) Color(0xFF041E1E) else Color(0xFFCBD5E1)
            Icon(look.icon, contentDescription = null, tint = if (on) ink else look.accent, modifier = Modifier.size(16.dp))
            Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.ExtraBold, color = ink, maxLines = 1, softWrap = false)
        }
    }
}
