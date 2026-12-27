package app.pulse4.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapSourcePolicyTest {

    @Test
    fun `without a choice an adult sees OpenStreetMap and a minor no map`() {
        for (raw in listOf(null, "", "  ", "NO_SUCH_SOURCE", "CARTO_DARK", "ESRI_SATELLITE")) {
            val choice = MapProvider.fromStored(raw)
            assertFalse(choice.chosen, "stored=$raw")
            assertEquals(MapProvider.OSM_STANDARD, MapSourcePolicy.effective(choice, minor = false), "stored=$raw")
            assertEquals(MapProvider.OFFLINE_CANVAS, MapSourcePolicy.effective(choice, minor = true), "stored=$raw")
        }
        for (provider in MapProvider.entries) for (minor in listOf(true, false)) {
            assertEquals(provider, MapSourcePolicy.effective(MapProvider.fromStored(provider.storedName), minor), "a choice always wins")
        }
    }

    @Test
    fun `stored names written by older versions stay readable`() {
        assertEquals(MapProvider.OSM_STANDARD, MapProvider.fromStored("OSM_STANDARD").provider)
        assertEquals(MapProvider.OPENTOPOMAP, MapProvider.fromStored("OPENTOPOMAP").provider)
        assertEquals(MapProvider.CYCLOSM, MapProvider.fromStored("CARTO_VOYAGER").provider)
        assertEquals(MapProvider.CUSTOM_URL, MapProvider.fromStored("CUSTOM_URL").provider)
        assertEquals(MapProvider.OFFLINE_CANVAS, MapProvider.fromStored("OFFLINE_CANVAS").provider)
        assertTrue(MapProvider.fromStored("OFFLINE_CANVAS").chosen, "an explicit choice of no map is a choice")
    }

    @Test
    fun `every source survives a save and load and keeps the name older versions understand`() {
        for (provider in MapProvider.entries) {
            val loaded = MapProvider.fromStored(provider.storedName)
            assertEquals(provider, loaded.provider)
            assertTrue(loaded.chosen)
        }
        // CyclOSM used to be stored under the name of the source it replaced.
        assertEquals("CARTO_VOYAGER", MapProvider.CYCLOSM.storedName)
        assertEquals(MapProvider.CYCLOSM, MapProvider.fromStored("CYCLOSM").provider)
        assertEquals(MapProvider.entries.size, MapProvider.entries.map { it.storedName }.toSet().size)
    }

    @Test
    fun `a retired Esri source counts as no choice`() {
        for (raw in listOf("CARTO_DARK", "ESRI_SATELLITE")) {
            val choice = MapProvider.fromStored(raw)
            assertEquals(MapProvider.OFFLINE_CANVAS, choice.provider)
            assertFalse(choice.chosen)
            assertTrue(choice.retired)
        }
    }

    @Test
    fun `built in sources use only servers that allow use without an account or key`() {
        val allowedHosts = listOf("tile.openstreetmap.org", "tile.opentopomap.org", "tile-cyclosm.openstreetmap.fr")
        val urls = (MapProvider.entries - MapProvider.ESRI_OWN_KEY).flatMap { it.tileUrls }
        assertTrue(urls.isNotEmpty())
        for (url in urls) {
            assertTrue(url.startsWith("https://"), url)
            val host = url.removePrefix("https://").substringBefore('/')
            assertTrue(allowedHosts.any { host == it || host.endsWith(".$it") }, "unexpected tile host $host")
            assertFalse("arcgis" in url || "cartocdn" in url, url)
        }
    }

    @Test
    fun `every online built in source carries its attribution and a licence page`() {
        val builtIn = MapProvider.entries.filter { it.tileUrls.isNotEmpty() }
        assertEquals(
            listOf(MapProvider.OSM_STANDARD, MapProvider.OPENTOPOMAP, MapProvider.CYCLOSM, MapProvider.ESRI_OWN_KEY),
            builtIn,
        )
        for (provider in builtIn) {
            assertTrue(provider.online)
            val credit = if (provider == MapProvider.ESRI_OWN_KEY) "Powered by Esri" else "© OpenStreetMap contributors"
            assertTrue(credit in provider.attribution, provider.name)
            assertTrue(provider.attributionUrl.orEmpty().startsWith("https://"), provider.name)
        }
    }

    @Test
    fun `the quick switch offers the custom source only while it is selected`() {
        assertFalse(MapProvider.CUSTOM_URL in MapProvider.quickChoices(MapProvider.OSM_STANDARD, minor = false, esriReady = true))
        assertTrue(MapProvider.CUSTOM_URL in MapProvider.quickChoices(MapProvider.CUSTOM_URL, minor = false, esriReady = false))
        assertEquals(
            listOf(MapProvider.OFFLINE_CANVAS, MapProvider.OSM_STANDARD, MapProvider.OPENFREEMAP, MapProvider.OPENTOPOMAP, MapProvider.CYCLOSM),
            MapProvider.quickChoices(MapProvider.OFFLINE_CANVAS, minor = false, esriReady = false),
        )
    }

    @Test
    fun `the Esri map appears only with a key and its address never contains one`() {
        val offered = MapProvider.quickChoices(MapProvider.OSM_STANDARD, minor = false, esriReady = true)
        assertTrue(MapProvider.ESRI_OWN_KEY in offered)
        assertEquals(offered - MapProvider.ESRI_OWN_KEY, MapProvider.quickChoices(MapProvider.OSM_STANDARD, minor = false, esriReady = false))
        assertTrue(MapProvider.ESRI_OWN_KEY.tileUrls.none { "token" in it || "?" in it })
    }

    @Test
    fun `the quick switch does not offer online maps to a minor`() {
        assertEquals(listOf(MapProvider.OFFLINE_CANVAS), MapProvider.quickChoices(MapProvider.OFFLINE_CANVAS, minor = true, esriReady = true))
        // A source switched on in Settings stays visible, so that it can be switched off here.
        assertEquals(
            listOf(MapProvider.OFFLINE_CANVAS, MapProvider.OPENTOPOMAP),
            MapProvider.quickChoices(MapProvider.OPENTOPOMAP, minor = true, esriReady = true),
        )
    }

    @Test
    fun `only an adult who has not chosen yet is told about the map that turned itself on`() {
        val notChosen = StoredMapChoice.NOT_CHOSEN
        val chosen = MapProvider.fromStored("OSM_STANDARD")
        val retired = MapProvider.fromStored("CARTO_DARK")
        assertTrue(MapSourcePolicy.shouldExplainDefault(notChosen, minor = false))
        assertTrue(MapSourcePolicy.shouldExplainDefault(retired, minor = false))
        assertFalse(MapSourcePolicy.shouldExplainDefault(chosen, minor = false))
        assertFalse(MapSourcePolicy.shouldExplainDefault(notChosen, minor = true))
        assertFalse(MapSourcePolicy.shouldExplainDefault(retired, minor = true))
    }

    @Test
    fun `an empty or non https custom address means no map and no substitute server`() {
        for (stored in listOf(null, "", "   ", "http://tiles.example.org/style.json", "tiles.example.org", "https://")) {
            assertNull(MapSourcePolicy.custom(stored), "stored=$stored")
        }
    }

    @Test
    fun `a custom style address is used as it is`() {
        val source = MapSourcePolicy.custom("  https://maps.example.org/styles/basic/style.json?key=abc  ")
        assertIs<CustomMapSource.StyleJson>(source)
        assertEquals("https://maps.example.org/styles/basic/style.json?key=abc", source.url)
        assertEquals("maps.example.org", source.host)
        assertEquals("", source.attribution)
    }

    @Test
    fun `a custom tile template carries the attribution the user wrote next to it`() {
        val source = MapSourcePolicy.custom("https://{s}.tiles.example.org/{z}/{x}/{y}{r}.png © Example contributors")
        assertIs<CustomMapSource.RasterTiles>(source)
        assertEquals(
            listOf(
                "https://a.tiles.example.org/{z}/{x}/{y}.png",
                "https://b.tiles.example.org/{z}/{x}/{y}.png",
                "https://c.tiles.example.org/{z}/{x}/{y}.png",
            ),
            source.tileUrls,
        )
        assertEquals("tiles.example.org", source.host)
        assertEquals("© Example contributors", source.attribution)

        val plain = MapSourcePolicy.custom("https://tiles.example.org:8443/{z}/{x}/{y}.png")
        assertIs<CustomMapSource.RasterTiles>(plain)
        assertEquals(listOf("https://tiles.example.org:8443/{z}/{x}/{y}.png"), plain.tileUrls)
        assertEquals("tiles.example.org", plain.host)
    }

    @Test
    fun `address and attribution survive the round trip through one stored value`() {
        val stored = MapSourcePolicy.joinCustom(" https://tiles.example.org/{z}/{x}/{y}.png ", "  © Example   contributors ")
        assertEquals("https://tiles.example.org/{z}/{x}/{y}.png © Example contributors", stored)
        assertEquals(
            "https://tiles.example.org/{z}/{x}/{y}.png" to "© Example contributors",
            MapSourcePolicy.splitCustom(stored),
        )
        assertEquals("https://tiles.example.org/style.json", MapSourcePolicy.joinCustom("https://tiles.example.org/style.json", " "))
        assertEquals("", MapSourcePolicy.joinCustom("", "© Nobody"))
        assertEquals("" to "", MapSourcePolicy.splitCustom(null))
    }

    @Test
    fun `custom attribution prefers the user text and falls back to what the style reports`() {
        val withText = MapSourcePolicy.custom("https://maps.example.org/style.json © Example")
        val withoutText = MapSourcePolicy.custom("https://maps.example.org/style.json")
        val fromStyle = listOf(
            """<a href="https://www.example.org/copyright" target="_blank">&copy; Example</a>""",
            """<a href="https://www.openstreetmap.org/copyright">&copy; OpenStreetMap contributors</a>""",
            "",
            """<a href="https://www.example.org/copyright" target="_blank">&copy; Example</a>""",
        )
        assertEquals("© Example", MapSourcePolicy.customAttribution(withText, fromStyle))
        assertEquals(
            "© Example | © OpenStreetMap contributors",
            MapSourcePolicy.customAttribution(withoutText, fromStyle),
        )
        assertNull(MapSourcePolicy.customAttribution(withoutText, emptyList()))
        assertNull(MapSourcePolicy.customAttribution(null, listOf(" ")))
    }

    @Test
    fun `plain attribution drops markup and decodes entities`() {
        assertEquals(
            "© A & B contributors",
            MapSourcePolicy.plainAttribution(
                """
                <a href="x">&copy;&nbsp;A &amp; B</a>
                  <b>contributors</b>
                """.trimIndent(),
            ),
        )
        assertEquals("", MapSourcePolicy.plainAttribution(null))
    }

    @Test
    fun `the raster style names its tiles and its attribution`() {
        val attribution = """© "Quoted" contributors \ co"""
        val style = Json.parseToJsonElement(
            MapSourcePolicy.rasterStyleJson(MapProvider.OPENTOPOMAP.tileUrls, attribution),
        ).jsonObject
        val source = style.getValue("sources").jsonObject.getValue("raster-tiles").jsonObject
        assertEquals(8, style.getValue("version").jsonPrimitive.content.toInt())
        assertEquals("raster", source.getValue("type").jsonPrimitive.content)
        assertEquals(MapProvider.OPENTOPOMAP.tileUrls, source.getValue("tiles").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(attribution, source.getValue("attribution").jsonPrimitive.content)
        val layer = style.getValue("layers").jsonArray.single().jsonObject
        assertEquals("raster-tiles", layer.getValue("source").jsonPrimitive.content)

        val bare = Json.parseToJsonElement(MapSourcePolicy.rasterStyleJson(listOf("https://t.example.org/{z}/{x}/{y}.png"), " "))
        assertFalse("attribution" in bare.jsonObject.getValue("sources").jsonObject.getValue("raster-tiles").jsonObject)
    }
}
