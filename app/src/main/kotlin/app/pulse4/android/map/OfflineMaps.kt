package app.pulse4.android.map

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.MapArea
import app.pulse4.ui.MapTile
import app.pulse4.ui.OpenFreeMap
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request

/** Oblast mapy uložená v telefonu. */
data class StoredMapArea(val area: MapArea, val file: File, val savedAtMs: Long) {
    val bytes: Long get() = file.length()
}

/** Průběh stahování; [failed] znamená, že se přerušilo a další pokus naváže tam, kde skončilo. */
data class MapDownload(val areas: List<MapArea>, val done: Int, val total: Int, val running: Boolean, val failed: Boolean = false)

/**
 * Mapy OpenFreeMap uložené v telefonu. Každá oblast je jeden soubor MBTiles, který se po dokončení už nemění:
 * mapová knihovna ho čte vlastním SQLite, a dvě kopie SQLite v jednom procesu nesmějí tentýž soubor číst a měnit.
 * Rozpracovaná oblast má proto jinou příponu a mapa o ní neví.
 *
 * Stahuje se jen na pokyn uživatele a jen v mezích podmínek ([OpenFreeMap.MAX_TILES], [OpenFreeMap.MAX_BYTES]).
 */
class OfflineMaps internal constructor(
    private val dir: File,
    private val driver: SQLiteDriver = AndroidSQLiteDriver(),
    private val maxBytes: Long = OpenFreeMap.MAX_BYTES,
    private val client: () -> OkHttpClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _areas = MutableStateFlow(stored(DONE_NAME))
    val areas: StateFlow<List<StoredMapArea>> = _areas.asStateFlow()

    /** Oblasti stažené jen zčásti: mapa je nepoužívá, ale zabírají místo a dají se smazat. */
    private val _unfinished = MutableStateFlow(stored(PART_NAME))
    val unfinished: StateFlow<List<StoredMapArea>> = _unfinished.asStateFlow()

    private val _download = MutableStateFlow<MapDownload?>(null)
    val download: StateFlow<MapDownload?> = _download.asStateFlow()

    /** Soubory, které pokryjí celou [route], nebo null, když některá oblast v telefonu není. */
    fun filesFor(route: List<Pair<Double, Double>>): List<File>? {
        val saved = _areas.value.associateBy { it.area }
        return MapArea.covering(route).map { saved[it]?.file ?: return null }.ifEmpty { null }
    }

    @Synchronized
    fun start(areas: List<MapArea>) {
        if (job?.isActive == true) return
        job = scope.launch { fetch(areas) }
    }

    /** Zastaví stahování; co už je v telefonu, zůstane a příště se na to naváže. */
    fun cancel() {
        job?.cancel()
    }

    /** Smaže oblast včetně rozpracované. */
    @Synchronized
    fun delete(area: MapArea) {
        dir.listFiles()?.filter { it.name.startsWith(prefix(area)) }?.forEach { it.delete() }
        refresh()
    }

    /** Znovu načte seznam ze složky, například po smazání všech dat, a zapomene výsledek minulého stahování. */
    fun refresh() {
        _areas.value = stored(DONE_NAME)
        _unfinished.value = stored(PART_NAME)
        _download.update { last -> last?.takeIf { it.running } }
    }

    private fun stored(name: Regex): List<StoredMapArea> = dir.listFiles().orEmpty().mapNotNull { file ->
        val (x, y, at) = name.matchEntire(file.name)?.destructured ?: return@mapNotNull null
        StoredMapArea(MapArea(x.toInt(), y.toInt()), file, at.toLongOrNull() ?: file.lastModified())
    }.sortedByDescending { it.savedAtMs }.distinctBy { it.area }

    /** Jedno stažení: doplní, co z [areas] chybí, nejvýš do mezí podmínek. Zbytek čeká na další pokyn uživatele. */
    internal suspend fun fetch(areas: List<MapArea>) {
        val missing = areas - _areas.value.map { it.area }.toSet()
        if (missing.isEmpty()) return
        _download.value = MapDownload(missing, 0, 0, running = true)
        var failed = false
        try {
            runCatchingCancellable { fetchMissing(missing) }.onFailure {
                failed = true
                PLog.w("OfflineMaps") { "map download stopped: ${it.javaClass.simpleName}" }
            }
        } finally {
            refresh()
            _download.value = _download.value?.copy(running = false, failed = failed)
        }
    }

    private suspend fun fetchMissing(areas: List<MapArea>) {
        dir.mkdirs()
        val budget = Budget(maxBytes)
        val http = client()
        val template = OpenFreeMap.tileTemplate(String(load(http, OpenFreeMap.TILE_JSON) ?: ByteArray(0), Charsets.UTF_8))
            ?: throw IOException("unexpected tile description")
        for (area in areas) {
            val part = File(dir, prefix(area) + PART)
            val complete = open(part).use { db ->
                val wanted = area.tiles() - db.savedTiles()
                val now = wanted.take(budget.tiles)
                budget.tiles -= now.size
                _download.value = _download.value?.let { it.copy(total = it.total + now.size) }
                var next = 0
                while (next < now.size && budget.bytes > LARGEST_TILE) {
                    // Velikost dlaždice se pozná až po stažení, proto se těsně u meze bere jedna po druhé.
                    val atOnce = if (budget.bytes > LARGEST_TILE * OpenFreeMap.PARALLEL) OpenFreeMap.PARALLEL else 1
                    val group = now.subList(next, minOf(next + atOnce, now.size))
                    next += group.size
                    val loaded = coroutineScope { group.map { tile -> async(Dispatchers.IO) { tile to loadTile(http, template, tile) } }.awaitAll() }
                    db.save(loaded)
                    budget.bytes -= loaded.sumOf { it.second?.size ?: 0 }
                    _download.value = _download.value?.let { it.copy(done = it.done + group.size) }
                }
                db.savedTiles().size == area.tiles().size
            }
            if (!complete) return
            if (!part.renameTo(File(dir, "${prefix(area)}${System.currentTimeMillis()}$DONE"))) throw IOException("cannot store the area")
            refresh()
        }
    }

    /** Kolik ještě dovolují podmínky v tomhle stažení. */
    private class Budget(var bytes: Long, var tiles: Int = OpenFreeMap.MAX_TILES)

    private suspend fun loadTile(http: OkHttpClient, template: String, tile: MapTile): ByteArray? {
        val url = template.replace("{z}", "${tile.z}").replace("{x}", "${tile.x}").replace("{y}", "${tile.y}")
        repeat(RETRIES) { runCatchingCancellable { return load(http, url) } }
        return load(http, url)
    }

    /** Obsah tak, jak přišel (dlaždice zůstávají zabalené gzipem); null = server pro to místo nic nemá. */
    private suspend fun load(http: OkHttpClient, url: String): ByteArray? = runInterruptible(Dispatchers.IO) {
        val request = Request.Builder().url(url).apply { if (url != OpenFreeMap.TILE_JSON) header("Accept-Encoding", "gzip") }.build()
        http.newCall(request).execute().use { response ->
            when {
                response.code == NOT_FOUND || response.code == NO_CONTENT -> null
                !response.isSuccessful -> throw IOException("map server answered ${response.code}")
                else -> response.body.bytes().takeIf { it.isNotEmpty() }
            }
        }
    }

    private fun open(file: File): SQLiteConnection = driver.open(file.absolutePath).also { db ->
        db.execSQL("CREATE TABLE IF NOT EXISTS metadata (name TEXT PRIMARY KEY, value TEXT)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB, " +
                "PRIMARY KEY (zoom_level, tile_column, tile_row))",
        )
        val metadata = mapOf("name" to "OpenFreeMap", "format" to "pbf", "minzoom" to "0", "maxzoom" to "${MapArea.MAX_ZOOM}")
        for ((name, value) in metadata) db.execSQL("INSERT OR REPLACE INTO metadata VALUES ('$name', '$value')")
    }

    private fun SQLiteConnection.savedTiles(): Set<MapTile> = buildSet {
        prepare("SELECT zoom_level, tile_column, tile_row FROM tiles").use { rows ->
            while (rows.step()) {
                val z = rows.getLong(0).toInt()
                add(MapTile(z, rows.getLong(1).toInt(), flip(z, rows.getLong(2).toInt())))
            }
        }
    }

    private fun SQLiteConnection.save(tiles: List<Pair<MapTile, ByteArray?>>) {
        execSQL("BEGIN IMMEDIATE")
        try {
            for ((tile, data) in tiles) {
                prepare("INSERT OR REPLACE INTO tiles VALUES (?, ?, ?, ?)").use { row ->
                    row.bindLong(1, tile.z.toLong())
                    row.bindLong(2, tile.x.toLong())
                    row.bindLong(3, flip(tile.z, tile.y).toLong())
                    if (data == null) row.bindNull(4) else row.bindBlob(4, data)
                    row.step()
                }
            }
            execSQL("COMMIT")
        } catch (e: IllegalStateException) {
            execSQL("ROLLBACK")
            throw IOException(e)
        }
    }

    companion object {
        private const val PART = "part"
        private const val DONE = ".mbtiles"
        /** Největší dlaždice v okolí Prahy má 0,74 MB (celá Evropa v přehledu světa), změřeno 27. 12. 2026. */
        private const val LARGEST_TILE = 1_000_000L
        private const val RETRIES = 2
        private const val NO_CONTENT = 204
        private const val NOT_FOUND = 404
        private const val GLYPH_RANGES = 256
        private val DONE_NAME = Regex("area-(\\d+)-(\\d+)-(\\d+)\\.mbtiles")
        private val PART_NAME = Regex("area-(\\d+)-(\\d+)-($PART)")

        /** Prázdná sada znaků ve formátu písem mapové knihovny. */
        private val EMPTY_GLYPHS = byteArrayOf(0x0A, 0x00)

        /** Složka s mapami; leží mimo zálohy a maže se se zdravotními daty (prozrazuje, kde uživatel sportuje). */
        fun dir(noBackupDir: File): File = File(noBackupDir, "maps")

        private fun prefix(area: MapArea) = "area-${area.x}-${area.y}-"

        /** MBTiles číslují řádky od jihu. */
        private fun flip(z: Int, y: Int): Int = (1 shl z) - 1 - y

        /**
         * Písma mapy rozbalená z aplikace. Rozsahy, které aplikace nemá, dostanou prázdný soubor: na chybějící by mapa
         * čekala a nenakreslila by ani ostatní popisky.
         */
        fun fontDir(context: Context): File {
            val root = File(context.noBackupFilesDir, "map-fonts")
            val ready = File(root, "ready")
            if (ready.exists()) return root
            for (font in listOf("regular", "bold")) {
                val out = File(root, font).apply { mkdirs() }
                val bundled = context.assets.list("maps/fonts/$font").orEmpty().toSet()
                for (i in 0 until GLYPH_RANGES) {
                    val name = "${i * GLYPH_RANGES}-${i * GLYPH_RANGES + GLYPH_RANGES - 1}.pbf"
                    val glyphs = if (name in bundled) context.assets.open("maps/fonts/$font/$name").use { it.readBytes() } else EMPTY_GLYPHS
                    File(out, name).writeBytes(glyphs)
                }
            }
            ready.createNewFile()
            return root
        }
    }
}
