package app.pulse4.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import app.pulse4.android.R
import app.pulse4.domain.MetricType

/**
 * Fotografická ilustrace na pozadí karty / chipu / hero.
 *
 * Proč ne `painterResource`: ten dekóduje vždy plnou bitmapu (1376×768 = 4,2 MB) a to
 * zvlášť pro každý výskyt, takže obrazovka Metriky s ~30 chipy držela >100 MB bitmap.
 *
 * Coil dekóduje obrázek na skutečnou velikost layoutu v pixelech (z constraints), takže:
 *  - 42dp chip na xxxhdpi (4×) dostane bitmapu ~168 px, ne 1376 px;
 *  - hero přes celou šířku tabletu dostane plné rozlišení zdroje – ilustrace se nikdy
 *    nedekóduje menší, než kolik fyzických pixelů na displeji zabírá, takže zůstává
 *    ostrá na zařízeních s vysokou hustotou bodů i na velkých displejích;
 *  - stejné (obrázek, velikost) se sdílí přes paměťovou cache a dekóduje se mimo hlavní vlákno.
 *
 * Zdrojové soubory v `drawable-nodpi` zůstávají v plném rozlišení.
 *
 * Průhlednost se předává jako parametr (kreslí se přímo s alfou), ne přes `Modifier.alpha`,
 * který může vynutit offscreen vrstvu.
 */
@Composable
fun ArtworkImage(
    @DrawableRes res: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alpha: Float = DefaultAlpha,
    colorFilter: ColorFilter? = null,
) {
    val context = LocalPlatformContext.current
    val request = remember(context, res) {
        ImageRequest.Builder(context)
            .data(res)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = contentDescription,
        modifier = modifier,
        contentScale = contentScale,
        alpha = alpha,
        colorFilter = colorFilter,
    )
}

/** Ilustrace; s [tint] se celá převede do odstínů této barvy, aby obrázek patřil k ikoně a křivce metriky. */
@Immutable
data class Artwork(@DrawableRes val res: Int, val tint: Color? = null)

@Composable
fun ArtworkImage(
    artwork: Artwork,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alpha: Float = DefaultAlpha,
) {
    val filter = remember(artwork.tint) { artwork.tint?.let(::artworkTint) }
    ArtworkImage(artwork.res, contentDescription, modifier, contentScale, alpha, filter)
}

/** Jas obrázku v barvě [color]; světlá místa zůstanou skoro bílá a tmavé barvy se zesílí, aby kresba nezanikla. */
private fun artworkTint(color: Color): ColorFilter {
    val gain = 1.4f / maxOf(color.red, color.green, color.blue)
    fun row(channel: Float) = ((channel * 0.84f + 0.16f) * gain).let { floatArrayOf(it * 0.42f, it * 0.42f, it * 0.32f, 0f, 0f) }
    return ColorFilter.colorMatrix(ColorMatrix(row(color.red) + row(color.green) + row(color.blue) + floatArrayOf(0f, 0f, 0f, 1f, 0f)))
}

/** Obrázek metriky v její barvě ([MetricPalette]); jediné místo, kde se metrice obrázek přiřazuje. */
fun metricArtwork(type: MetricType): Artwork = Artwork(metricArtworkRes(type), MetricPalette.of(type))

/** Každá metrika s vlastní kartou má vlastní obrázek; fáze spánku vlastní kartu nemají a sdílejí noční oblohu. */
@DrawableRes
internal fun metricArtworkRes(type: MetricType): Int = when (type) {
    MetricType.HRV -> R.drawable.img_motif_hrv_autonomic
    MetricType.HRV_MORNING -> R.drawable.img_metric_hrv_morning
    MetricType.RESTING_HEART_RATE -> R.drawable.img_motif_heart_real
    MetricType.HEART_RATE -> R.drawable.img_motif_heart_pulse
    MetricType.HEALTH_SNAPSHOT -> R.drawable.img_metric_snapshot
    MetricType.HR_RECOVERY -> R.drawable.img_metric_hr_recovery
    MetricType.BREATHING_HRV -> R.drawable.img_metric_breathing
    MetricType.SLEEP_DURATION, MetricType.SLEEP_DEEP, MetricType.SLEEP_LIGHT, MetricType.SLEEP_REM,
    MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT, MetricType.SLEEP_NAP -> R.drawable.img_motif_sleep_night
    MetricType.SLEEP_SCORE -> R.drawable.img_metric_sleep_score
    MetricType.BODY_BATTERY -> R.drawable.img_motif_body_battery
    MetricType.STRESS -> R.drawable.img_motif_brain_stress
    MetricType.STEPS -> R.drawable.img_motif_steps_trail
    MetricType.CALORIES -> R.drawable.img_metric_calories
    MetricType.ACTIVE_CALORIES -> R.drawable.img_metric_active_calories
    MetricType.DISTANCE -> R.drawable.img_metric_distance
    MetricType.FLOORS -> R.drawable.img_metric_floors
    MetricType.ASCENT -> R.drawable.img_metric_ascent
    MetricType.ALTITUDE -> R.drawable.img_metric_altitude
    MetricType.INTENSITY_MINUTES -> R.drawable.img_metric_intensity
    MetricType.SPO2 -> R.drawable.img_metric_spo2
    MetricType.TEMPERATURE -> R.drawable.img_metric_temperature
    MetricType.RESPIRATION -> R.drawable.img_metric_respiration
    MetricType.WEIGHT -> R.drawable.img_motif_body_silhouette
    MetricType.MUSCLE_MASS -> R.drawable.img_motif_running_stride
    MetricType.FAT_FREE_MASS -> R.drawable.img_metric_ffm
    MetricType.BODY_FAT -> R.drawable.img_motif_body_fat
    MetricType.VISCERAL_FAT -> R.drawable.img_metric_visceral_fat
    MetricType.BODY_WATER -> R.drawable.img_motif_body_water
    MetricType.BONE_MASS -> R.drawable.img_motif_bone_mass
    MetricType.BMR -> R.drawable.img_metric_bmr
    MetricType.METABOLIC_AGE -> R.drawable.img_metric_metabolic_age
    MetricType.PULSE_WAVE_VELOCITY -> R.drawable.img_metric_pwv
    MetricType.VASCULAR_AGE -> R.drawable.img_metric_vascular_age
    MetricType.ECG -> R.drawable.img_motif_ecg_signal
    MetricType.ECG_HR -> R.drawable.img_metric_ecg_hr
    MetricType.ECG_QTC -> R.drawable.img_metric_ecg_qtc
    MetricType.ECG_QRS -> R.drawable.img_metric_ecg_qrs
    MetricType.ECG_AFIB -> R.drawable.img_metric_ecg_afib
}
