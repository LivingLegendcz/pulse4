package app.pulse4.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest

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
    )
}
