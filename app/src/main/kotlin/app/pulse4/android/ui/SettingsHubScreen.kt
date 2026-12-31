package app.pulse4.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.SettingsPlace

/**
 * Nastavení: přehled všech stránek se stavem a hledáním, a stránka, kterou z něj uživatel otevřel. Oznámení a jiné
 * obrazovky otevírají svou stránku přímo přes [initialPage]; co je na které stránce, popisuje [SettingsPage].
 * Po připojení hodinek kabelem je na stránce Garmin nahoře načtení z hodinek ([garminDeviceFirst]).
 */
@Composable
fun SettingsHubScreen(
    sl: ServiceLocator,
    initialPage: SettingsPage = SettingsPage.OVERVIEW,
    garminDeviceFirst: Boolean = false,
    onOpenSharingOverview: (() -> Unit)? = null,
    onOpenContactSharing: (String) -> Unit = {},
) {
    // Místo se ukládá jako dvě hodnoty, které se vejdou do Bundle.
    var page by rememberSaveable(initialPage) { mutableStateOf(initialPage) }
    var direct by rememberSaveable(initialPage) { mutableStateOf(SettingsPlace.opened(initialPage).direct) }
    var query by rememberSaveable { mutableStateOf("") }
    val overviewScroll = rememberScrollState()
    val experimentalToolsEnabled by sl.settings.experimentalToolsEnabledFlow.collectAsStateWithLifecycle()
    val showExperimental = BuildConfig.DEBUG || experimentalToolsEnabled

    fun open(target: SettingsPage) {
        page = target
        direct = false
    }
    // Neuložené volby v „Co sdílím“ se neztratí potichu.
    var unsavedSharing by rememberSaveable { mutableStateOf(false) }
    val confirm = rememberConfirmAction()
    ConfirmActionHost(confirm)
    val leaveTitle = stringResource(R.string.sharing_leave_title)
    val leaveText = stringResource(R.string.sharing_leave_text)
    val leaveDiscard = stringResource(R.string.sharing_discard)
    val warnUnsaved = page == SettingsPage.SHARING && unsavedSharing
    fun back() = if (warnUnsaved) confirm.ask(leaveTitle, leaveText, leaveDiscard) { open(SettingsPage.OVERVIEW) } else open(SettingsPage.OVERVIEW)
    BackHandler(enabled = warnUnsaved || SettingsPlace(page, direct).backGoesToOverview(showExperimental)) { back() }

    val shown = page.shown(showExperimental)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        SettingsHeader(shown) { back() }
        when (shown) {
            SettingsPage.OVERVIEW -> SettingsOverview(sl, showExperimental, overviewScroll, query, onQuery = { query = it }, onOpen = ::open)
            SettingsPage.GARMIN -> GarminSettings(sl, garminDeviceFirst)
            SettingsPage.WITHINGS -> WithingsSettings(sl)
            SettingsPage.HEALTH_CONNECT -> SettingsPageColumn { HealthConnectCard(sl) }
            SettingsPage.WEIGHT -> WeightSettings(sl)
            SettingsPage.SHARING -> GlobalSharingSection(sl, onOpenSharingOverview, onOpenContactSharing) { unsavedSharing = it }
            SettingsPage.CONNECTION -> ConnectionSettings(sl)
            SettingsPage.FAMILY -> FamilySettingsSection(sl)
            SettingsPage.HIDDEN_PLACES -> HiddenPlacesSettings(sl)
            SettingsPage.BACKUP -> BackupSettings(sl)
            SettingsPage.IDENTITY -> IdentitySettings(sl)
            SettingsPage.PROFILE -> ProfileSettings(sl)
            SettingsPage.DISPLAY -> DisplaySettings(sl)
            SettingsPage.BACKGROUND -> BackgroundSettings(sl, onOpen = ::open)
            SettingsPage.ABOUT -> AboutSettings(sl)
            SettingsPage.DIAGNOSTICS -> DiagnosticsSection(sl)
        }
    }
}

/** Název stránky; na stránkách pod přehledem se šipkou zpět, která vede vždy na přehled. */
@Composable
private fun SettingsHeader(page: SettingsPage, onBack: () -> Unit) {
    val texts = page.texts()
    Row(
        Modifier.fillMaxWidth().padding(start = if (texts == null) 16.dp else 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (texts != null) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.settings_back), tint = Color.White)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(texts?.title ?: R.string.settings_title),
                Modifier.semantics { heading() },
                style = if (texts == null) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
            )
            texts?.let { Text(stringResource(it.body), style = MaterialTheme.typography.bodySmall, color = SettingsMuted) }
        }
    }
}
