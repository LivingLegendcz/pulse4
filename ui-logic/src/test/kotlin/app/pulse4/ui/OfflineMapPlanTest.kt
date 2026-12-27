package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OfflineMapPlanTest {
    private val prague = 50.0875 to 14.4213
    private val template = """{"version":8,"sprite":"asset://maps/ofm","layers":[
        {"id":"background","type":"background"},{"id":"water","type":"fill","source":"openmaptiles","source-layer":"water"}]}"""

    @Test
    fun `routes anywhere in the square ask for the same tiles in the same order`() {
        val area = MapArea.covering(listOf(prague)).single()
        assertEquals(MapArea(276, 173), area)
        val other = MapArea.covering(listOf(prague.first + 0.05 to prague.second + 0.1, prague))
        assertEquals(listOf(area), other)
        val tiles = area.tiles()
        assertEquals(tiles.size, tiles.toSet().size)
        assertEquals(10 + 4 + 16 + 64 + 256 + 1024, tiles.size)
        assertTrue(2 * tiles.size <= OpenFreeMap.MAX_TILES, "two areas fit into one download")
        assertEquals(MapTile(0, 0, 0), tiles.first())
        assertTrue(tiles.filter { it.z == 14 }.all { it.x shr 5 == area.x && it.y shr 5 == area.y })
        val (lat, lon) = area.center()
        assertEquals(50.06, lat, 0.3)
        assertEquals(14.41, lon, 0.4)
    }

    @Test
    fun `a route near the edge takes the neighbour too and the direction of the route does not matter`() {
        val edge = 14.0625 // hranice čtverců 275 a 276
        val route = listOf(50.0 to edge - 0.2, 50.0 to edge - 0.005)
        assertEquals(listOf(275, 276), MapArea.covering(route).map { it.x }.distinct())
        assertEquals(MapArea.covering(route), MapArea.covering(route.reversed()))
        assertTrue(MapArea.covering(emptyList()).isEmpty())
        // Datová hranice a póly nesmějí vést mimo mapu.
        for (point in listOf(0.0 to 179.999, 0.0 to -180.0, 89.9 to 10.0, -89.9 to 10.0)) {
            for (a in MapArea.covering(listOf(point))) assertTrue(a.x in 0..511 && a.y in 0..511, "$point -> $a")
        }
    }

    @Test
    fun `a style made of stored areas contains no internet address`() {
        val stored = OpenFreeMap.style(template, "/data/fonts", listOf("/data/maps/a.mbtiles", "/data/maps/b.mbtiles"))
        assertFalse("http" in stored, stored)
        val style = Json.parseToJsonElement(stored).jsonObject
        assertEquals(listOf("background", "water-0", "water-1"), style.getValue("layers").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        assertEquals("mbtiles:///data/maps/b.mbtiles", style.getValue("sources").jsonObject.getValue("openmaptiles-1").jsonObject.getValue("url").jsonPrimitive.content)

        val online = OpenFreeMap.style(template, "/data/fonts", emptyList())
        assertEquals(1, Regex("https?://").findAll(online).count(), "only the tiles come from the internet")
        assertTrue(OpenFreeMap.TILE_JSON in online)
    }

    @Test
    fun `tiles are taken only from the OpenFreeMap server`() {
        val good = "https://tiles.openfreemap.org/planet/20261220_001001_pt/{z}/{x}/{y}.pbf"
        assertEquals(good, OpenFreeMap.tileTemplate("""{"tiles":["$good"]}"""))
        val refused = listOf(
            "", "[]", "{}", """{"tiles":[]}""", """{"tiles":["https://example.org/{z}/{x}/{y}.pbf"]}""",
            """{"tiles":["http://tiles.openfreemap.org/{z}/{x}/{y}.pbf"]}""", """{"tiles":["https://tiles.openfreemap.org/planet"]}""",
        )
        for (json in refused) assertNull(OpenFreeMap.tileTemplate(json), json)
    }
}
