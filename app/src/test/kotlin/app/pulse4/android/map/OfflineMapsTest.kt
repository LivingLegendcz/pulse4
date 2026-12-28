package app.pulse4.android.map

import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.ui.MapArea
import app.pulse4.ui.OpenFreeMap
import java.io.File
import java.sql.DriverManager
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class OfflineMapsTest {
    private val dir: File = createTempDirectory("pulse4-maps").toFile()
    private val sent = Collections.synchronizedList(ArrayList<Request>())
    private val running = AtomicInteger()
    private val mostAtOnce = AtomicInteger()
    private var tileSize = 100
    private var failAfter = Int.MAX_VALUE
    private val area = MapArea(276, 173)
    private val route = listOf(50.0875 to 14.4213)

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private val http = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            sent += chain.request()
            val path = chain.request().url.encodedPath
            val (code, body) = when {
                path == "/planet" -> 200 to """{"tiles":["https://${OpenFreeMap.HOST}/planet/v1/{z}/{x}/{y}.pbf"]}""".toByteArray()
                sent.size > failAfter -> 503 to ByteArray(0)
                path.endsWith("/14/8832/5536.pbf") -> 204 to ByteArray(0)
                else -> 200 to ByteArray(tileSize) { path.hashCode().toByte() }
            }
            running.decrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody()).build()
        },
    ).build()

    private fun maps(maxBytes: Long = OpenFreeMap.MAX_BYTES) = OfflineMaps(dir, TestJdbcSqliteDriver(), maxBytes) { http }

    @Test
    fun `a stored area covers the route, survives a restart and is not asked for again`() = runBlocking {
        val maps = maps()
        assertNull(maps.filesFor(route))
        maps.fetch(listOf(area))
        val file = assertNotNull(maps.filesFor(route)).single()
        assertEquals(listOf(file), maps().filesFor(route))
        assertFalse(assertNotNull(maps.download.value).let { it.running || it.failed })

        val tiles = sent.filter { it.url.encodedPath != "/planet" }
        assertEquals(area.tiles().size, tiles.map { it.url }.toSet().size)
        assertTrue(sent.all { it.url.host == OpenFreeMap.HOST && it.url.isHttps && it.url.query == null })
        assertTrue(tiles.all { it.header("Accept-Encoding") == "gzip" })
        assertTrue(mostAtOnce.get() <= OpenFreeMap.PARALLEL)

        val before = sent.size
        maps.fetch(listOf(area))
        assertEquals(before, sent.size)

        // Mapová knihovna čte řádky od jihu a tam, kde server nic nemá, dostane prázdno.
        DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            fun tile(z: Int, x: Int, y: Int) = db.createStatement().executeQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level=$z AND tile_column=$x AND tile_row=${(1 shl z) - 1 - y}",
            ).let { assertTrue(it.next()); it.getBytes(1) }
            assertContentEquals(ByteArray(tileSize) { "/planet/v1/9/276/173.pbf".hashCode().toByte() }, tile(9, 276, 173))
            assertNull(tile(14, 8832, 5536))
        }
        maps.delete(area)
        assertNull(maps.filesFor(route))
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `an interrupted download is not used by the map and continues where it stopped`() = runBlocking {
        failAfter = 500
        val maps = maps()
        maps.fetch(listOf(area))
        assertTrue(assertNotNull(maps.download.value).failed)
        assertNull(maps.filesFor(route))
        assertEquals(listOf(area), maps.unfinished.value.map { it.area })

        failAfter = Int.MAX_VALUE
        val before = sent.size
        maps().also { it.fetch(listOf(area)) }.let { assertNotNull(it.filesFor(route)) }
        assertTrue(sent.size - before < area.tiles().size - 400)
    }

    @Test
    fun `a partly downloaded area can be deleted and leaves no trace of the attempt`() = runBlocking {
        failAfter = 500
        val maps = maps()
        maps.fetch(listOf(area))
        maps.delete(area)
        assertTrue(maps.unfinished.value.isEmpty())
        assertNull(maps.download.value)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `one download stays within the limits of the provider and the rest waits for another tap`() = runBlocking {
        val areas = listOf(area, MapArea(277, 173), MapArea(278, 173))
        val maps = maps()
        maps.fetch(areas)
        assertEquals(OpenFreeMap.MAX_TILES, sent.count { it.url.encodedPath != "/planet" })
        assertEquals(areas.take(2).toSet(), maps.areas.value.map { it.area }.toSet())
        maps.fetch(areas)
        assertEquals(areas.toSet(), maps.areas.value.map { it.area }.toSet())

        maps.delete(area)
        sent.clear()
        tileSize = 100_000
        val limit = 5_000_000L
        val small = maps(limit)
        small.fetch(listOf(area))
        assertTrue(sent.size * tileSize < limit)
        assertNull(small.filesFor(route))
        assertFalse(assertNotNull(small.download.value).failed)
    }
}
