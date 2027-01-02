package app.pulse4.android.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.TrainingChoice
import app.pulse4.android.R
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.MetricType
import app.pulse4.ui.SettingsPage
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.compose.rememberConstraintsSizeResolver
import coil3.request.ImageRequest

/** Síla podkreslení karet v celé aplikaci: kresba je poznat, ale text přes ni zůstane čitelný i malým písmem. */
private const val CARD_ARTWORK_ALPHA = 0.4f

/** Vyšší karta mívá delší text drobným písmem přímo přes kresbu, proto je v ní kresba slabší. */
private const val TALL_CARD_ARTWORK_ALPHA = 0.26f

/** Od jaké části výšky obrázku je karta vysoká. */
private const val TALL_CARD = 0.7f

/** Širší kartu (tablet, telefon na šířku) obrázek nevyplní, drží se u jejího pravého okraje. */
private val MAX_ARTWORK_WIDTH = 480.dp

/** Obrázek karet na stránce, které nemají svůj vlastní. */
internal val LocalCardArtwork = staticCompositionLocalOf<Artwork?> { null }

/**
 * Obrázky karet, které nepatří žádné metrice (ty má [metricArtwork]). Každé téma má jednu kresbu a jednu barvu;
 * dvě karty na stejné obrazovce nemají mít stejnou.
 */
internal object CardArt {
    val Day = Artwork(R.drawable.img_card_day, Color(0xFFFBBF24))
    val Run = Artwork(R.drawable.img_motif_running_stride, Color(0xFF2DD4BF))
    val Ride = Artwork(R.drawable.img_card_bike, Color(0xFF60A5FA))
    val Strength = Artwork(R.drawable.img_card_dumbbell, Color(0xFFFB923C))
    val Exercises = Artwork(R.drawable.img_metric_ffm, Color(0xFF2DD4BF))
    val Goal = Artwork(R.drawable.img_card_target, Color(0xFF60A5FA))
    val Records = Artwork(R.drawable.img_card_trophy, Color(0xFFFBBF24))
    val Plan = Artwork(R.drawable.img_card_calendar, Color(0xFFA78BFA))
    val Pace = Artwork(R.drawable.img_metric_intensity, Color(0xFF7DD3FC))
    val People = Artwork(R.drawable.img_card_people, Color(0xFF38BDF8))
    val Family = Artwork(R.drawable.img_card_family, Color(0xFFF9A8D4))
    val Connection = Artwork(R.drawable.img_card_globe, Color(0xFF22D3EE))
    val Privacy = Artwork(R.drawable.img_card_shield, Color(0xFF34D399))
    val Identity = Artwork(R.drawable.img_card_fingerprint, Color(0xFFA78BFA))
    val Storage = Artwork(R.drawable.img_card_vault, Color(0xFF4ADE80))
    val Watch = Artwork(R.drawable.img_metric_snapshot, Color(0xFF2DD4BF))
    val Scale = Artwork(R.drawable.img_card_scale, Color(0xFF93C5FD))
    val Phone = Artwork(R.drawable.img_card_phone, Color(0xFFA3E635))
    val Place = Artwork(R.drawable.img_metric_distance, Color(0xFFFB7185))
    val Comparison = Artwork(R.drawable.img_card_chart, Color(0xFF818CF8))
    val App = Artwork(R.drawable.img_card_gear, Color(0xFF94A3B8))
    val Diagnostics = Artwork(R.drawable.img_metric_ecg_qrs, Color(0xFFF59E0B))
    val Cloud = Artwork(R.drawable.img_card_cloud, Color(0xFF38BDF8))
    val Clock = Artwork(R.drawable.img_card_clock, Color(0xFFFBBF24))
    val Key = Artwork(R.drawable.img_card_key, Color(0xFFFDBA74))
    val Bluetooth = Artwork(R.drawable.img_card_bluetooth, Color(0xFF60A5FA))
    val Explanation = Artwork(R.drawable.img_card_book, Color(0xFFC4B5FD))
    val Send = Artwork(R.drawable.img_card_plane, Color(0xFF2DD4BF))
    val Cable = Artwork(R.drawable.img_card_plug, Color(0xFF4ADE80))
    val Bell = Artwork(R.drawable.img_card_bell, Color(0xFFF472B6))
    val Mail = Artwork(R.drawable.img_card_envelope, Color(0xFFF9A8D4))
    val Sync = Artwork(R.drawable.img_card_sync, Color(0xFF34D399))
    val Link = Artwork(R.drawable.img_card_link, Color(0xFFA3E635))
    val Map = Artwork(R.drawable.img_card_map, Color(0xFF34D399))
    val Satellite = Artwork(R.drawable.img_card_satellite, Color(0xFF7DD3FC))
    val Units = Artwork(R.drawable.img_card_ruler, Color(0xFFFDE047))
    val Widgets = Artwork(R.drawable.img_card_widgets, Color(0xFFA3E635))
    val Person = Artwork(R.drawable.img_card_person, Color(0xFF7DD3FC))
    val Home = Artwork(R.drawable.img_card_house, Color(0xFFFB7185))
    val Compass = Artwork(R.drawable.img_card_compass, Color(0xFFFBBF24))
    val Erase = Artwork(R.drawable.img_card_trash, Color(0xFFF87171))
    val File = Artwork(R.drawable.img_card_sheet, Color(0xFF4ADE80))
    val Package = Artwork(R.drawable.img_card_box, Color(0xFFFB923C))
    val Search = Artwork(R.drawable.img_card_magnifier, Color(0xFF38BDF8))
    val Folder = Artwork(R.drawable.img_card_folder, Color(0xFFFCD34D))
    val Experiment = Artwork(R.drawable.img_card_flask, Color(0xFFE879F9))
    val Filter = Artwork(R.drawable.img_card_funnel, Color(0xFF818CF8))
    val Choices = Artwork(R.drawable.img_card_sliders, Color(0xFF38BDF8))
    val Checklist = Artwork(R.drawable.img_card_checklist, Color(0xFF34D399))
}

/** Stejná kresba v barvě metriky: pro historii a vysvětlení vedle karty, která má obrázek té metriky. */
internal fun Artwork.of(type: MetricType): Artwork = copy(tint = MetricPalette.of(type))

/** Každá značka má na společné stránce vlastní kresbu podle toho, odkud se její data čtou. */
internal fun SourceBrand.artwork(): Artwork = when (this) {
    SourceBrand.POLAR -> CardArt.Watch
    SourceBrand.COROS -> CardArt.Cloud
    SourceBrand.SUUNTO -> CardArt.Bluetooth
}

/** Obrázek karty „Dnešní trénink“ podle toho, co je na ní právě vybrané. */
internal fun TrainingChoice?.artwork(): Artwork = when (this) {
    TrainingChoice.RUN, null -> CardArt.Run
    TrainingChoice.RIDE -> CardArt.Ride
    TrainingChoice.STRENGTH -> CardArt.Strength
    TrainingChoice.CARDIO -> metricArtwork(MetricType.HEART_RATE)
    TrainingChoice.SWIM -> metricArtwork(MetricType.BODY_WATER)
    TrainingChoice.WALK -> metricArtwork(MetricType.STEPS)
    TrainingChoice.MOBILITY -> CardArt.Exercises
    TrainingChoice.REST -> metricArtwork(MetricType.SLEEP_SCORE)
}

/** Obrázek karet na stránce Nastavení; karta s užším tématem má vlastní. */
internal fun SettingsPage.artwork(): Artwork? = when (this) {
    SettingsPage.OVERVIEW -> null
    SettingsPage.GARMIN -> CardArt.Watch
    SettingsPage.WITHINGS -> CardArt.Scale
    SettingsPage.OTHER_WATCHES -> metricArtwork(MetricType.STEPS)
    SettingsPage.HEALTH_CONNECT -> metricArtwork(MetricType.HEART_RATE)
    SettingsPage.WEIGHT -> metricArtwork(MetricType.WEIGHT)
    SettingsPage.SHARING -> CardArt.People
    SettingsPage.CONNECTION -> CardArt.Connection
    SettingsPage.FAMILY -> CardArt.Family
    SettingsPage.HIDDEN_PLACES -> CardArt.Home
    SettingsPage.BACKUP -> CardArt.Storage
    SettingsPage.IDENTITY -> CardArt.Identity
    SettingsPage.GUIDE -> CardArt.Day
    SettingsPage.PROFILE -> metricArtwork(MetricType.BMR)
    SettingsPage.DISPLAY -> CardArt.Comparison
    SettingsPage.BACKGROUND -> CardArt.Phone
    SettingsPage.ABOUT -> CardArt.App
    SettingsPage.DIAGNOSTICS -> CardArt.Diagnostics
}

/**
 * Slabé podkreslení karty; patří na obsah karty před jeho `padding`. Obrázek se kreslí v barvě [Artwork.tint] a
 * jeho tmavá místa jsou průhledná, takže karta zůstane ve své barvě. V nízké kartě je vidět jeho střed, ve vysoké
 * zůstane nahoře, aby se nezvětšil přes celý text.
 */
@Composable
internal fun Modifier.cardArtwork(artwork: Artwork?): Modifier {
    if (artwork == null) return this
    val context = LocalPlatformContext.current
    val size = rememberConstraintsSizeResolver()
    val request = remember(context, artwork.res, size) { ImageRequest.Builder(context).data(artwork.res).size(size).build() }
    val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.FillWidth)
    val (strong, calm) = remember(artwork.tint) { listOf(CARD_ARTWORK_ALPHA, TALL_CARD_ARTWORK_ALPHA).map { lightOnly(artwork.tint ?: Color.White, it) } }
    return fillMaxWidth().then(size).drawBehind {
        val source = painter.intrinsicSize
        if (!source.isSpecified || source.width <= 0f) return@drawBehind
        val w = minOf(this.size.width, MAX_ARTWORK_WIDTH.toPx())
        val picture = Size(w, w * source.height / source.width)
        val left = this.size.width - w
        val top = minOf(0f, (this.size.height - picture.height) / 2)
        val filter = if (this.size.height > picture.height * TALL_CARD) calm else strong
        fun image() = translate(left, top) { with(painter) { draw(picture, colorFilter = filter) } }
        if (top < 0f) return@drawBehind clipRect { image() }
        // Karta je vyšší než obrázek: jeho spodní okraj se ztratí do barvy karty.
        drawIntoCanvas { canvas ->
            canvas.saveLayer(Rect(left, 0f, this.size.width, picture.height), Paint())
            image()
            drawRect(Brush.verticalGradient(0.75f to Color.Black, 1f to Color.Transparent, endY = picture.height), size = Size(this.size.width, picture.height), blendMode = BlendMode.DstIn)
            canvas.restore()
        }
    }
}

/** Barva [color] tam, kde obrázek svítí, průhlednost podle jeho jasu. Sílu nese filtr: průhlednost zadaná při kreslení by se v něm ztratila. */
private fun lightOnly(color: Color, alpha: Float): ColorFilter {
    fun row(channel: Float) = floatArrayOf(0.12f, 0.12f, 0.1f, 0f, channel * 0.9f * 255f)
    return ColorFilter.colorMatrix(ColorMatrix(row(color.red) + row(color.green) + row(color.blue) + floatArrayOf(0.36f * alpha, 0.36f * alpha, 0.28f * alpha, 0f, 0f)))
}
