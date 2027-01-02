@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.ui.SourceHealth
import app.pulse4.ui.SyncProvider
import app.pulse4.ui.SyncSchedule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val SettingsMuted = Color(0xFF94A3B8)
internal val SettingsSoft = Color(0xFFCBD5E1)
internal val SettingsAccent = Color(0xFF38BDF8)
internal val SettingsGood = Color(0xFF10B981)
internal val SettingsWarn = Color(0xFFF59E0B)
internal val SettingsBad = Color(0xFFF87171)
internal val SettingsSurface = Color(0xFF0A101B)

/** Obsah jedné stránky Nastavení: posuvný sloupec karet se stejnými rozestupy. */
@Composable
internal fun SettingsPageColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** Stránka přes celou obrazovku nad Nastavením. [nested] = zpět vede o úroveň výš, ne ven. */
@Composable
internal fun FullScreenDialog(title: String, nested: Boolean, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = SettingsSurface) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                    TextButton(onClick = onBack) { Text(if (nested) tr("Zpět", "Back") else tr("Zavřít", "Close")) }
                }
                content()
            }
        }
    }
}

/** Nadpis skupiny řádků v přehledu nebo karet na stránce. */
@Composable
internal fun SettingsSection(title: String) = Text(
    title,
    Modifier.padding(start = 4.dp, top = 10.dp).semantics { heading() },
    style = MaterialTheme.typography.labelLarge,
    fontWeight = FontWeight.Bold,
    color = SettingsAccent,
)

/** Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38); mimo kořen aplikace jako karta. */
@Composable
internal fun SettingsNotice(text: String?, onShown: () -> Unit) {
    if (SnackbarNotice(text, onShown) || text == null) return
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

/** Jednotná karta: obrázek [artwork] (jinak ten, který má celá stránka), nadpis, volitelný stav vpravo a volitelné tlačítko nápovědy. */
@Composable
internal fun SettingsCard(
    title: String? = null,
    status: String? = null,
    onHelp: (() -> Unit)? = null,
    artwork: Artwork? = null,
    content: @Composable ColumnScope.() -> Unit,
) = CardFrame(artwork) {
    if (title != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CardHeading(title, Modifier.weight(1f))
        status?.let { Text(it, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = SettingsGood) }
        onHelp?.let {
            TextButton(onClick = it) { Text(stringResource(R.string.ui_kde_ziskat), style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) }
        }
    }
    content()
}

/** Hlavní věta karty: co z ní plyne. Víc než dvě krátké věty patří do [MoreInfo]. */
@Composable
internal fun CardLead(text: String, color: Color = SettingsSoft) = Text(text, style = MaterialTheme.typography.bodyMedium, color = color)

/** Stav nahoře na stránce, barevně: funguje to, nebo co s tím. */
@Composable
internal fun StateHeading(text: String, color: Color) =
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = color)

/** Delší vysvětlení, které se ukáže až po klepnutí na „Podrobnosti“, nebo na vlastní [label]. */
@Composable
internal fun MoreInfo(text: String, label: String? = null) {
    var open by rememberSaveable { mutableStateOf(false) }
    Text(
        label ?: stringResource(if (open) R.string.settings_details_hide else R.string.settings_details),
        Modifier.clickable(role = Role.Button) { open = !open }.padding(vertical = 6.dp),
        style = MaterialTheme.typography.labelMedium,
        color = SettingsAccent,
    )
    if (open) Text(text, style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
}

/**
 * Karta s podrobnostmi, které většina lidí nepotřebuje: ukazuje jen nadpis se stavem a rozbalí se klepnutím.
 * [startOpen] = rozbalená rovnou, protože na ní teď něco chce pozornost.
 */
@Composable
internal fun SettingsExpandableCard(
    title: String,
    summary: String,
    summaryColor: Color = SettingsMuted,
    startOpen: Boolean = false,
    artwork: Artwork? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable(startOpen) { mutableStateOf(startOpen) }
    CardFrame(artwork) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                CardHeading(title)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = summaryColor)
            }
            Text(
                stringResource(if (expanded) R.string.settings_hide else R.string.settings_show),
                style = MaterialTheme.typography.labelMedium,
                color = SettingsAccent,
            )
        }
        if (expanded) content()
    }
}

@Composable
private fun CardFrame(artwork: Artwork?, content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        colors = CardDefaults.cardColors(containerColor = SettingsSurface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.cardArtwork(artwork ?: LocalCardArtwork.current).fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun CardHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
}

/** Řádek s přepínačem; klepnout jde na celý řádek. */
@Composable
internal fun SettingsSwitch(title: String, body: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(body, style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

/** Název vlevo, hodnota vpravo a případná chyba pod nimi. */
@Composable
internal fun SettingsValueRow(label: String, value: String, valueColor: Color, error: String? = null, errorColor: Color = SettingsBad) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        ContentWithActions(
            Modifier.fillMaxWidth(),
            actions = { Text(value, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = valueColor) },
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = Color.White)
        }
        error?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = errorColor) }
    }
}

/** Experimentální funkce: na stránce O aplikaci a na stránce hodinek, dokud jsou skryté. */
@Composable
internal fun ExperimentalToolsSwitch(sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    val enabled by sl.settings.experimentalToolsEnabledFlow.collectAsStateWithLifecycle()
    SettingsSwitch(
        stringResource(R.string.settings_experimental_title),
        stringResource(if (BuildConfig.DEBUG) R.string.settings_experimental_debug else R.string.settings_experimental_body),
        checked = BuildConfig.DEBUG || enabled,
        enabled = !BuildConfig.DEBUG,
    ) { on -> scope.launch(Dispatchers.IO) { sl.settings.experimentalToolsEnabled = on } }
}

@Composable
internal fun SourceHealth.color(): Color = when {
    needsAttention -> SettingsBad
    this == SourceHealth.OK -> SettingsGood
    this == SourceHealth.WAITING || this == SourceHealth.OFFLINE -> SettingsWarn
    else -> SettingsMuted
}

@Composable
internal fun SourceHealth.text(lastSuccessMs: Long?): String = when (this) {
    SourceHealth.OFF -> stringResource(R.string.settings_source_off)
    SourceHealth.SIGN_IN_AGAIN -> stringResource(R.string.settings_source_sign_in)
    SourceHealth.FAILED -> stringResource(R.string.settings_source_failed)
    SourceHealth.WAITING -> stringResource(R.string.settings_source_waiting)
    SourceHealth.OFFLINE -> stringResource(R.string.settings_source_offline, activeFmt.time(lastSuccessMs ?: 0L))
    SourceHealth.OK -> stringResource(R.string.settings_source_ok, activeFmt.time(lastSuccessMs ?: 0L))
}

/**
 * Interval of the automatic background import of one provider. Manual "Synchronizovat" buttons are not affected.
 * Stored per provider ([app.pulse4.android.data.Settings.setSyncIntervalMinutes]); defaults are Garmin 15 min and
 * Withings 1 h. Android cannot run background work more often than about every 15 minutes.
 */
/** Věta pod velkým tlačítkem: co se po klepnutí stane. */
@Composable
internal fun ButtonNote(text: String) = Text(text, style = MaterialTheme.typography.labelSmall, color = SettingsMuted)

/** Tlačítko a hned pod ním věta, co se po klepnutí stane. */
@Composable
internal fun WithNote(note: String, button: @Composable () -> Unit) {
    Column {
        button()
        ButtonNote(note)
    }
}

@Composable
internal fun SyncIntervalCard(provider: SyncProvider, sl: ServiceLocator) {
    val scope = rememberCoroutineScope()
    var minutes by remember(provider) { mutableStateOf<Int?>(null) }
    LaunchedEffect(provider) {
        minutes = withContext(Dispatchers.IO) { runCatchingCancellable { sl.settings.syncIntervalMinutes(provider) }.getOrNull() }
    }
    val current = minutes
    val summary = when (current) {
        null -> ""
        SyncSchedule.OFF -> stringResource(R.string.play_web_off)
        else -> stringResource(R.string.play_web_every, SyncSchedule.label(current))
    }
    SettingsExpandableCard(stringResource(R.string.settings_interval_title), summary, artwork = CardArt.Clock) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SyncSchedule.OPTIONS.forEach { option ->
                FilterChip(
                    selected = current == option,
                    onClick = {
                        minutes = option
                        scope.launch(Dispatchers.IO) {
                            runCatchingCancellable { sl.settings.setSyncIntervalMinutes(provider, option) }
                        }
                    },
                    label = { Text(SyncSchedule.label(option), maxLines = 1, softWrap = false) },
                )
            }
        }
        Text(
            stringResource(if (current == SyncSchedule.OFF) R.string.settings_interval_off else R.string.settings_interval_note),
            style = MaterialTheme.typography.labelSmall,
            color = SettingsMuted,
        )
        if (provider == SyncProvider.WITHINGS) {
            Text(stringResource(R.string.ui_prihlaseni_k_withings_se_udrzuje_samostatne), style = MaterialTheme.typography.labelSmall, color = SettingsMuted)
        }
    }
}

/** Krátký očíslovaný návod se slotem pro akční tlačítka. */
@Composable
internal fun HelpBox(steps: List<String>, actions: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2A3D)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            steps.forEachIndexed { i, s ->
                Row {
                    Text("${i + 1}.", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8), modifier = Modifier.padding(end = 6.dp))
                    Text(s, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                }
            }
            actions()
        }
    }
}
