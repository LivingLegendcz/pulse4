package app.pulse4.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.R
import app.pulse4.android.ble.MorningHrvResultKeeper
import app.pulse4.domain.tr
import java.util.Locale

private val CardBg = Color(0xFF131722)
private val CardBorder = Color(0xFF232A3B)
private val Muted = Color(0xFF94A3B8)
private val Accent = Color(0xFF38BDF8)
private val Good = Color(0xFF10B981)
private val Warn = Color(0xFFF59E0B)
private val Bad = Color(0xFFEF4444)

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun MeasurePanel(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, CardBorder),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) { Column(Modifier.padding(14.dp), content = content) }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun BigStat(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Muted)
        Text(value, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
        if (unit.isNotEmpty()) Text(unit, style = MaterialTheme.typography.labelSmall, color = Muted)
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun WarningLine(text: String) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(top = 6.dp)) {
        Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = Warn, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFCD34D))
    }
}

internal fun formatMmSs(ms: Long): String {
    val s = (ms.coerceAtLeast(0) + 999) / 1000
    return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

/**
 * Tlačítka pod přijatým výsledkem (H2-V02): výsledek je po vyhodnocení už uložený, takže „Smazat“ místo „Uložit“;
 * po smazání nebo chybě zápisu jde uložit znovu.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun ResultSaveRow(status: MorningHrvResultKeeper.Status, onSave: () -> Unit, onDelete: () -> Unit, onDone: () -> Unit) {
    when (status) {
        MorningHrvResultKeeper.Status.SAVED -> Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = Good, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.ui2_hrv_saved_auto), color = Good, fontWeight = FontWeight.Bold)
        }
        MorningHrvResultKeeper.Status.DELETED -> Text(stringResource(R.string.ui2_hrv_deleted), color = Muted)
        MorningHrvResultKeeper.Status.FAILED -> Text(stringResource(R.string.ui2_hrv_save_failed), color = Bad)
        MorningHrvResultKeeper.Status.SAVING, MorningHrvResultKeeper.Status.NONE ->
            Text(stringResource(R.string.ui2_hrv_saving), color = Muted)
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (status) {
            MorningHrvResultKeeper.Status.SAVED -> OutlinedButton(onClick = onDelete) { Text(stringResource(R.string.ui2_hrv_delete)) }
            MorningHrvResultKeeper.Status.DELETED -> OutlinedButton(onClick = onSave) { Text(stringResource(R.string.ui2_hrv_save_again)) }
            MorningHrvResultKeeper.Status.FAILED -> Button(onClick = onSave) { Text(stringResource(R.string.ui2_hrv_save_again)) }
            MorningHrvResultKeeper.Status.SAVING, MorningHrvResultKeeper.Status.NONE -> Unit
        }
        Button(onClick = onDone, enabled = status != MorningHrvResultKeeper.Status.SAVING) { Text(stringResource(R.string.ui2_hrv_done)) }
    }
    if (status == MorningHrvResultKeeper.Status.SAVED) ButtonNote(stringResource(R.string.note_hrv_delete))
}

/**
 * Zpět (gesto i tlačítko) za běhu měření se nejdřív zeptá: odchod z obrazovky měření zruší (H2-V02). Vrací akci
 * pro tlačítko „Zpět“.
 *
 * Otázka patří k běžícímu měření. Když měření pod ní doběhne (výsledek se pak uloží sám) nebo se obrazovka obnoví
 * bez měření, zavře se sama: její „nic se neuloží“ by už nebyla pravda.
 */
@Composable
internal fun rememberLeaveAction(running: Boolean, onCancelMeasurement: () -> Unit, onBack: () -> Unit): () -> Unit {
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = running) { confirmLeave = true }
    LaunchedEffect(running) { if (!running) confirmLeave = false }
    if (confirmLeave && running) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.ui2_hrv_leave_title)) },
            text = { DialogText(stringResource(R.string.ui2_hrv_leave_text)) },
            confirmButton = { Button(onClick = { confirmLeave = false }) { Text(stringResource(R.string.ui2_hrv_leave_keep)) } },
            dismissButton = {
                TextButton(
                    onClick = {
                        confirmLeave = false
                        onCancelMeasurement()
                        onBack()
                    },
                ) { Text(stringResource(R.string.ui2_hrv_leave_cancel)) }
            },
        )
    }
    return { if (running) confirmLeave = true else onBack() }
}

/** Displej během měření nezhasíná: jinak by systém mohl omezit aplikaci a spojení. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun KeepScreenOn(running: Boolean) {
    val view = LocalView.current
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun MeasurementHeader(title: String, subtitle: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null, tint = Accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(tr("Zpět", "Back"), fontWeight = FontWeight.Bold, color = Accent)
        }
        Spacer(Modifier.width(4.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Muted)
        }
    }
}

/** Karta, která otevře měření: název, poslední výsledek, nebo výzva [action]; [artwork] je slabě na pozadí. */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun MeasurementEntryCard(
    icon: @Composable () -> Unit, title: String, subtitle: String, value: String?, onClick: () -> Unit, action: String = tr("Změřit", "Measure"), artwork: Artwork? = null,
) = Card(
    modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    shape = RoundedCornerShape(16.dp),
    border = BorderStroke(1.dp, CardBorder),
    colors = CardDefaults.cardColors(containerColor = CardBg),
) {
    Box {
        artwork?.let { ArtworkImage(it, null, Modifier.matchParentSize(), alpha = 0.3f) }
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            icon()
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold, color = Color.White)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = if (artwork == null) Muted else Color(0xFFCBD5E1))
            }
            if (value != null) Text(value, fontWeight = FontWeight.ExtraBold, color = Color.White, fontSize = 20.sp)
            else Text(action, fontWeight = FontWeight.Bold, color = if (artwork == null) Accent else Color.White)
        }
    }
}
