package app.pulse4.ui

import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Dlaždice mapy v běžném číslování XYZ (řádek 0 je na severu). */
data class MapTile(val z: Int, val x: Int, val y: Int)

/**
 * Oblast, která se ukládá do telefonu vždy celá: jeden čtverec pevné sítě (v Česku asi 50 × 50 km), stejný pro
 * všechny uživatele. Poskytovatel tak při stažení pozná jen tenhle čtverec, ne kudy v něm vede trasa.
 */
data class MapArea(val x: Int, val y: Int) {
    /** Přehled celého světa až po tuhle oblast a pak všechny podrobné dlaždice v ní, v pořadí nezávislém na trase. */
    fun tiles(): List<MapTile> = buildList {
        for (z in 0..ZOOM) add(MapTile(z, x shr (ZOOM - z), y shr (ZOOM - z)))
        for (z in ZOOM + 1..MAX_ZOOM) {
            val side = 1 shl (z - ZOOM)
            for (ty in y * side until (y + 1) * side) for (tx in x * side until (x + 1) * side) add(MapTile(z, tx, ty))
        }
    }

    /** Střed oblasti (šířka, délka), aby šla v seznamu poznat. */
    fun center(): Pair<Double, Double> {
        val n = 1 shl ZOOM
        return Math.toDegrees(atan(sinh(PI * (1 - 2 * (y + HALF) / n)))) to (x + HALF) / n * FULL_CIRCLE - FULL_CIRCLE / 2
    }

    companion object {
        const val ZOOM = 9
        /** Nejpodrobnější dlaždice OpenFreeMap; větší přiblížení si z nich mapa dokreslí sama. */
        const val MAX_ZOOM = 14
        private const val HALF = 0.5
        private const val FULL_CIRCLE = 360.0
        private const val MERCATOR_LIMIT = 85.0
        private const val KM_PER_DEGREE = 111.2
        /** Mapa ukazuje i okolí trasy, proto se k ní přidává okraj. */
        private const val MARGIN_KM = 1.5

        /** Oblasti, které pokryjí trasu i s okrajem; pořadí určuje síť, ne směr trasy. */
        fun covering(route: List<Pair<Double, Double>>): List<MapArea> = route.flatMapTo(HashSet()) { (lat, lon) ->
            val dLat = MARGIN_KM / KM_PER_DEGREE
            val dLon = dLat / cos(Math.toRadians(lat.coerceIn(-MERCATOR_LIMIT, MERCATOR_LIMIT)))
            listOf(at(lat - dLat, lon - dLon), at(lat - dLat, lon + dLon), at(lat + dLat, lon - dLon), at(lat + dLat, lon + dLon))
        }.sortedWith(compareBy({ it.y }, { it.x }))

        private fun at(lat: Double, lon: Double): MapArea {
            val n = 1 shl ZOOM
            val rad = Math.toRadians(lat.coerceIn(-MERCATOR_LIMIT, MERCATOR_LIMIT))
            val x = Math.floor((lon / FULL_CIRCLE + HALF) * n).toInt().mod(n)
            return MapArea(x, Math.floor((1 - asinh(tan(rad)) / PI) / 2 * n).toInt().coerceIn(0, n - 1))
        }
    }
}

/** Mapa OpenFreeMap: styl, ikony i písma má aplikace v sobě, z internetu nebo z telefonu se berou jen dlaždice. */
object OpenFreeMap {
    const val HOST = "tiles.openfreemap.org"
    const val TILE_JSON = "https://$HOST/planet"

    /** Podmínky dovolují na jedno stažení nejvýš 3 000 dlaždic, 50 MB a čtyři požadavky najednou. */
    const val MAX_TILES = 3_000
    const val MAX_BYTES = 50_000_000L
    const val PARALLEL = 4

    private const val SOURCE = "openmaptiles"

    /**
     * Doplní do připraveného stylu [template] zdroje dlaždic a složku písem. [files] jsou uložené oblasti: s nimi ve
     * stylu není žádná internetová adresa, takže mapa nemá co poslat. Prázdný seznam znamená dlaždice z internetu.
     */
    fun style(template: String, fontDir: String, files: List<String>): String {
        val base = Json.parseToJsonElement(template).jsonObject
        val urls = files.map { "mbtiles://$it" }.ifEmpty { listOf(TILE_JSON) }
        val layers = buildJsonArray {
            for (layer in base.getValue("layers").jsonArray.map { it.jsonObject }) {
                if ("source" !in layer) add(layer) else urls.indices.forEach { add(layer.forSource(it)) }
            }
        }
        return JsonObject(
            base + mapOf(
                "glyphs" to JsonPrimitive("file://$fontDir/{fontstack}/{range}.pbf"),
                "sources" to buildJsonObject {
                    urls.forEachIndexed { i, url -> putJsonObject("$SOURCE-$i") { put("type", "vector"); put("url", url) } }
                },
                "layers" to layers,
            ),
        ).toString()
    }

    private fun JsonObject.forSource(index: Int) = JsonObject(
        this + mapOf(
            "id" to JsonPrimitive("${(getValue("id") as JsonPrimitive).content}-$index"),
            "source" to JsonPrimitive("$SOURCE-$index"),
        ),
    )

    /** Šablona adresy dlaždic z odpovědi serveru; jiný server než [HOST] se nepoužije. */
    fun tileTemplate(tileJson: String): String? {
        val tiles = runCatching { Json.parseToJsonElement(tileJson).jsonObject["tiles"] as? JsonArray }.getOrNull()
        val url = (tiles?.firstOrNull() as? JsonPrimitive)?.content.orEmpty()
        return url.takeIf { it.startsWith("https://$HOST/") && listOf("{z}", "{x}", "{y}").all { part -> part in it } }
    }
}
