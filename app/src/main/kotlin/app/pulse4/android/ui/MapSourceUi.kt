package app.pulse4.android.ui

import app.pulse4.domain.tr
import app.pulse4.ui.SettingsPage
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.view.Gravity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.data.MapProvider
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.net.EsriKeyCheck
import app.pulse4.android.net.MapHttp
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.CustomMapSource
import app.pulse4.ui.MapSourcePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil

/**
 * Atribuci vestavěných zdrojů kreslí mapa jako popisek ([MapAttributionLabel]). U vlastního stylu k ní
 * přidává ovládací prvek MapLibre s odkazy ze stylu, přesunutý do horního rohu, kde nepřekáží legendě.
 */
internal fun MapLibreMap.applyAttributionControl(provider: MapProvider, customStyleUrl: String?, marginPx: Int) {
    val styleLinks = provider == MapProvider.CUSTOM_URL && MapSourcePolicy.custom(customStyleUrl) is CustomMapSource.StyleJson
    uiSettings.isLogoEnabled = false
    // Jen dlaždice, které jsou vidět: méně údajů o místě ven, a předstahování navíc zakazují podmínky OSM.
    prefetchZoomDelta = 0
    uiSettings.isAttributionEnabled = styleLinks
    if (styleLinks) {
        uiSettings.attributionGravity = Gravity.TOP or Gravity.END
        uiSettings.setAttributionMargins(0, marginPx, marginPx, 0)
    }
}

/** Atribuce, které hlásí zdroje načteného stylu (u vlastního stylu jediný údaj, který o něm máme). */
internal fun Style.sourceAttributions(): List<String> = sources.map { it.attribution }.filter { it.isNotBlank() }

internal const val ATTRIBUTION_MARGIN_DP = 8

/** Otevře webovou stránku v prohlížeči; vrací false, když ji nemá co otevřít. */
internal fun Context.openExternalLink(url: String): Boolean =
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

/**
 * Atribuce mapového podkladu, kreslená přímo do mapy. Volají ji obě mapové komponenty samy, takže ji
 * žádná obrazovka nemůže vynechat ani schovat pod mapu. Klepnutí otevře licenci poskytovatele.
 */
@Composable
internal fun MapAttributionLabel(
    provider: MapProvider,
    customStyleUrl: String?,
    styleAttributions: List<String>,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val custom = remember(provider, customStyleUrl) {
        if (provider == MapProvider.CUSTOM_URL) MapSourcePolicy.custom(customStyleUrl) else null
    }
    val text = if (provider == MapProvider.CUSTOM_URL) {
        MapSourcePolicy.customAttribution(custom, styleAttributions)
            ?: stringResource(R.string.play_map_attribution_custom, custom?.host.orEmpty())
    } else {
        provider.attribution
    }
    val licenceUrl = provider.attributionUrl
    val openLabel = stringResource(R.string.play_map_attribution_open)
    Text(
        text,
        color = AttributionText,
        fontSize = 10.sp,
        lineHeight = 11.sp,
        textAlign = TextAlign.End,
        modifier = modifier
            .background(AttributionBackground, RoundedCornerShape(topStart = 6.dp))
            .then(
                if (licenceUrl != null) {
                    Modifier.clickable(onClickLabel = openLabel, role = Role.Button) { ctx.openExternalLink(licenceUrl) }
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 5.dp, vertical = 2.dp),
    )
}

/** Mapa s HTTP klientem, který umí klíč uživatele a do záznamů nepíše adresy dlaždic (prozradily by místo). */
internal fun Context.newMapView(): MapView {
    MapLibre.getInstance(this)
    HttpRequestUtil.setPrintRequestUrlOnFailure(false)
    HttpRequestUtil.setOkHttpClient(mapHttp ?: MapHttp.client((applicationContext as Pulse4App).services.secrets).also { mapHttp = it })
    return MapView(this).apply { moveWithTwoFingers() }
}

private var mapHttp: OkHttpClient? = null

/** Přepínač podkladu nad trasou; volba platí pro všechny trasy. */
@Composable
internal fun MapSourceSwitch(sl: ServiceLocator, accent: Color) {
    val scope = rememberCoroutineScope()
    val current by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    val minor by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    val esriReady by io(current) { sl.secrets.getString(MapHttp.ESRI_KEY) != null }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MapProvider.quickChoices(current, minor, esriReady == true).forEach { mp ->
            val selected = current == mp
            Surface(
                shape = RoundedCornerShape(50),
                color = if (selected) accent.copy(alpha = 0.22f) else Color(0xCC0A111D),
                border = BorderStroke(1.dp, if (selected) accent else Color(0xFF1E293B)),
                modifier = Modifier.selectable(selected, role = Role.RadioButton) { scope.launch(Dispatchers.IO) { sl.settings.mapProvider = mp } },
            ) {
                Text(
                    mp.shortLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                    color = if (selected) Color.White else Color(0xFF94A3B8),
                    fontSize = 10.5.sp,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                )
            }
        }
    }
}

/**
 * Krátké vysvětlení pod mapou, která se zapnula sama: co se poskytovatel dozví a jak ji vypnout. Zmizí, jakmile
 * uživatel jednou zvolí; nezletilým se mapa sama nezapíná, takže se jim neukazuje.
 */
@Composable
internal fun MapSourceNotice(sl: ServiceLocator, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val choice by sl.settings.mapChoiceFlow.collectAsStateWithLifecycle()
    val minor by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    if (!MapSourcePolicy.shouldExplainDefault(choice, minor)) return
    val choose = { source: MapProvider -> scope.launch(Dispatchers.IO) { sl.settings.mapProvider = source } }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = NoticeBackground,
        border = BorderStroke(1.dp, NoticeBorder),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp)) {
            NoticeText(stringResource(R.string.play_map_notice_body))
            if (choice.retired) {
                NoticeText(stringResource(R.string.play_map_notice_retired))
                PlaceButton(tr("Zadat klíč", "Enter the key")) { openSettings(SettingsPage.DISPLAY) }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { choose(MapProvider.OFFLINE_CANVAS) }) { Text(stringResource(R.string.play_map_notice_turn_off)) }
                TextButton(onClick = { choose(MapProvider.DEFAULT) }) { Text(stringResource(R.string.play_map_notice_ok)) }
            }
        }
    }
}

/** Bez internetu se podklad nestáhne; trasa se kreslí dál a mapa se doplní sama, jakmile se telefon připojí. */
@Composable
internal fun MapOfflineLabel(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val cm = remember { ctx.getSystemService(ConnectivityManager::class.java) }
    var online by remember { mutableStateOf(cm?.activeNetwork != null) }
    DisposableEffect(cm) {
        val watch = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { online = true }
            override fun onLost(network: Network) { online = false }
        }
        val watching = runCatchingCancellable { cm?.registerDefaultNetworkCallback(watch) }.isSuccess
        onDispose { if (watching) runCatchingCancellable { cm?.unregisterNetworkCallback(watch) } }
    }
    if (online) return
    Text(
        stringResource(R.string.play_map_no_internet),
        modifier.padding(8.dp).background(Color(0xE60F172A), RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall,
        color = Color.White,
        textAlign = TextAlign.Center,
    )
}

/** Volitelná satelitní mapa Esri na vlastní klíč uživatele. Klíč zůstává zašifrovaný v telefonu, do záloh nejde. */
@Composable
internal fun EsriKeyCard(sl: ServiceLocator, onMessage: (String) -> Unit) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val provider by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    var saves by remember { mutableIntStateOf(0) }
    val saved by io(provider to saves) { sl.secrets.getString(MapHttp.ESRI_KEY) != null }
    var key by remember { mutableStateOf("") }
    UnsavedDraft(key.isNotEmpty())
    var checking by remember { mutableStateOf(false) }
    val summary = stringResource(if (saved == true) R.string.play_map_esri_saved else R.string.play_map_esri_summary)
    SettingsExpandableCard(stringResource(R.string.play_map_esri_title), summary, if (saved == true) SettingsGood else SettingsMuted, artwork = CardArt.Connection) {
        NoticeText(stringResource(R.string.play_map_esri_body))
        TextButton(onClick = { ctx.openExternalLink("https://location.arcgis.com") }) { Text(stringResource(R.string.play_map_esri_get)) }
        OutlinedTextField(
            value = key,
            onValueChange = { typed -> key = typed.filterNot { it.isWhitespace() } },
            label = { Text(stringResource(R.string.play_map_esri_label)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = key.isNotEmpty() && !checking,
            onClick = {
                checking = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        MapHttp.check(key).also {
                            if (it == EsriKeyCheck.ACCEPTED) {
                                sl.secrets.putString(MapHttp.ESRI_KEY, key)
                                sl.settings.mapProvider = MapProvider.ESRI_OWN_KEY
                            }
                        }
                    }
                    if (result == EsriKeyCheck.ACCEPTED) { key = ""; saves++ }
                    checking = false
                    onMessage(resources.getString(result.message()))
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(if (checking) R.string.play_map_esri_checking else R.string.play_map_esri_save), textAlign = TextAlign.Center) }
        if (saved == true) TextButton(onClick = {
            scope.launch(Dispatchers.IO) {
                sl.secrets.delete(MapHttp.ESRI_KEY)
                if (sl.settings.mapProvider == MapProvider.ESRI_OWN_KEY) sl.settings.mapProvider = MapProvider.OFFLINE_CANVAS
                withContext(Dispatchers.Main) { saves++ }
            }
        }) { Text(stringResource(R.string.play_map_esri_remove)) }
    }
}

private fun EsriKeyCheck.message(): Int = when (this) {
    EsriKeyCheck.ACCEPTED -> R.string.play_map_esri_accepted
    EsriKeyCheck.REJECTED -> R.string.play_map_esri_rejected
    EsriKeyCheck.UNREACHABLE -> R.string.play_map_esri_unreachable
}

@Composable
private fun NoticeText(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = NoticeBody)
}

/**
 * Vlastní zdroj mapy v nastavení: adresa stylu nebo šablona dlaždic a text atribuce, který poskytovatel
 * požaduje. Obojí se ukládá jako jedna hodnota (`MapSourcePolicy.joinCustom`).
 */
@Composable
internal fun CustomMapSourceEditor(sl: ServiceLocator, onSaved: (String) -> Unit) {
    val stored by io(Unit) { sl.settings.mapStyleUrl }
    val loaded = stored ?: return
    var url by remember(loaded) { mutableStateOf(MapSourcePolicy.splitCustom(loaded).first) }
    var attribution by remember(loaded) { mutableStateOf(MapSourcePolicy.splitCustom(loaded).second) }
    val value = MapSourcePolicy.joinCustom(url, attribution)
    var savedValue by remember(loaded) { mutableStateOf(value) }
    UnsavedDraft(value != savedValue)
    val usable = MapSourcePolicy.custom(value) != null
    val savedText = stringResource(R.string.play_map_custom_saved)

    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = url,
        onValueChange = { typed -> url = typed.filterNot { it.isWhitespace() } },
        label = { Text(stringResource(R.string.ui_vlastni_url_stylu_mapy_style_json)) },
        singleLine = true,
        isError = url.isNotEmpty() && !usable,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = attribution,
        onValueChange = { attribution = it },
        label = { Text(stringResource(R.string.play_map_custom_attribution_label)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(6.dp))
    Text(
        stringResource(if (usable || url.isEmpty()) R.string.play_map_custom_hint else R.string.play_map_custom_invalid),
        style = MaterialTheme.typography.bodySmall,
        color = if (usable || url.isEmpty()) NoticeBody else MaterialTheme.colorScheme.error,
    )
    Spacer(Modifier.height(6.dp))
    Button(
        onClick = {
            sl.settings.mapStyleUrl = value
            savedValue = value
            onSaved(savedText)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.ui_ulozit_vlastni_url_mapy)) }
}

private val AttributionText = Color(0xFF0F172A)
private val AttributionBackground = Color(0xD9FFFFFF)
private val NoticeBackground = Color(0xB8080F1C)
private val NoticeBorder = Color(0x1FFFFFFF)
private val NoticeBody = Color(0xFFCBD5E1)
