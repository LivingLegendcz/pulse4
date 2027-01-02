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
import androidx.compose.runtime.CompositionLocalProvider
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
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.SettingsPlace

/**
 * Nastavení: přehled všech stránek se stavem a hledáním, a stránka, kterou z něj uživatel otevřel. Oznámení a jiné
 * obrazovky otevírají svou stránku přímo přes [initialPage]; co je na které stránce, popisuje [SettingsPage].
 * Zpět z přímo otevřené stránky dělá [onLeave]; na rozepsané hodnoty se odchod nejdřív zeptá ([UnsavedDrafts]).
 * Po připojení hodinek kabelem je na stránce Garmin nahoře načtení z hodinek ([garminDeviceFirst]).
 */
@Composable
fun SettingsHubScreen(
    sl: ServiceLocator,
    initialPage: SettingsPage = SettingsPage.OVERVIEW,
    garminDeviceFirst: Boolean = false,
    onLeave: () -> Unit = {},
    onOpenSharingOverview: (() -> Unit)? = null,
    onOpenContactSharing: (String) -> Unit = {},
) {
    // Místo se ukládá jako dvě hodnoty, které se vejdou do Bundle.
    var page by rememberSaveable(initialPage) { mutableStateOf(initialPage) }
    var direct by rememberSaveable(initialPage) { mutableStateOf(SettingsPlace.opened(initialPage).direct) }
    var query by rememberSaveable { mutableStateOf("") }
    val overviewScroll = rememberScrollState()

    fun open(target: SettingsPage) {
        page = target
        direct = false
    }
    val drafts = LocalUnsavedDrafts.current
    val toOverview = SettingsPlace(page, direct).backGoesToOverview()
    BackHandler(enabled = toOverview || drafts.any) { drafts.leave { if (toOverview) open(SettingsPage.OVERVIEW) else onLeave() } }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        SettingsHeader(page) { drafts.leave { open(SettingsPage.OVERVIEW) } }
        CompositionLocalProvider(LocalCardArtwork provides page.artwork()) {
            when (page) {
                SettingsPage.OVERVIEW -> SettingsOverview(sl, overviewScroll, query, onQuery = { query = it }, onOpen = ::open)
                SettingsPage.GARMIN -> GarminSettings(sl, garminDeviceFirst)
                SettingsPage.WITHINGS -> WithingsSettings(sl)
                SettingsPage.OTHER_WATCHES -> BrandSourcesSettings(sl)
                SettingsPage.HEALTH_CONNECT -> SettingsPageColumn { HealthConnectCard(sl) }
                SettingsPage.WEIGHT -> WeightSettings(sl)
                SettingsPage.SHARING -> GlobalSharingSection(sl, onOpenSharingOverview, onOpenContactSharing)
                SettingsPage.CONNECTION -> ConnectionSettings(sl)
                SettingsPage.FAMILY -> FamilySettingsSection(sl)
                SettingsPage.HIDDEN_PLACES -> HiddenPlacesSettings(sl)
                SettingsPage.BACKUP -> BackupSettings(sl)
                SettingsPage.IDENTITY -> IdentitySettings(sl)
                SettingsPage.GUIDE -> AppGuide(sl.settings, firstRun = false) { open(it ?: SettingsPage.OVERVIEW) }
                SettingsPage.PROFILE -> ProfileSettings(sl)
                SettingsPage.DISPLAY -> DisplaySettings(sl)
                SettingsPage.BACKGROUND -> BackgroundSettings(sl, onOpen = ::open)
                SettingsPage.ABOUT -> AboutSettings(sl)
                SettingsPage.DIAGNOSTICS -> DiagnosticsSection(sl)
            }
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
