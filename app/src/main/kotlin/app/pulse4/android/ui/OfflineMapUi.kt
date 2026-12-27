package app.pulse4.android.ui

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.data.MapProvider
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.map.OfflineMaps
import app.pulse4.ui.MapArea
import app.pulse4.ui.OpenFreeMap
import java.util.Locale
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

/** Pod mapou OpenFreeMap: stažení okolí trasy do telefonu, průběh, nebo potvrzení, že se nic neposílá. */
@Composable
internal fun OfflineMapCard(sl: ServiceLocator, route: List<Pair<Double, Double>>, modifier: Modifier = Modifier) {
    val provider by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    if (provider != MapProvider.OPENFREEMAP || route.isEmpty()) return
    val maps = sl.offlineMaps
    val areas by maps.areas.collectAsStateWithLifecycle()
    val unfinished by maps.unfinished.collectAsStateWithLifecycle()
    val download by maps.download.collectAsStateWithLifecycle()
    val missing = remember(areas, route) { MapArea.covering(route) - areas.map { it.area }.toSet() }
    if (missing.isEmpty()) {
        Text(stringResource(R.string.map_offline_ready), modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = SettingsGood)
        return
    }
    val progress = download
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xB8080F1C),
        border = BorderStroke(1.dp, Color(0x1FFFFFFF)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (progress?.running == true) {
                Text(stringResource(R.string.map_offline_running, progress.done, progress.total), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
                LinearProgressIndicator(
                    progress = { if (progress.total == 0) 0f else progress.done.toFloat() / progress.total },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = maps::cancel) { Text(stringResource(R.string.map_offline_cancel)) }
            } else {
                val interrupted = unfinished.any { it.area in missing }
                val failed = progress?.failed == true
                Button(onClick = { maps.start(missing) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (interrupted) R.string.map_offline_continue else R.string.map_offline_download), textAlign = TextAlign.Center)
                }
                if (interrupted || failed) {
                    val reason = if (failed) R.string.map_offline_failed else R.string.map_offline_partial
                    Text(stringResource(reason), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
                }
                Text(stringResource(R.string.map_offline_body), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
            }
        }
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
    SettingsExpandableCard(stringResource(R.string.map_offline_title), summary, if (areas.isEmpty()) SettingsMuted else SettingsGood) {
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
    return String.format(Locale.getDefault(), "%.1f° %s, %.1f° %s", abs(lat), if (lat >= 0) "N" else "S", abs(lon), if (lon >= 0) "E" else "W")
}
