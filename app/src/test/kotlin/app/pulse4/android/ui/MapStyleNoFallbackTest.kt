package app.pulse4.android.ui

import app.pulse4.ui.MapProvider
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Šestý bezpečnostní audit, nález 13: vlastní mapový zdroj s prázdnou nebo ne-https adresou dřív potichu
 * stahoval dlaždice z cizího serveru (Carto). Bez použitelné adresy se nesmí stahovat nic: styl neexistuje
 * a obrazovka kreslí trasu na plátno.
 */
class MapStyleNoFallbackTest {
    private fun file(rel: String): File =
        listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.exists() }
            ?: error("cannot find $rel from ${File(".").absolutePath}")

    @Test
    fun customSourceWithoutAUsableAddressHasNoStyle() {
        val unusable = listOf(
            null, "", "   ", "http://tiles.example/style.json", "http://tiles.example/{z}/{x}/{y}.png",
            "tiles.example/style.json", "//tiles.example/style.json", "https://", "https:///style.json",
            "ftp://tiles.example/style.json", "file:///sdcard/style.json", "asset://style.json",
            "content://app.pulse4/style.json", "mapbox://styles/x/y", "javascript:alert(1)",
            " http://tiles.example/style.json Attribution", "https://{s}/{z}/{x}/{y}.png",
        )
        for (stored in unusable) {
            assertNull(buildStyleBuilder(MapProvider.CUSTOM_URL, stored), "custom source '$stored' must not load anything")
        }
    }

    @Test
    fun theOfflineChoiceIgnoresAStoredCustomAddress() {
        assertNull(buildStyleBuilder(MapProvider.OFFLINE_CANVAS, "https://tiles.example/style.json"))
        assertNull(buildStyleBuilder(MapProvider.OFFLINE_CANVAS, null))
    }

    @Test
    fun aUsableSourceStillGetsAStyle() {
        assertNotNull(buildStyleBuilder(MapProvider.CUSTOM_URL, "https://tiles.example/style.json"))
        assertNotNull(buildStyleBuilder(MapProvider.CUSTOM_URL, "https://tiles.example/{z}/{x}/{y}.png © Example"))
        assertNotNull(buildStyleBuilder(MapProvider.OSM_STANDARD, null))
    }

    @Test
    fun bothMapsDrawTheRouteOnACanvasWhenThereIsNoStyle() {
        val src = file("src/main/kotlin/app/pulse4/android/ui/MapRoute.kt").readText()
        val guards = Regex(
            """val mapStyle = rememberRouteMapStyle\(provider, customStyleUrl, [^\n]*\)\s+val styleBuilder = mapStyle\?\.builder\s+""" +
                """if \(styleBuilder == null\) \{\s+//[^\n]*\n\s+(RouteCanvas|MultiRouteCanvas)\([^\n]*\n\s+return\s+\}""",
        ).findAll(src).map { it.groupValues[1] }.toList()
        assertEquals(listOf("RouteCanvas", "MultiRouteCanvas"), guards, "the canvas replaces the map before any MapView exists")
        assertEquals(0, Regex("""buildStyleBuilder\(provider, customStyleUrl\)""").findAll(src).count())
        // The style reaches the map only through the checked builder.
        assertEquals(
            Regex("""\.setStyle\(""").findAll(src).count(),
            Regex("""\.setStyle\(styleBuilder\)""").findAll(src).count(),
        )
    }

    @Test
    fun noSubstituteTileServerIsLeftInTheSources() {
        val banned = listOf("cartocdn", "carto.com", "arcgisonline", "stadiamaps", "api.mapbox.com", "tile.thunderforest")
        val roots = listOf("app/src/main", "ui-logic/src/main").map { rel ->
            listOf(File(rel), File("../$rel")).firstOrNull { it.isDirectory } ?: error("cannot find $rel from ${File(".").absolutePath}")
        }
        val hits = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "json") }.flatMap { f ->
                val text = f.readText()
                banned.filter { it in text }.map { "${f.name}: $it" }
            }
        }
        assertTrue(hits.isEmpty(), hits.joinToString())
    }
}
