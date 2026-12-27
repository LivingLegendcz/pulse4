package app.pulse4.android.ui

import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import app.pulse4.android.data.MapProvider
import app.pulse4.ui.CustomMapSource
import app.pulse4.ui.MapSourcePolicy
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

// Generátory Bitmap odznaků pro MapLibre SymbolLayer
object MapBadgeGenerator {
    fun createPinBadge(letter: String, bgColorHex: String): Bitmap {
        val size = 56
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        paint.color = android.graphics.Color.parseColor("#0A0D14")
        paint.style = Paint.Style.FILL
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)

        paint.color = android.graphics.Color.parseColor(bgColorHex)
        canvas.drawCircle(size / 2f, size / 2f, (size / 2f) - 3.5f, paint)

        paint.color = android.graphics.Color.WHITE
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 26f
        paint.textAlign = Paint.Align.CENTER
        val textY = (size / 2f) - ((paint.descent() + paint.ascent()) / 2f)
        canvas.drawText(letter, size / 2f, textY, paint)
        return bitmap
    }
}

/**
 * Styl pro zvolený podklad, nebo null, když se nemá nic stahovat: volba bez mapy, anebo vlastní zdroj
 * s prázdnou či ne-https adresou. Žádný náhradní server se nepoužívá; mapa pak kreslí trasu na plátno.
 */
fun buildStyleBuilder(provider: MapProvider, customStyleUrl: String?): Style.Builder? {
    if (provider != MapProvider.CUSTOM_URL) {
        return provider.tileUrls.takeIf { it.isNotEmpty() }
            ?.let { Style.Builder().fromJson(MapSourcePolicy.rasterStyleJson(it, provider.attribution)) }
    }
    return when (val custom = MapSourcePolicy.custom(customStyleUrl)) {
        is CustomMapSource.StyleJson -> Style.Builder().fromUri(custom.url)
        is CustomMapSource.RasterTiles -> Style.Builder().fromJson(
            MapSourcePolicy.rasterStyleJson(custom.tileUrls, custom.attribution.ifBlank { custom.host })
        )
        null -> null
    }
}

/**
 * Interaktivní mapa trasy: start (zelený S) a cíl (červený C), kurzor a zvýrazněný úsek podle tažení v grafu.
 */
@Composable
fun MapLibreRoute(
    provider: MapProvider,
    customStyleUrl: String?,
    route: List<Pair<Double, Double>>,
    modifier: Modifier = Modifier,
    cursorCoord: Pair<Double, Double>? = null,
    highlightSegment: List<Pair<Double, Double>> = emptyList(),
) {
    val styleBuilder = remember(provider, customStyleUrl) { buildStyleBuilder(provider, customStyleUrl) }
    if (styleBuilder == null) {
        // Bez použitelného zdroje se nic nestahuje: trasa na plátně místo prázdného rámečku.
        RouteCanvas(route, modifier)
        return
    }
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember { ctx.newMapView() }
    val styleAttributions = remember { mutableStateOf<List<String>>(emptyList()) }
    val attributionMarginPx = (ATTRIBUTION_MARGIN_DP * ctx.resources.displayMetrics.density).toInt()

    MapViewLifecycle(lifecycle, mapView)

    val routeGeoJson = remember(route) { if (route.size >= 2) routeLine(route) else null }
    val lastStyleKey = remember { mutableStateOf<Pair<MapProvider, String?>?>(null) }
    val lastRouteGeoJson = remember { mutableStateOf<FeatureCollection?>(null) }

    Box(modifier = modifier.fillMaxWidth().height(290.dp).clip(RoundedCornerShape(16.dp))) {
        AndroidView(
            factory = { mapView },
            modifier = Modifier.matchParentSize()
        ) { mv ->
            mv.getMapAsync { map ->
                map.applyAttributionControl(provider, customStyleUrl, attributionMarginPx)

                val style = map.style
                val styleKey = provider to customStyleUrl
                if (style == null || !style.isFullyLoaded || lastStyleKey.value != styleKey) {
                    lastStyleKey.value = styleKey
                    lastRouteGeoJson.value = routeGeoJson
                    styleAttributions.value = emptyList()
                    map.setStyle(styleBuilder) { loadedStyle ->
                        styleAttributions.value = loadedStyle.sourceAttributions()
                        setupMapLayers(
                            map = map,
                            style = loadedStyle,
                            route = route,
                            cursorCoord = cursorCoord,
                            highlightSegment = highlightSegment
                        )
                    }
                } else if (route.size >= 2) {
                    val routeChanged = lastRouteGeoJson.value !== routeGeoJson
                    if (routeChanged) lastRouteGeoJson.value = routeGeoJson
                    updateMapData(
                        style = style,
                        routeGeoJson = if (routeChanged) routeGeoJson else null,
                        cursorCoord = cursorCoord,
                        highlightSegment = highlightSegment
                    )
                }
            }
        }

        MapOfflineLabel(Modifier.align(Alignment.TopCenter))

        // Dole vlevo plovoucí minilegenda, vpravo atribuce podkladu. Atribuci kreslí mapa
        // sama, aby ji žádný volající nemohl vynechat; řádek zaručí, že ji legenda nepřekryje.
        Row(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            if (route.size >= 2) {
                Box(
                    modifier = Modifier
                        .padding(8.dp)
                        .background(Color(0xFF0F172A).copy(alpha = 0.88f), RoundedCornerShape(10.dp))
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(stringResource(R.string.ui_jednotna_trasa), fontSize = 11.sp, color = Color(0xFF38BDF8), fontWeight = FontWeight.Medium)
                }
            } else {
                Spacer(Modifier.width(1.dp))
            }
            MapAttributionLabel(provider, customStyleUrl, styleAttributions.value, Modifier.weight(1f, fill = false))
        }
    }
}

/** Čitelná na světlých mapách i na satelitních snímcích. */
private const val ROUTE_COLOR = "#E11D48"

private fun Pair<Double, Double>.toPoint(): Point = Point.fromLngLat(second, first)

private fun routeLine(route: List<Pair<Double, Double>>): FeatureCollection =
    FeatureCollection.fromFeatures(listOf(Feature.fromGeometry(LineString.fromLngLats(route.map { it.toPoint() }))))

private fun setupMapLayers(
    map: MapLibreMap,
    style: Style,
    route: List<Pair<Double, Double>>,
    cursorCoord: Pair<Double, Double>?,
    highlightSegment: List<Pair<Double, Double>>
) {
    if (route.size < 2) return

    // 1. Zaregistrovat ikony a odznáčky do stylu
    style.addImage("marker-start", MapBadgeGenerator.createPinBadge("S", "#10B981"))
    style.addImage("marker-end", MapBadgeGenerator.createPinBadge("C", "#EF4444"))

    // 2. Zdroj pro křivku trasy
    style.addSource(GeoJsonSource("route", routeLine(route)))

    // Tmavé kontrastní lemování
    style.addLayer(
        LineLayer("route-casing", "route").withProperties(
            PropertyFactory.lineColor("#0A0D14"),
            PropertyFactory.lineWidth(7.5f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
        )
    )

    // Hlavní křivka
    style.addLayer(
        LineLayer("route-line", "route").withProperties(
            PropertyFactory.lineColor(ROUTE_COLOR),
            PropertyFactory.lineWidth(4.5f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
        )
    )

    val startPt = route.first()
    val endPt = route.last()

    // Zvýrazněný interval (při tažení v grafu)
    val segLine = if (highlightSegment.size >= 2) {
        LineString.fromLngLats(highlightSegment.map { it.toPoint() })
    } else {
        LineString.fromLngLats(List(2) { startPt.toPoint() })
    }
    style.addSource(GeoJsonSource("route-seg", Feature.fromGeometry(segLine)))
    style.addLayer(
        LineLayer("route-seg-line", "route-seg").withProperties(
            PropertyFactory.lineColor("#F59E0B"),
            PropertyFactory.lineWidth(6.5f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.visibility(if (highlightSegment.size >= 2) Property.VISIBLE else Property.NONE)
        )
    )

    // Start a Cíl
    style.addSource(GeoJsonSource("start-pt", Feature.fromGeometry(startPt.toPoint())))
    style.addLayer(
        SymbolLayer("start-layer", "start-pt").withProperties(
            PropertyFactory.iconImage("marker-start"),
            PropertyFactory.iconSize(0.60f),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true)
        )
    )

    style.addSource(GeoJsonSource("end-pt", Feature.fromGeometry(endPt.toPoint())))
    style.addLayer(
        SymbolLayer("end-layer", "end-pt").withProperties(
            PropertyFactory.iconImage("marker-end"),
            PropertyFactory.iconSize(0.60f),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true)
        )
    )

    // Kurzor z grafu
    style.addSource(GeoJsonSource("cursor-pt", Feature.fromGeometry((cursorCoord ?: startPt).toPoint())))
    style.addLayer(
        CircleLayer("cursor-circle", "cursor-pt").withProperties(
            PropertyFactory.circleRadius(8.5f),
            PropertyFactory.circleColor("#F59E0B"),
            PropertyFactory.circleStrokeWidth(3f),
            PropertyFactory.circleStrokeColor("#FFFFFF"),
            PropertyFactory.visibility(if (cursorCoord != null) Property.VISIBLE else Property.NONE)
        )
    )

    // Přizpůsobení kamery hranicím trasy
    val latSpan = route.maxOf { it.first } - route.minOf { it.first }
    val lonSpan = route.maxOf { it.second } - route.minOf { it.second }
    if (latSpan > 1e-5 && lonSpan > 1e-5) {
        val bounds = LatLngBounds.Builder().includes(route.map { LatLng(it.first, it.second) }).build()
        map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 50))
    } else {
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(startPt.first, startPt.second), 15.0))
    }
}

private fun updateMapData(
    style: Style,
    routeGeoJson: FeatureCollection?,
    cursorCoord: Pair<Double, Double>?,
    highlightSegment: List<Pair<Double, Double>>
) {
    // Aktualizace trasy pouze při změně trasy (nikoli při tažení kurzoru)
    if (routeGeoJson != null) {
        style.getSourceAs<GeoJsonSource>("route")?.setGeoJson(routeGeoJson)
    }

    // Aktualizace kurzoru
    if (cursorCoord != null) {
        style.getSourceAs<GeoJsonSource>("cursor-pt")?.setGeoJson(Point.fromLngLat(cursorCoord.second, cursorCoord.first))
        style.getLayerAs<CircleLayer>("cursor-circle")?.setProperties(PropertyFactory.visibility(Property.VISIBLE))
    } else {
        style.getLayerAs<CircleLayer>("cursor-circle")?.setProperties(PropertyFactory.visibility(Property.NONE))
    }

    // Aktualizace zvýrazněného úseku
    if (highlightSegment.size >= 2) {
        val segLine = LineString.fromLngLats(highlightSegment.map { it.toPoint() })
        style.getSourceAs<GeoJsonSource>("route-seg")?.setGeoJson(segLine)
        style.getLayerAs<LineLayer>("route-seg-line")?.setProperties(PropertyFactory.visibility(Property.VISIBLE))
    } else {
        style.getLayerAs<LineLayer>("route-seg-line")?.setProperties(PropertyFactory.visibility(Property.NONE))
    }
}

/** Provázání životního cyklu obrazovky s MapView. */
@Composable
private fun MapViewLifecycle(lifecycle: Lifecycle, mapView: MapView) {
    DisposableEffect(lifecycle, mapView) {
        mapView.onCreate(null)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); mapView.onPause(); mapView.onStop(); mapView.onDestroy() }
    }
}

data class MultiRouteItem(
    val title: String,
    val hexColor: String,
    val points: List<Pair<Double, Double>>
)

/**
 * Vykreslení více tras najednou na mapovém podkladu (pro porovnání aktivit Compare).
 * Obsahuje tmavé halo pod trasou pro maximální kontrast, start [S] a cíl [C] markery,
 * a plynulé centrování kamery na vybranou trasu nebo všechny trasy.
 */
@Composable
fun MapLibreMultiRoute(
    provider: MapProvider,
    customStyleUrl: String?,
    routes: List<MultiRouteItem>,
    focusedRouteIndex: Int? = null,
    modifier: Modifier = Modifier,
) {
    val styleBuilder = remember(provider, customStyleUrl) { buildStyleBuilder(provider, customStyleUrl) }
    if (styleBuilder == null) {
        // Bez použitelného zdroje se nic nestahuje: trasy na plátně místo prázdného rámečku.
        MultiRouteCanvas(routes.map { routeColor(it.hexColor) to it.points }, focusedRouteIndex, modifier)
        return
    }
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember { ctx.newMapView() }
    val mapInstance = remember { mutableStateOf<MapLibreMap?>(null) }
    val styleAttributions = remember { mutableStateOf<List<String>>(emptyList()) }
    val attributionMarginPx = (ATTRIBUTION_MARGIN_DP * ctx.resources.displayMetrics.density).toInt()

    MapViewLifecycle(lifecycle, mapView)

    fun renderMultiRoutes(style: Style, items: List<MultiRouteItem>, focusedIdx: Int?) {
        for (i in 0 until 16) {
            style.removeLayer("multi-start-marker-$i")
            style.removeLayer("multi-end-marker-$i")
            style.removeLayer("multi-line-$i")
            style.removeLayer("multi-line-halo-$i")
            style.removeSource("multi-start-$i")
            style.removeSource("multi-end-$i")
            style.removeSource("multi-route-$i")
        }

        items.forEachIndexed { idx, item ->
            val pts = item.points
            if (pts.size >= 2) {
                val line = LineString.fromLngLats(pts.map { Point.fromLngLat(it.second, it.first) })
                style.addSource(GeoJsonSource("multi-route-$idx", Feature.fromGeometry(line)))

                // Tmavé halo (casing) pod trasou pro zřetelnou viditelnost na jakékoliv mapě
                style.addLayer(
                    LineLayer("multi-line-halo-$idx", "multi-route-$idx").withProperties(
                        PropertyFactory.lineColor("#0F172A"),
                        PropertyFactory.lineWidth(7.5f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                        PropertyFactory.lineOpacity(0.92f)
                    )
                )

                // Hlavní barevná křivka trasy
                val isFocused = (focusedIdx == null || focusedIdx == idx)
                style.addLayer(
                    LineLayer("multi-line-$idx", "multi-route-$idx").withProperties(
                        PropertyFactory.lineColor(item.hexColor),
                        PropertyFactory.lineWidth(if (isFocused) 4.5f else 2.6f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                        PropertyFactory.lineOpacity(if (isFocused) 1.0f else 0.40f)
                    )
                )

                // Start pin (barevný bod s bílým lemováním)
                val startPt = pts.first()
                style.addSource(GeoJsonSource("multi-start-$idx", Feature.fromGeometry(Point.fromLngLat(startPt.second, startPt.first))))
                style.addLayer(
                    CircleLayer("multi-start-marker-$idx", "multi-start-$idx").withProperties(
                        PropertyFactory.circleRadius(6.5f),
                        PropertyFactory.circleColor(item.hexColor),
                        PropertyFactory.circleStrokeWidth(2.5f),
                        PropertyFactory.circleStrokeColor("#FFFFFF")
                    )
                )

                // Cíl pin (tmavý střed s lemem v barvě trasy)
                val endPt = pts.last()
                style.addSource(GeoJsonSource("multi-end-$idx", Feature.fromGeometry(Point.fromLngLat(endPt.second, endPt.first))))
                style.addLayer(
                    CircleLayer("multi-end-marker-$idx", "multi-end-$idx").withProperties(
                        PropertyFactory.circleRadius(6.5f),
                        PropertyFactory.circleColor("#0F172A"),
                        PropertyFactory.circleStrokeWidth(2.5f),
                        PropertyFactory.circleStrokeColor(item.hexColor)
                    )
                )
            }
        }
    }

    fun adjustCamera(map: MapLibreMap, mv: MapView, items: List<MultiRouteItem>, focusedIdx: Int?, animate: Boolean) {
        val targetPts = if (focusedIdx != null && focusedIdx in items.indices) {
            items[focusedIdx].points
        } else {
            items.flatMap { it.points }
        }
        if (targetPts.size < 2) return

        val lats = targetPts.map { it.first }
        val lons = targetPts.map { it.second }
        val latSpan = lats.max() - lats.min()
        val lonSpan = lons.max() - lons.min()

        val action = {
            if (latSpan > 1e-5 && lonSpan > 1e-5) {
                val bounds = LatLngBounds.Builder().includes(targetPts.map { LatLng(it.first, it.second) }).build()
                val update = CameraUpdateFactory.newLatLngBounds(bounds, 55)
                if (animate) map.animateCamera(update, 600) else map.moveCamera(update)
            } else {
                val update = CameraUpdateFactory.newLatLngZoom(LatLng(targetPts.first().first, targetPts.first().second), 14.5)
                if (animate) map.animateCamera(update, 600) else map.moveCamera(update)
            }
        }

        if (mv.width > 0 && mv.height > 0) {
            action()
        } else {
            mv.post { action() }
        }
    }

    LaunchedEffect(styleBuilder) {
        val map = mapInstance.value ?: return@LaunchedEffect
        map.applyAttributionControl(provider, customStyleUrl, attributionMarginPx)
        styleAttributions.value = emptyList()
        map.setStyle(styleBuilder) { style ->
            styleAttributions.value = style.sourceAttributions()
            renderMultiRoutes(style, routes, focusedRouteIndex)
            adjustCamera(map, mapView, routes, focusedRouteIndex, animate = false)
        }
    }

    // Pevná výška jako u vykreslení bez mapy: v rolovacím sloupci by mapa jinak neměla z čeho výšku vzít.
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(MULTI_ROUTE_MAP_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(14.dp))
    ) {
        AndroidView(
            factory = { mapView },
            modifier = Modifier.matchParentSize()
        ) { mv ->
            val map = mapInstance.value
            if (map == null) {
                mv.getMapAsync { loadedMap ->
                    mapInstance.value = loadedMap
                    loadedMap.applyAttributionControl(provider, customStyleUrl, attributionMarginPx)
                    loadedMap.setStyle(styleBuilder) { style ->
                        styleAttributions.value = style.sourceAttributions()
                        renderMultiRoutes(style, routes, focusedRouteIndex)
                        adjustCamera(loadedMap, mv, routes, focusedRouteIndex, animate = false)
                    }
                }
            } else {
                val style = map.style
                if (style != null && style.isFullyLoaded) {
                    renderMultiRoutes(style, routes, focusedRouteIndex)
                    adjustCamera(map, mv, routes, focusedRouteIndex, animate = true)
                }
            }
        }
        MapOfflineLabel(Modifier.align(Alignment.TopCenter))
        // Atribuci podkladu kreslí mapa sama, aby ji žádný volající nemohl vynechat.
        MapAttributionLabel(provider, customStyleUrl, styleAttributions.value, Modifier.align(Alignment.BottomEnd))
    }
}

private const val MULTI_ROUTE_MAP_HEIGHT_DP = 280

private fun routeColor(hex: String): Color =
    try {
        Color(android.graphics.Color.parseColor(hex))
    } catch (_: IllegalArgumentException) {
        Color(0xFF38BDF8)
    }

@Composable
fun MapLibreMultiRoute(
    provider: MapProvider,
    customStyleUrl: String?,
    routes: List<Pair<String, List<Pair<Double, Double>>>>,
    modifier: Modifier = Modifier,
) {
    MapLibreMultiRoute(
        provider = provider,
        customStyleUrl = customStyleUrl,
        routes = routes.mapIndexed { idx, (hex, pts) -> MultiRouteItem("Trasa ${idx + 1}", hex, pts) },
        focusedRouteIndex = null,
        modifier = modifier
    )
}
