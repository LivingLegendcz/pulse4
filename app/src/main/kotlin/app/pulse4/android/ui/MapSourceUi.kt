package app.pulse4.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.MapProvider
import app.pulse4.android.di.ServiceLocator
import app.pulse4.ui.CustomMapSource
import app.pulse4.ui.MapSourcePolicy
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style

/**
 * Atribuci vestavěných zdrojů kreslí mapa jako popisek ([MapAttributionLabel]). U vlastního stylu k ní
 * přidává ovládací prvek MapLibre s odkazy ze stylu, přesunutý do horního rohu, kde nepřekáží legendě.
 */
internal fun MapLibreMap.applyAttributionControl(provider: MapProvider, customStyleUrl: String?, marginPx: Int) {
    val styleLinks = provider == MapProvider.CUSTOM_URL && MapSourcePolicy.custom(customStyleUrl) is CustomMapSource.StyleJson
    uiSettings.isLogoEnabled = false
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

/**
 * Volba podkladu u první mapy. Dokud dospělý uživatel nevybral, kreslí se trasa bez mapy a tady stojí,
 * co online podklad znamená (komu se co posílá). Vybírá se přepínačem nad mapou; tlačítko potvrdí
 * vykreslení bez mapy. Nezletilým se online podklad sám nenabízí, takže se jim výzva neukazuje.
 */
@Composable
internal fun MapSourceNotice(sl: ServiceLocator, modifier: Modifier = Modifier) {
    val choice by sl.settings.mapChoiceFlow.collectAsStateWithLifecycle()
    val minor by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    if (!MapSourcePolicy.shouldAskForSource(choice, minor)) return
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = NoticeBackground,
        border = BorderStroke(1.dp, NoticeBorder),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp)) {
            Text(
                stringResource(R.string.play_map_notice_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            Spacer(Modifier.height(4.dp))
            if (choice.retired) {
                NoticeText(stringResource(R.string.play_map_notice_retired))
                Spacer(Modifier.height(4.dp))
            }
            NoticeText(stringResource(R.string.play_map_notice_body))
            TextButton(onClick = { sl.settings.mapProvider = MapProvider.OFFLINE_CANVAS }) {
                Text(stringResource(R.string.play_map_notice_stay_offline))
            }
        }
    }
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
