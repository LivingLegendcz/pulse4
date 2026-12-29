package app.pulse4.ui

import app.pulse4.domain.Tr
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Mapový podklad pod trasou. Vestavěné jsou jen zdroje, jejichž podmínky dovolují použití bez účtu
 * a klíče (se zřetelnou atribucí přímo v mapě); k nim vlastní zdroj uživatele a vykreslení bez mapy.
 *
 * Do nastavení se ukládá [storedName], ne název konstanty: CyclOSM se historicky ukládal jako
 * `CARTO_VOYAGER` a starší verze aplikace ho tak pořád čtou. Dlaždice Esri bez klíče (dříve `CARTO_DARK`
 * a `ESRI_SATELLITE`) aplikace nenabízí, viz [fromStored]; [ESRI_OWN_KEY] jede na klíč uživatele.
 */
enum class MapProvider(
    val storedName: String,
    private val titleText: Tr,
    private val shortLabelText: Tr,
    private val subtitleText: Tr,
    /** Text atribuce, jak ho poskytovatel požaduje. Mapa ho kreslí sama, volající ho nemůže vynechat. */
    private val attributionText: Tr,
    /** Stránka s licencí poskytovatele; otevře se klepnutím na atribuci v mapě. */
    val attributionUrl: String? = null,
    val tileUrls: List<String> = emptyList(),
) {
    OFFLINE_CANVAS(
        storedName = "OFFLINE_CANVAS",
        titleText = Tr("Bez mapy", "No map"),
        shortLabelText = Tr("Bez mapy", "No map"),
        subtitleText = Tr("Nakreslí se jen čára trasy, nic se nestahuje", "Only the route line is drawn, nothing is downloaded"),
        attributionText = Tr("žádný", "none"),
    ),
    OSM_STANDARD(
        storedName = "OSM_STANDARD",
        titleText = Tr("OpenStreetMap (Klasická)", "OpenStreetMap (Classic)"),
        shortLabelText = Tr("OSM"),
        subtitleText = Tr("Podrobná celosvětová mapa ulic, stezek a bodů zájmu", "Detailed worldwide map of streets, trails and points of interest"),
        attributionText = Tr("© OpenStreetMap contributors"),
        attributionUrl = "https://www.openstreetmap.org/copyright",
        tileUrls = listOf("https://tile.openstreetmap.org/{z}/{x}/{y}.png"),
    ),

    /** Styl skládá [OpenFreeMap]; jako jediný zdroj dovoluje uložit celou oblast do telefonu. */
    OPENFREEMAP(
        storedName = "OPENFREEMAP",
        titleText = Tr("OpenFreeMap"),
        shortLabelText = Tr("OpenFreeMap"),
        subtitleText = Tr(
            "Otevřená mapa ulic a cest; okolí trasy jde uložit do telefonu a pak se při prohlížení nic neposílá",
            "Open map of streets and paths; the area around the route can be saved to the phone and then nothing is sent while viewing",
        ),
        attributionText = Tr("OpenFreeMap © OpenMapTiles Data from OpenStreetMap"),
        attributionUrl = "https://www.openstreetmap.org/copyright",
    ),
    OPENTOPOMAP(
        storedName = "OPENTOPOMAP",
        titleText = Tr("OpenTopoMap (Turistická & vrstevnice)", "OpenTopoMap (Hiking & contour lines)"),
        shortLabelText = Tr("Topo"),
        subtitleText = Tr("Topografická mapa s vrstevnicemi, výškopisem a turistickými cestami", "Topographic map with contour lines, elevation and hiking trails"),
        attributionText = Tr("© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)"),
        attributionUrl = "https://opentopomap.org/about",
        tileUrls = listOf(
            "https://a.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://b.tile.opentopomap.org/{z}/{x}/{y}.png",
            "https://c.tile.opentopomap.org/{z}/{x}/{y}.png",
        ),
    ),
    CYCLOSM(
        storedName = "CARTO_VOYAGER",
        titleText = Tr("CyclOSM (Sportovní & Cyklo/Běh)", "CyclOSM (Sport & Cycling/Running)"),
        shortLabelText = Tr("CyclOSM"),
        subtitleText = Tr("Sportovní mapa se zvýrazněním stezek, cyklotras a terénu", "Sports map highlighting trails, cycle routes and terrain"),
        attributionText = Tr("© OpenStreetMap contributors | CyclOSM, OpenStreetMap France"),
        attributionUrl = "https://www.cyclosm.org",
        tileUrls = listOf(
            "https://a.tile-cyclosm.openstreetmap.fr/cyclosm/{z}/{x}/{y}.png",
            "https://b.tile-cyclosm.openstreetmap.fr/cyclosm/{z}/{x}/{y}.png",
        ),
    ),

    /** Jen s vlastním klíčem uživatele z ArcGIS Location Platform. Klíč do adresy doplní až síťová vrstva. */
    ESRI_OWN_KEY(
        storedName = "ESRI_OWN_KEY",
        titleText = Tr("Satelitní snímky (Esri)", "Satellite images (Esri)"),
        shortLabelText = Tr("Satelit", "Satellite"),
        subtitleText = Tr("Letecké a satelitní snímky; stahují se na váš vlastní klíč Esri", "Aerial and satellite images; downloaded with your own Esri key"),
        attributionText = Tr("Powered by Esri | Esri, Vantor, Earthstar Geographics, and the GIS User Community"),
        attributionUrl = "https://www.esri.com",
        tileUrls = listOf("https://$ESRI_TILE_HOST/arcgis/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"),
    ),
    CUSTOM_URL(
        storedName = "CUSTOM_URL",
        titleText = Tr("Vlastní zdroj mapy", "Custom map source"),
        shortLabelText = Tr("Vlastní", "Custom"),
        subtitleText = Tr(
            "Vlastní styl MapLibre (style.json) nebo adresa mapových dlaždic zadaná níže; " +
                "za dodržení podmínek poskytovatele odpovídáte vy",
            "Your own MapLibre style (style.json) or the map tile address entered below; " +
                "you are responsible for following the provider's terms",
        ),
        attributionText = Tr("vlastní adresa mapy", "custom map address"),
    ),
    ;

    val title: String get() = titleText()
    val shortLabel: String get() = shortLabelText()
    val subtitle: String get() = subtitleText()
    val attribution: String get() = attributionText()

    /** Stahuje podklad z internetu: poskytovatel při tom vidí IP adresu telefonu a oblast mapy. */
    val online: Boolean get() = this != OFFLINE_CANVAS

    companion object {
        /** Podklad dospělého, který si sám nevybral. Podmínky OSM použití jako výchozí mapy dovolují. */
        val DEFAULT = OSM_STANDARD

        /** Uložené názvy zdrojů, které aplikace přestala nabízet (dlaždice Esri bez účtu a klíče). */
        private val RETIRED = setOf("CARTO_DARK", "ESRI_SATELLITE")

        /**
         * Přečte uloženou volbu. Chybějící, neznámá nebo vyřazená hodnota znamená „ještě nezvoleno";
         * co se pak ukáže, určuje [MapSourcePolicy.effective].
         */
        fun fromStored(raw: String?): StoredMapChoice {
            val name = raw?.trim().orEmpty()
            val known = entries.firstOrNull { it.storedName == name || it.name == name }
            return when {
                known != null -> StoredMapChoice(known, chosen = true)
                name in RETIRED -> StoredMapChoice.NOT_CHOSEN.copy(retired = true)
                else -> StoredMapChoice.NOT_CHOSEN
            }
        }

        /**
         * Rychlý přepínač u mapy: vestavěné zdroje; vlastní zdroj jen když je právě zvolený. Nezletilému
         * přepínač online zdroje nenabízí (jen ten, který už má zapnutý v nastavení, aby šel vypnout).
         * Satelitní mapa se ukáže, jen když je uložený klíč ([esriReady]).
         */
        fun quickChoices(current: MapProvider, minor: Boolean, esriReady: Boolean): List<MapProvider> =
            entries.filter { it == current || it == OFFLINE_CANVAS || (!minor && it != CUSTOM_URL && (esriReady || it != ESRI_OWN_KEY)) }
    }
}

/** Server satelitních dlaždic Esri; jen k němu se smí přidat klíč uživatele. */
const val ESRI_TILE_HOST = "ibasemaps-api.arcgis.com"

/**
 * Uložená volba podkladu. [chosen] je false, dokud uživatel sám nevybral; [retired] říká, že měl
 * zvolený zdroj, který aplikace už nenabízí.
 */
data class StoredMapChoice(
    val provider: MapProvider,
    val chosen: Boolean,
    val retired: Boolean = false,
) {
    companion object {
        val NOT_CHOSEN = StoredMapChoice(MapProvider.OFFLINE_CANVAS, chosen = false)
    }
}

/** Vlastní zdroj mapy zadaný uživatelem. */
sealed interface CustomMapSource {
    /** Text atribuce, který k adrese uživatel připsal (prázdný = neuveden). */
    val attribution: String

    /** Jméno serveru, ze kterého se stahuje. */
    val host: String

    /** Hotový styl MapLibre (style.json); atribuci si mapa bere i ze stylu. */
    data class StyleJson(
        val url: String,
        override val host: String,
        override val attribution: String,
    ) : CustomMapSource

    /** Šablona rastrových dlaždic; [tileUrls] mají rozepsané subdomény. */
    data class RasterTiles(
        val tileUrls: List<String>,
        override val host: String,
        override val attribution: String,
    ) : CustomMapSource
}

/** Pravidla pro zdroje map: co se smí stáhnout, kdy se na podklad ptát a jak vypadá atribuce. */
object MapSourcePolicy {
    private const val SCHEME = "https://"
    private val TEMPLATE_PARTS = listOf("{z}", "{x}", "{y}")
    private val SUBDOMAINS = listOf("a", "b", "c")
    private const val SUBDOMAIN = "{s}"
    private const val RETINA = "{r}"
    private val TAG = Regex("<[^>]*>")
    private val SPACES = Regex("\\s+")
    private val ENTITIES = listOf("&copy;" to "©", "&nbsp;" to " ", "&quot;" to "\"", "&#39;" to "'", "&amp;" to "&")
    private const val STYLE_SPEC_VERSION = 8
    private const val RASTER_SOURCE = "raster-tiles"
    private const val TILE_SIZE = 256
    private const val MAX_ZOOM = 19

    /**
     * Podklad, který se opravdu kreslí: volba uživatele, jinak u dospělého [MapProvider.DEFAULT]. Nezletilému
     * (ani dokud věk neznáme) se online mapa sama nezapne, dokud si ji nezvolí v nastavení.
     */
    fun effective(choice: StoredMapChoice, minor: Boolean): MapProvider =
        if (choice.chosen || minor) choice.provider else MapProvider.DEFAULT

    /** Kdo mapu dostal bez vlastní volby, tomu se pod ní jednou řekne, co se poskytovatel dozví a jak ji vypnout. */
    fun shouldExplainDefault(choice: StoredMapChoice, minor: Boolean): Boolean = !choice.chosen && !minor

    /**
     * Uložená hodnota vlastního zdroje je `adresa` nebo `adresa text atribuce` (adresa neobsahuje mezery).
     * Vrací dvojici (adresa, atribuce).
     */
    fun splitCustom(stored: String?): Pair<String, String> {
        val value = stored?.trim().orEmpty()
        val cut = value.indexOfFirst { it.isWhitespace() }
        return if (cut < 0) value to "" else value.substring(0, cut) to value.substring(cut).trim()
    }

    /** Opak [splitCustom]; z adresy vyhodí mezery, aby první mezera zůstala oddělovačem. */
    fun joinCustom(url: String, attribution: String): String {
        val cleanUrl = url.filterNot { it.isWhitespace() }
        val cleanAttribution = attribution.replace(SPACES, " ").trim()
        return if (cleanAttribution.isEmpty() || cleanUrl.isEmpty()) cleanUrl else "$cleanUrl $cleanAttribution"
    }

    /**
     * Vlastní zdroj z uložené hodnoty, nebo null, když není použitelný (prázdná nebo ne-https adresa).
     * Null znamená vykreslení bez mapy; žádný náhradní server se nepoužije.
     */
    fun custom(stored: String?): CustomMapSource? {
        val (url, attribution) = splitCustom(stored)
        val host = if (url.startsWith(SCHEME, ignoreCase = true)) hostOf(url) else null
        return when {
            host == null -> null
            TEMPLATE_PARTS.all { it in url } -> CustomMapSource.RasterTiles(expandTemplate(url), host, attribution)
            else -> CustomMapSource.StyleJson(url, host, attribution)
        }
    }

    private fun hostOf(url: String): String? {
        val authority = url.substring(SCHEME.length).substringBefore('/').substringBefore('?')
        val host = authority.substringAfterLast('@').substringBefore(':').replace("$SUBDOMAIN.", "")
        return host.takeIf { h -> h.isNotEmpty() && h.none { it == '{' || it == '}' } }
    }

    /** Zápis šablon běžný u poskytovatelů (Leaflet): `{s}` jsou subdomény a–c, `{r}` přípona pro retinu. */
    private fun expandTemplate(url: String): List<String> {
        val base = url.replace(RETINA, "")
        return if (SUBDOMAIN in base) SUBDOMAINS.map { base.replace(SUBDOMAIN, it) } else listOf(base)
    }

    /** Atribuce ze stylu bývá HTML s odkazy; do popisku v mapě patří jen čitelný text. */
    fun plainAttribution(html: String?): String {
        val noTags = html.orEmpty().replace(TAG, " ")
        val decoded = ENTITIES.fold(noTags) { text, (entity, char) -> text.replace(entity, char) }
        return decoded.replace(SPACES, " ").trim()
    }

    /**
     * Text atribuce vlastního zdroje: co uvedl uživatel, jinak co hlásí načtený styl.
     * Null = nic z toho není; mapa pak ukáže aspoň jméno serveru.
     */
    fun customAttribution(source: CustomMapSource?, styleAttributions: List<String>): String? {
        val own = source?.attribution.orEmpty()
        if (own.isNotBlank()) return own
        val fromStyle = styleAttributions.map(::plainAttribution).filter { it.isNotEmpty() }.distinct()
        return fromStyle.joinToString(" | ").takeIf { it.isNotEmpty() }
    }

    /** Styl MapLibre pro rastrové dlaždice; atribuce je i ve zdroji, aby ji znala sama mapa. */
    fun rasterStyleJson(tileUrls: List<String>, attribution: String?): String = buildJsonObject {
        put("version", STYLE_SPEC_VERSION)
        putJsonObject("sources") {
            putJsonObject(RASTER_SOURCE) {
                put("type", "raster")
                put("tiles", JsonArray(tileUrls.map(::JsonPrimitive)))
                put("tileSize", TILE_SIZE)
                put("minzoom", 0)
                put("maxzoom", MAX_ZOOM)
                if (!attribution.isNullOrBlank()) put("attribution", attribution)
            }
        }
        putJsonArray("layers") {
            add(
                buildJsonObject {
                    put("id", "background-layer")
                    put("type", "raster")
                    put("source", RASTER_SOURCE)
                },
            )
        }
    }.toString()
}
