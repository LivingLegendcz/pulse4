package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FamilyRestroom
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MonitorWeight
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Straighten
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.brand.BrandState
import app.pulse4.android.data.MapProvider
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.usesGateway
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.Wire
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.BackgroundMode
import app.pulse4.ui.SettingsGroup
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.SettingsSearch
import app.pulse4.ui.SourceHealth
import app.pulse4.ui.SyncProvider
import app.pulse4.ui.UnitSystem

/** Texty a ikona stránky; [find] jsou názvy jejích voleb pro hledání, oddělené svislou čarou. */
internal class PageTexts(@StringRes val title: Int, @StringRes val body: Int, @StringRes val find: Int, val icon: ImageVector)

/** `null` jen pro přehled samotný. */
internal fun SettingsPage.texts(): PageTexts? = when (this) {
    SettingsPage.OVERVIEW -> null
    SettingsPage.GARMIN -> PageTexts(R.string.settings_garmin_title, R.string.settings_garmin_body, R.string.settings_garmin_find, Icons.Outlined.CloudDownload)
    SettingsPage.WITHINGS -> PageTexts(R.string.settings_withings_title, R.string.settings_withings_body, R.string.settings_withings_find, Icons.Outlined.CloudDownload)
    SettingsPage.OTHER_WATCHES -> PageTexts(R.string.settings_other_watches_title, R.string.settings_other_watches_body, R.string.settings_other_watches_find, Icons.Outlined.Watch)
    SettingsPage.HEALTH_CONNECT -> PageTexts(R.string.settings_health_connect_title, R.string.settings_health_connect_body, R.string.settings_health_connect_find, Icons.Outlined.FavoriteBorder)
    SettingsPage.WEIGHT -> PageTexts(R.string.settings_weight_title, R.string.settings_weight_body, R.string.settings_weight_find, Icons.Outlined.MonitorWeight)
    SettingsPage.SHARING -> PageTexts(R.string.settings_sharing_title, R.string.settings_sharing_body, R.string.settings_sharing_find, Icons.Outlined.Share)
    SettingsPage.CONNECTION -> PageTexts(R.string.settings_connection_title, R.string.settings_connection_body, R.string.settings_connection_find, Icons.Outlined.Lan)
    SettingsPage.FAMILY -> PageTexts(R.string.settings_family_title, R.string.settings_family_body, R.string.settings_family_find, Icons.Outlined.FamilyRestroom)
    SettingsPage.HIDDEN_PLACES -> PageTexts(R.string.settings_hidden_places_title, R.string.settings_hidden_places_body, R.string.settings_hidden_places_find, Icons.Outlined.LocationOff)
    SettingsPage.BACKUP -> PageTexts(R.string.settings_backup_title, R.string.settings_backup_body, R.string.settings_backup_find, Icons.Outlined.Lock)
    SettingsPage.IDENTITY -> PageTexts(R.string.settings_identity_title, R.string.settings_identity_body, R.string.settings_identity_find, Icons.Outlined.Fingerprint)
    SettingsPage.GUIDE -> PageTexts(R.string.settings_guide_title, R.string.settings_guide_body, R.string.settings_guide_find, Icons.AutoMirrored.Outlined.HelpOutline)
    SettingsPage.PROFILE -> PageTexts(R.string.settings_profile_title, R.string.settings_profile_body, R.string.settings_profile_find, Icons.Outlined.Person)
    SettingsPage.DISPLAY -> PageTexts(R.string.settings_display_title, R.string.settings_display_body, R.string.settings_display_find, Icons.Outlined.Straighten)
    SettingsPage.BACKGROUND -> PageTexts(R.string.settings_background_title, R.string.settings_background_body, R.string.settings_background_find, Icons.Outlined.Sync)
    SettingsPage.ABOUT -> PageTexts(R.string.settings_about_title, R.string.settings_about_body, R.string.settings_about_find, Icons.Outlined.Info)
    SettingsPage.DIAGNOSTICS -> PageTexts(R.string.settings_diagnostics_title, R.string.settings_diagnostics_body, R.string.settings_diagnostics_find, Icons.Outlined.BugReport)
}

/** Přehled Nastavení: hledání a stránky ve skupinách, u každé její současný stav. */
@Composable
internal fun SettingsOverview(
    sl: ServiceLocator,
    scroll: ScrollState,
    query: String,
    onQuery: (String) -> Unit,
    onOpen: (SettingsPage) -> Unit,
) {
    val statuses = pageStatuses(sl)
    Column(
        Modifier.fillMaxWidth().verticalScroll(scroll).padding(start = 14.dp, end = 14.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SearchField(query, onQuery)
        if (query.isNotBlank()) {
            SearchResults(query, onOpen)
        } else {
            SettingsGroup.entries.forEach { group ->
                SettingsSection(stringResource(group.title()))
                val pages = SettingsPage.of(group)
                RowsCard(group.artwork()) {
                    pages.forEachIndexed { i, page ->
                        val texts = page.texts() ?: return@forEachIndexed
                        if (i > 0) RowDivider()
                        val status = statuses[page]
                        PageRow(texts.icon, stringResource(texts.title), status?.text ?: stringResource(texts.body), status?.color ?: SettingsMuted) { onOpen(page) }
                    }
                }
            }
        }
    }
}

private fun SettingsGroup.title(): Int = when (this) {
    SettingsGroup.SOURCES -> R.string.settings_group_sources
    SettingsGroup.SHARING -> R.string.settings_group_sharing
    SettingsGroup.PRIVACY -> R.string.settings_group_privacy
    SettingsGroup.APP -> R.string.settings_group_app
}

private fun SettingsGroup.artwork(): Artwork = when (this) {
    SettingsGroup.SOURCES -> CardArt.Watch
    SettingsGroup.SHARING -> CardArt.People
    SettingsGroup.PRIVACY -> CardArt.Privacy
    SettingsGroup.APP -> CardArt.App
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        placeholder = { Text(stringResource(R.string.settings_search)) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = if (query.isEmpty()) null else {
            { IconButton(onClick = { onQuery("") }) { Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.settings_search_clear)) } }
        },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SearchResults(query: String, onOpen: (SettingsPage) -> Unit) {
    val items = SettingsPage.entries.mapNotNull { page ->
        page.texts()?.let { page to (listOf(stringResource(it.title)) + stringResource(it.find).split('|')) }
    }.toMap()
    val hits = SettingsSearch.find(query, items)
    if (hits.isEmpty()) {
        Text(stringResource(R.string.settings_search_none), Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium, color = SettingsMuted)
        return
    }
    RowsCard(CardArt.App) {
        hits.forEachIndexed { i, hit ->
            val texts = hit.page.texts() ?: return@forEachIndexed
            if (i > 0) RowDivider()
            val title = stringResource(texts.title)
            PageRow(texts.icon, hit.label, if (hit.label == title) stringResource(texts.body) else title, SettingsMuted) { onOpen(hit.page) }
        }
    }
}

@Composable
internal fun RowsCard(artwork: Artwork, content: @Composable ColumnScope.() -> Unit) = Card(
    shape = RoundedCornerShape(18.dp),
    border = BorderStroke(1.dp, Color(0xFF1E293B)),
    colors = CardDefaults.cardColors(containerColor = SettingsSurface),
    modifier = Modifier.fillMaxWidth(),
) { Column(Modifier.cardArtwork(artwork), content = content) }

@Composable
private fun RowDivider() = HorizontalDivider(Modifier.padding(start = 52.dp), color = Color(0xFF1E293B))

@Composable
internal fun PageRow(icon: ImageVector, title: String, line: String, lineColor: Color, inset: Dp = 16.dp, note: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = inset, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = SettingsAccent, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = Color.White)
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsMuted) }
            Text(line, style = MaterialTheme.typography.bodySmall, color = lineColor)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = SettingsMuted, modifier = Modifier.size(20.dp))
    }
}

private class PageStatus(val text: String, val color: Color = SettingsMuted)

/** Účet u výrobce, ze kterého se data stahují z internetu: jeho stav a nastavený odstup stahování v minutách. */
internal class WebSource(val page: SettingsPage, val health: SourceHealth, val lastSuccessMs: Long?, val minutes: Int)

/** Garmin a Withings, i nepřipojené ([SourceHealth.OFF]); prázdné, než se jejich stav přečte. */
@Composable
internal fun webSources(sl: ServiceLocator): List<WebSource> {
    val areas by remember(sl) { sl.db.areaStates().all() }.collectAsStateWithLifecycle(null)
    val withings by sl.withings.state.collectAsStateWithLifecycle()
    val sources by io(listOf(areas, withings)) {
        val rows = areas ?: return@io emptyList()
        val scale = rows.firstOrNull { it.area == WITHINGS_AREA }
        val session = sl.withings.loadWebSession()?.isConnected() == true
        listOf(
            WebSource(SettingsPage.GARMIN, garminHealth(sl.importService.hasGarminCredentials(), rows), garminLastSuccess(rows), sl.settings.syncIntervalMinutes(SyncProvider.GARMIN)),
            WebSource(SettingsPage.WITHINGS, withingsHealth(withings, session, scale), scale?.lastSuccessMs, sl.settings.syncIntervalMinutes(SyncProvider.WITHINGS)),
        )
    }
    return sources.orEmpty()
}

/** Hodnoty přehledu, které se čtou z databáze a úložiště mimo hlavní vlákno. */
private class OverviewFacts(
    val watch: String?,
    val watchListening: Boolean,
    val watchQuiet: Boolean,
    val otherWatches: List<BrandState>,
    val healthConnect: Boolean,
    val hiddenPlaces: Int,
    val name: String,
    val server: String,
    val noMailbox: Boolean,
)

/** Co která stránka v přehledu ukáže místo popisu; stránka bez záznamu ukáže svůj popis. */
@Composable
private fun pageStatuses(sl: ServiceLocator): Map<SettingsPage, PageStatus> {
    val sources = webSources(sl)
    val grants by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(null)
    val network by sl.settings.networkModeFlow.collectAsStateWithLifecycle()
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val map by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    val age by sl.settings.ageStateFlow.collectAsStateWithLifecycle()
    val requests = rememberGuardianInboxCount(sl)
    val facts by io(sources) {
        val watch = sl.garminDirect.status()
        OverviewFacts(
            watch = watch.name ?: watch.address,
            watchListening = watch.listen.enabled || !watch.coexistenceMode, // bez Connectu se soubory stahují samy
            watchQuiet = watch.quiet && watch.listen.enabled,
            otherWatches = sl.brandSources.all.map { it.state() }.filter { it.source != null },
            healthConnect = sl.settings.healthConnectEnabled,
            hiddenPlaces = sl.settings.privacyZones.size,
            name = sl.settings.displayName,
            server = sl.settings.gatewayHost,
            noMailbox = sl.settings.networkMode.usesGateway && sl.settings.gatewayHost.isNotBlank() && !sl.bridge.hasOwnMailbox(),
        )
    }
    val activeGrants = remember(grants) {
        grants?.count { row -> runCatchingCancellable { Wire.json.decodeFromString(ShareGrant.serializer(), row.json).active }.getOrDefault(false) }
    }
    val update = LocalAppUpdates.current?.state?.collectAsStateWithLifecycle()?.value
    return buildMap {
        facts?.let { f ->
            sources.forEach { source ->
                val account = PageStatus(source.health.text(source.lastSuccessMs), source.health.color())
                val garmin = source.page == SettingsPage.GARMIN
                put(source.page, if (garmin) garminStatus(account, source.health != SourceHealth.OFF, f.watch, f.watchListening) else account)
            }
            if (f.otherWatches.isNotEmpty()) {
                put(SettingsPage.OTHER_WATCHES, PageStatus(f.otherWatches.joinToString { it.source?.name.orEmpty() }, if (f.otherWatches.any { it.problem != null }) SettingsWarn else SettingsGood))
            }
            put(SettingsPage.HEALTH_CONNECT, if (f.healthConnect) PageStatus(stringResource(R.string.settings_on), SettingsGood) else PageStatus(stringResource(R.string.settings_off)))
            put(SettingsPage.HIDDEN_PLACES, PageStatus(if (f.hiddenPlaces == 0) stringResource(R.string.settings_places_none) else stringResource(R.string.settings_places_some, f.hiddenPlaces)))
            if (f.name.isNotBlank()) put(SettingsPage.PROFILE, PageStatus(f.name))
            val connection = connectionLine(network, f.server)
            put(SettingsPage.CONNECTION, if (f.noMailbox) PageStatus("$connection\n" + stringResource(R.string.settings_connection_no_mailbox), SettingsWarn) else PageStatus(connection))
        }
        activeGrants?.let {
            put(SettingsPage.SHARING, if (it == 0) PageStatus(stringResource(R.string.settings_sharing_none)) else PageStatus(stringResource(R.string.settings_sharing_some, it), SettingsGood))
        }
        familyStatus(requests, age)?.let { put(SettingsPage.FAMILY, it) }
        put(SettingsPage.DISPLAY, PageStatus(displayLine(units, map)))
        facts?.let { put(SettingsPage.BACKGROUND, PageStatus(stringResource(backgroundLine(BackgroundMode.of(it.watchQuiet))))) }
        val version = PageStatus(stringResource(R.string.settings_version, BuildConfig.VERSION_NAME))
        put(SettingsPage.ABOUT, if (update is AppUpdateState.Available) PageStatus("${version.text}\n${updateText(update)}", SettingsAccent) else version)
    }
}

/** Účet a hodinky na jednom řádku: název hodinek se ukáže, až když je uživatel vybral. */
@Composable
private fun garminStatus(account: PageStatus, hasAccount: Boolean, watch: String?, listening: Boolean): PageStatus {
    if (watch == null) return account
    val line = stringResource(if (listening) R.string.settings_watch_on else R.string.settings_watch_idle, watch)
    return if (hasAccount) PageStatus("${account.text}\n$line", if (listening || account.color != SettingsGood) account.color else SettingsWarn) else PageStatus(line, if (listening) SettingsGood else SettingsWarn)
}

@Composable
private fun familyStatus(requests: Int, age: AgeState): PageStatus? = when {
    requests > 0 -> PageStatus(stringResource(R.string.settings_family_waiting, requests), SettingsWarn)
    age == AgeState.ADULT -> PageStatus(stringResource(R.string.settings_family_adult))
    age == AgeState.MINOR -> PageStatus(stringResource(R.string.settings_family_minor))
    else -> null
}

@Composable
private fun connectionLine(mode: NetworkMode, server: String): String = when {
    mode == NetworkMode.LOCAL_ONLY -> stringResource(R.string.settings_connection_wifi)
    server.isNotBlank() -> stringResource(R.string.settings_connection_server, server)
    mode == NetworkMode.OWN_NODE -> stringResource(R.string.ui_net_zadny_uzel_neni_vybran)
    else -> stringResource(R.string.settings_connection_no_server)
}

private fun backgroundLine(mode: BackgroundMode): Int = when (mode) {
    BackgroundMode.SAVING -> R.string.play_mode_saving_title
    BackgroundMode.QUIET -> R.string.play_mode_quiet_title
}

@Composable
private fun displayLine(units: UnitSystem, map: MapProvider): String =
    stringResource(if (units == UnitSystem.IMPERIAL) R.string.ui_imperialni_mi_lb else R.string.ui_metricke_km_kg) + " · " + map.shortLabel

private const val WITHINGS_AREA = "withings.WEIGHT"
