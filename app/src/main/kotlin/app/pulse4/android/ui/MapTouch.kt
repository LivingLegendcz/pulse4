package app.pulse4.android.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView

private const val MIN_SPAN_DEG = 1e-5
private const val FIT_MS = 400

/**
 * Jeden prst přes mapu roluje stránku, mapa se hýbe až dvěma: jinak se při čtení detailu posouvala místo stránky.
 * Otáčení a naklánění je vypnuté, protože by z tahu dvěma prsty dělalo otočenou mapu místo posunu.
 */
internal fun MapView.moveWithTwoFingers() {
    var map: MapLibreMap? = null
    getMapAsync {
        map = it
        it.uiSettings.isScrollGesturesEnabled = false
        it.uiSettings.isRotateGesturesEnabled = false
        it.uiSettings.isTiltGesturesEnabled = false
    }
    claimTwoFingers { map?.uiSettings?.isScrollGesturesEnabled = it }
}

/** Po druhém prstu patří celé gesto až do zvednutí posledního tomuto pohledu, ne stránce; další dotek začíná zase jedním. */
@SuppressLint("ClickableViewAccessibility") // klepnutí dál obsluhuje sám pohled, posluchač nic nespotřebuje
internal fun View.claimTwoFingers(onClaim: (Boolean) -> Unit) = setOnTouchListener { view, event ->
    if (event.actionMasked == MotionEvent.ACTION_DOWN || event.pointerCount > 1) {
        val two = event.pointerCount > 1
        onClaim(two)
        view.parent?.requestDisallowInterceptTouchEvent(two)
    }
    false
}

/** Celá trasa ve výřezu. */
internal fun MapLibreMap.showAll(points: List<Pair<Double, Double>>, paddingPx: Int, smallZoom: Double, animate: Boolean) {
    val first = points.firstOrNull() ?: return
    val wide = points.maxOf { it.first } - points.minOf { it.first } > MIN_SPAN_DEG && points.maxOf { it.second } - points.minOf { it.second } > MIN_SPAN_DEG
    val update = if (wide) {
        CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(points.map { LatLng(it.first, it.second) }).build(), paddingPx)
    } else {
        CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(LatLng(first.first, first.second)).zoom(smallZoom).build())
    }
    if (animate) animateCamera(update, FIT_MS) else moveCamera(update)
}

/** Hlásí, že mapou pohnul člověk, ne aplikace. */
internal fun MapLibreMap.onMovedByHand(moved: () -> Unit) =
    addOnCameraMoveStartedListener { if (it == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) moved() }

/** Horní okraj mapy: stav bez internetu a po posunutí tlačítko zpět na celou trasu. [moved] se čte jen tady, aby posun mapu nepřekreslil. */
@Composable
internal fun BoxScope.MapTopControls(stored: Boolean, moved: State<Boolean>, onShowAll: () -> Unit) {
    Column(Modifier.align(Alignment.TopCenter).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!stored) MapOfflineLabel()
        if (moved.value) {
            FilledTonalButton(onClick = onShowAll, modifier = Modifier.align(Alignment.End).padding(8.dp)) { Text(stringResource(R.string.map_show_all)) }
        }
    }
}

@Composable
internal fun MapFingersHint(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.map_two_fingers),
        modifier.padding(8.dp).background(Color(0xE00F172A), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 5.dp),
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
    )
}
