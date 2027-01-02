package app.pulse4.android.ui

import android.text.format.Formatter
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.data.MapProvider
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.map.MapDownload
import app.pulse4.android.map.OfflineMaps
import app.pulse4.ui.MapArea
import app.pulse4.ui.OpenFreeMap
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.maplibre.android.maps.Style

/** Styl mapy pro konkrétní trasu; [stored] = celá se kreslí ze souborů v telefonu a nic se neposílá. */
internal class RouteMapStyle(val builder: Style.Builder, val stored: Boolean)

/**
 * Styl zvoleného podkladu. OpenFreeMap použije oblasti uložené v telefonu, pokud pokryjí celou trasu; jinak dlaždice
 * z internetu. Null = kreslí se jen trasa na plátno (bez mapy, nebo než se styl připraví).
 */
@Composable
internal fun rememberRouteMapStyle(provider: MapProvider, customStyleUrl: String?, route: List<Pair<Double, Double>>): RouteMapStyle? {
    if (provider != MapProvider.OPENFREEMAP) {
        return remember(provider, customStyleUrl) { buildStyleBuilder(provider, customStyleUrl)?.let { RouteMapStyle(it, stored = false) } }
    }
    val ctx = LocalContext.current.applicationContext
    val maps = (ctx as Pulse4App).services.offlineMaps
    val areas by maps.areas.collectAsStateWithLifecycle()
    val files = remember(areas, route) { maps.filesFor(route)?.map { it.absolutePath }.orEmpty() }
    val dark = isSystemInDarkTheme()
    val json by io(files to dark) {
        val template = ctx.assets.open(if (dark) "maps/dark.json" else "maps/light.json").use { it.readBytes().decodeToString() }
        files to OpenFreeMap.style(template, OfflineMaps.fontDir(ctx).absolutePath, files)
    }
    // Styl z předchozí trasy se nepoužije ani na okamžik: mohl by se ptát internetu na oblast, která už v telefonu je.
    return remember(json, files) {
        json?.takeIf { it.first == files }?.let { RouteMapStyle(Style.Builder().fromJson(it.second), stored = files.isNotEmpty()) }
    }
}

/**
 * Pod mapou OpenFreeMap: malé tlačítko pro uložení okolí trasy, průběh stahování, nebo potvrzení, že je mapa uložená.
 * Co se stáhne a co uvidí server, se ukáže až po klepnutí; stahovat se začne teprve po potvrzení.
 */
@Composable
internal fun OfflineMapCard(sl: ServiceLocator, route: List<Pair<Double, Double>>, modifier: Modifier = Modifier) {
    val provider by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    if (provider != MapProvider.OPENFREEMAP || route.isEmpty()) return
    val maps = sl.offlineMaps
    val areas by maps.areas.collectAsStateWithLifecycle()
    val unfinished by maps.unfinished.collectAsStateWithLifecycle()
    val download by maps.download.collectAsStateWithLifecycle()
    val missing = remember(areas, route) { MapArea.covering(route) - areas.map { it.area }.toSet() }
    OfflineMapStatus(
        stored = missing.isEmpty(),
        interrupted = unfinished.any { it.area in missing },
        download = download,
        onStart = { maps.start(missing) },
        onStop = maps::cancel,
        modifier = modifier,
    )
}

@Composable
internal fun OfflineMapStatus(
    stored: Boolean,
    interrupted: Boolean,
    download: MapDownload?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var asking by rememberSaveable { mutableStateOf(false) }
    val note = MaterialTheme.typography.bodySmall
    Column(modifier.fillMaxWidth()) {
        if (stored) {
            Text(stringResource(R.string.map_offline_ready), style = note, color = SettingsGood)
        } else if (download?.running == true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.map_offline_running, download.done, download.total), Modifier.weight(1f), style = note, color = SettingsSoft)
                TextButton(onClick = onStop) { Text(stringResource(R.string.map_offline_cancel)) }
            }
            LinearProgressIndicator(
                progress = { if (download.total == 0) 0f else download.done.toFloat() / download.total },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            val failed = download?.failed == true
            if (interrupted || failed) {
                Text(stringResource(if (failed) R.string.map_offline_failed else R.string.map_offline_partial), style = note, color = SettingsSoft)
            }
            // Pokračování už uživatel jednou potvrdil, znovu se neptá.
            OutlinedButton(
                onClick = { if (interrupted) onStart() else asking = true },
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.align(Alignment.End),
            ) {
                Icon(Icons.Outlined.Download, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (interrupted) R.string.map_offline_continue else R.string.map_offline_save))
            }
        }
    }
    if (asking) {
        EditDialog(
            title = stringResource(R.string.map_offline_ask_title),
            confirm = stringResource(R.string.map_offline_download),
            enabled = true,
            onDismiss = { asking = false },
            onConfirm = { asking = false; onStart() },
        ) { Text(stringResource(R.string.map_offline_body)) }
    }
}

/** Nastavení: seznam oblastí uložených v telefonu a jejich mazání. */
@Composable
internal fun OfflineMapSettings(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val areas by sl.offlineMaps.areas.collectAsStateWithLifecycle()
    val unfinished by sl.offlineMaps.unfinished.collectAsStateWithLifecycle()
    val download by sl.offlineMaps.download.collectAsStateWithLifecycle()
    val all = areas + unfinished
    val total = Formatter.formatShortFileSize(ctx, all.sumOf { it.bytes })
    val summary = if (all.isEmpty()) stringResource(R.string.map_offline_none) else stringResource(R.string.map_offline_summary, all.size, total)
    SettingsExpandableCard(stringResource(R.string.map_offline_title), summary, if (areas.isEmpty()) SettingsMuted else SettingsGood, artwork = CardArt.Place) {
        Text(stringResource(R.string.map_offline_settings_body), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
        for (stored in all) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stored.area.label(), style = MaterialTheme.typography.bodyMedium, color = Color.White)
                    val size = Formatter.formatShortFileSize(ctx, stored.bytes)
                    val state = if (stored in unfinished) stringResource(R.string.map_offline_unfinished) else activeFmt.dateOf(stored.savedAtMs)
                    Text("$size · $state", style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
                }
                // Do rozpracovaného souboru se během stahování zapisuje.
                TextButton(
                    enabled = stored !in unfinished || download?.running != true,
                    onClick = { scope.launch(Dispatchers.IO) { sl.offlineMaps.delete(stored.area) } },
                ) {
                    Text(stringResource(R.string.map_offline_delete))
                }
            }
        }
    }
}

/** Jména míst aplikace nezná (dotaz na ně by prozradil polohu), proto souřadnice středu. */
private fun MapArea.label(): String {
    val (lat, lon) = center()
    return String.format(app.pulse4.domain.AppLanguage.locale, "%.1f° %s, %.1f° %s", abs(lat), if (lat >= 0) "N" else "S", abs(lon), if (lon >= 0) "E" else "W")
}
