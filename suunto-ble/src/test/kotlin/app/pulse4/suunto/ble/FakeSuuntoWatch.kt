package app.pulse4.suunto.ble

import java.io.ByteArrayOutputStream

/** Skládání dat ve formátu hodinek. Všechny hodnoty v testech jsou vymyšlené. */
internal object WatchData {
    fun f(value: Double): ByteArray = le(value.toFloat().toRawBits().toLong() and 0xFFFFFFFFL, 4)
    fun chunk(id: Int, value: ByteArray): ByteArray =
        bytes(id) + (if (value.size < 255) bytes(value.size) else bytes(255) + le(value.size.toLong(), 4)) + value

    fun file(magic: String, parts: List<ByteArray>): ByteArray = parts.fold(magic.toByteArray()) { all, part -> all + part }

    /** Zabalení bez opakování: před každým bajtem jednička. */
    fun pack(data: ByteArray): ByteArray {
        val out = ByteArray((data.size * 9 + 7) / 8)
        var pos = 0
        fun bit(on: Boolean) {
            if (on) out[pos shr 3] = (out[pos shr 3].toInt() or (0x80 shr (pos and 7))).toByte()
            pos++
        }
        for (b in data) {
            bit(true)
            for (i in 7 downTo 0) bit((b.toInt() shr i) and 1 == 1)
        }
        return out
    }

    private const val ATTR = "Samples.TimelineSample.Attributes.suunto/sml."
    private fun row(id: Int, text: String) = chunk(0, le(id.toLong(), 2) + text.toByteArray() + bytes(0))

    /** Tabulka polí: jen to, co testy potřebují, ve stejné podobě, jak ji posílají hodinky. */
    val DESCRIPTORS = file(
        "SBEM0103",
        listOf(
            row(33, "<PTH>Samples+TimelineSample.TimeISO8601\n<FRM>local64"),
            row(34, "<FRM>dint16\n<DELTAREF>33"),
            row(61, "<PTH>${ATTR}Sample.Latitude\n<FRM>int32\n<MOD>PI*x/(10^7*180),y*10^7*180/PI"),
            row(62, "<PTH>${ATTR}Sample.Longitude\n<FRM>int32\n<MOD>PI*x/(10^7*180),y*10^7*180/PI"),
            row(69, "<FRM>dint8\n<DELTAREF>61"),
            row(70, "<FRM>dint8\n<DELTAREF>62"),
            row(80, "<PTH>${ATTR}Sample.HR\n<FRM>uint8,precision=3,nillable=0\n<MOD>x/60,y*60"),
            row(87, "<PTH>${ATTR}Sample.Altitude\n<FRM>uint16,nillable=65535\n<MOD>x/5-1000,(y+1000)*5"),
            row(92, "<PTH>${ATTR}Sample.Cadence\n<FRM>uint8,precision=3,nillable=255\n<MOD>x/60,y*60"),
            row(40, "<PTH>${ATTR}Sample.Events+Array.Pause.State\n<FRM>bool"),
            row(41, "<PTH>${ATTR}Sample.Events+Array.Altitude.AltitudeOffset\n<FRM>float32"),
            row(132, "<PTH>${ATTR}Header.Duration\n<FRM>uint32,precision=3\n<MOD>x/1000,y*1000"),
            row(133, "<PTH>${ATTR}Header.PauseDuration\n<FRM>uint32,precision=3\n<MOD>x/1000,y*1000"),
            row(136, "<PTH>${ATTR}Header.DateTime\n<FRM>local64"),
            row(137, "<PTH>${ATTR}Header.Distance\n<FRM>uint32,precision=1,nillable=4294967295"),
            row(138, "<PTH>${ATTR}Header.StepCount\n<FRM>uint32,nillable=0"),
            row(147, "<PTH>${ATTR}Header.Energy\n<FRM>float32,precision=1"),
            row(148, "<PTH>${ATTR}Header.ActivityType\n<FRM>int32"),
            row(204, "<PTH>${ATTR}Header.Device.Name\n<FRM>enum:0=Vymyšlené"),
            row(263, "<PTH>${ATTR}Windows+Window.Type\n<FRM>enum:0=Move,1=Activity,2=Lap"),
            row(264, "<PTH>${ATTR}Windows.Window.Duration\n<FRM>float32,nillable=-16000000"),
            row(265, "<PTH>${ATTR}Windows.Window.Distance\n<FRM>float32,nillable=-16000000"),
            row(266, "<PTH>${ATTR}Windows.Window.HR.Avg\n<FRM>float32,nillable=-16000000"),
            row(267, "<PTH>${ATTR}Windows.Window.HR.Max\n<FRM>float32,nillable=-16000000"),
            row(1, "<GRP>33,61,62"),
            row(2, "<GRP>34,69,70"),
            row(3, "<GRP>34,80,92,87"),
            row(4, "<GRP>34,40"),
            row(5, "<GRP>34,41"),
            row(6, "<GRP>136,132,133,137,138,147,148,204"),
            row(7, "<GRP>33,263,264,265,266,267"),
        ),
    )

    fun local64(utcMs: Long, offsetMin: Int): ByteArray = le(utcMs + offsetMin * 60_000L, 7) + bytes(offsetMin / 15)
    private fun degrees(value: Double) = le(Math.round(value * 1e7), 4)

    fun position(utcMs: Long, offsetMin: Int, lat: Double, lon: Double) = chunk(1, local64(utcMs, offsetMin) + degrees(lat) + degrees(lon))
    fun moved(byMs: Int, lat: Int, lon: Int) = chunk(2, le(byMs.toLong(), 2) + bytes(lat, lon))
    fun sensors(byMs: Int, bpm: Int, cadence: Int, altitudeM: Int) =
        chunk(3, le(byMs.toLong(), 2) + bytes(bpm, cadence) + le((altitudeM + 1000) * 5L, 2))
    fun pause(byMs: Int, on: Boolean) = chunk(4, le(byMs.toLong(), 2) + bytes(if (on) 1 else 0))
    fun altitudeFix(byMs: Int, metres: Double) = chunk(5, le(byMs.toLong(), 2) + f(metres))

    fun summary(startMs: Long, offsetMin: Int, durationS: Int, pauseS: Int, distanceM: Int, steps: Int, kcal: Double, sport: Int, lapS: Int) = file(
        "SBEM0103",
        listOf(
            chunk(
                6,
                local64(startMs, offsetMin) + le(durationS * 1000L, 4) + le(pauseS * 1000L, 4) + le(distanceM.toLong(), 4) +
                    le(steps.toLong(), 4) + f(kcal * JOULES_PER_KCAL) + le(sport.toLong(), 4) + bytes(0),
            ),
            chunk(7, local64(startMs + durationS * 1000L, offsetMin) + bytes(0) + f(durationS.toDouble()) + f(distanceM.toDouble()) + f(2.5) + f(3.0)),
            chunk(7, local64(startMs + lapS * 1000L, offsetMin) + bytes(2) + f(lapS.toDouble()) + f(1000.0) + f(2.4) + f(-16_000_000.0)),
        ),
    )

    fun block(timeMs: Long, steps: Int, kcal: Double, bpm: Int?): ByteArray =
        f(kcal * JOULES_PER_KCAL) + le(steps.toLong(), 2) + bytes(0, 0) + le(timeMs, 8) + bytes(if (bpm == null) 0 else 1, bpm ?: 77) + ByteArray(22)

    /** Noc, jak ji píší novější hodinky: souhrn a za ním fáze. */
    fun night(startMs: Long, durationS: Int, hrv: Int, quality: Int, stages: List<Triple<Int, Long, Int>>): List<ByteArray> =
        listOf(
            chunk(14, le(startMs * 1000, 8)), chunk(13, "suunto-247-sleep-vymyslene".toByteArray()), chunk(2, le(startMs * 1000, 8)),
            chunk(3, f(durationS.toDouble())), chunk(5, bytes(quality)), chunk(6, f(3600.0)), chunk(7, f(0.8)), chunk(8, f(0.9)),
            chunk(9, f(10_800.0)), chunk(17, bytes(hrv)), chunk(20, bytes(0)), chunk(21, f(5400.0)), chunk(24, f(0.0)),
        ) + stages.flatMap { (kind, from, seconds) ->
            listOf(chunk(25, bytes(kind)), chunk(26, le(from * 1000, 8)), chunk(27, le(seconds.toLong(), 4)))
        }

    /** Úsek, jak ho píší starší hodinky: značka začátku, značka konce a souhrn bez fází. */
    fun segment(startMs: Long, minutes: Int): List<ByteArray> {
        fun entry(time: Long) = chunk(14, le(time * 1000, 8)) + chunk(13, "suunto-247-sleep-vymyslene".toByteArray())
        return listOf(
            entry(startMs), chunk(1, bytes(0)), entry(startMs + minutes * 60_000L - 400), chunk(1, bytes(1)), entry(startMs),
            chunk(2, le(startMs * 1000, 8)), chunk(3, f(minutes * 60.0)), chunk(4, f(0.0)), chunk(5, bytes(255)), chunk(6, f(900.0)), chunk(7, f(0.0)),
        )
    }
}

/** Hodinky Suunto v paměti: odpovídají na stejné dotazy a se stejnými zvláštnostmi, jaké popisují oba otevřené projekty. */
internal class FakeSuuntoWatch : SuuntoTransport {
    class Stored(val descriptors: ByteArray, val summary: ByteArray, val packed: ByteArray, val size: Long = (summary.size + packed.size).toLong())

    val workouts = LinkedHashMap<Long, Stored>()
    val blocks = ArrayList<ByteArray>()
    val resources = ArrayList<ByteArray>()
    /** `null`: hodinky cestu ke spánku neznají. */
    var sleep: ByteArray? = null
    var sleepFileExists = false
    var silentPaths = setOf<String>()
    val written = ArrayList<Pair<String, String>>()
    lateinit var deliver: (ByteArray) -> Unit

    val openHandles = LinkedHashMap<Int, String>()
    private val decoder = FrameDecoder()
    private var nextHandle = 1
    private var streaming = false

    override suspend fun write(data: ByteArray) = data.toList().chunked(SuuntoGatt.WRITE_SIZE).flatMap { decoder.feed(it.toByteArray()) }.forEach(::answer)

    private fun send(type: Int, id: Int, body: ByteArray) =
        Frame(type, id, body).encode().toList().chunked(SuuntoGatt.WRITE_SIZE).forEach { deliver(it.toByteArray()) }

    private fun handleOf(body: ByteArray) = u16(body, 1)

    @Suppress("ReturnCount") // jeden konec na druh dotazu
    private fun answer(frame: Frame) {
        fun reply(status: Int, rest: ByteArray = ByteArray(0)) = send(frame.type - 8, frame.requestId, frame.body.copyOf(6) + le(status.toLong(), 2) + rest)
        if (frame.type == FrameType.HANDSHAKE) {
            openHandles.clear() // nové spojení
            // Hodinky se hned ptají samy, a to číslem, které nesmí splést naše odpovědi.
            send(FrameType.GET, 0x0100, bytes(1, 0x80, 0, 1, 0x2F))
            return send(FrameType.HANDSHAKE_ACK, 0, bytes(1, 2, 3))
        }
        if (frame.type == FrameType.GET) return open(frame)
        val path = openHandles[handleOf(frame.body)] ?: return reply(404)
        if (path in silentPaths) return
        val params = frame.body.copyOfRange(6, frame.body.size)
        when (frame.type) {
            FrameType.RELEASE -> { openHandles -= handleOf(frame.body); reply(200) }
            FrameType.STREAM_START -> { streaming = true; reply(200); stream(path) }
            FrameType.STREAM_STOP -> { streaming = false; reply(200) }
            FrameType.PUT -> { written += path to text(params, 1); sleepFileExists = false; reply(200) }
            else -> fetch(path, params, ::reply)
        }
    }

    private fun open(frame: Frame) {
        val path = String(frame.body, 4, frame.body.size - 4)
        val id = Regex("/Logbook/byId/(\\d+)/.*").matchEntire(path)?.groupValues?.get(1)?.toLong()
        val known = when {
            path == "/Daily/Sleep/Timeline/Data" -> sleep != null
            path.startsWith("/Dev/FileSystem/") -> u8(frame.body, 0) == 3
            id != null -> id in workouts && openHandles.values.count { it.startsWith("/Logbook/byId") } < 3
            else -> true
        }
        val handle = nextHandle
        if (known) openHandles[nextHandle++] = path
        send(0x02, frame.requestId, bytes(0xF1) + le(handle.toLong(), 2) + bytes(1, 0x80, 0) + le(if (known) 200 else 404, 2))
    }

    private fun text(params: ByteArray, at: Int) = String(params, at + 2, params.size - at - 2).substringBefore('\u0000')

    @Suppress("CyclomaticComplexMethod") // jedna větev na cestu v hodinkách
    private fun fetch(path: String, params: ByteArray, reply: (Int, ByteArray) -> Unit) {
        when {
            path == "/Logbook/Entries" -> {
                val after = if (u8(params, 0) == 0) 0L else u32(params, 3)
                val rest = workouts.entries.filter { it.key > after }
                val page = rest.take(2)
                val header = ByteArray(18).also { it[6] = page.size.toByte() }
                reply(if (rest.size > page.size) 100 else 200, header + page.fold(ByteArray(0)) { all, (id, w) ->
                    all + le(id, 4) + le(id + 9, 4) + ByteArray(8) + le(w.size, 4) + ByteArray(4)
                })
            }
            path.endsWith("/Descriptors") || path.endsWith("/Summary") -> {
                val workout = workouts.getValue(path.split('/')[3].toLong())
                val whole = if (path.endsWith("/Summary")) workout.summary else workout.descriptors
                val (piece, more) = piece(whole, u32(params, 3).toInt())
                reply(if (more) 100 else 200, ByteArray(3) + le(piece.size.toLong(), 2) + ByteArray(6) + piece)
            }
            path == "/Activity/TrendData" -> series(blocks, 26, 202, { u64(it, 8) }, u64(params, 3), reply)
            path == "/Activity/Moments/Sync/Data" -> series(resources, 19, 100, { u32(it, 0) }, u64(params, 3), reply)
            path == "/Daily/Sleep/Timeline/Data" -> { sleepFileExists = true; reply(201, ByteArray(0)) }
            path == "/Dev/FileSystem/Stream" && sleepFileExists && text(params, 1) == "mdsSlp.sbm" -> {
                val (piece, more) = piece(sleep!!, u32(params, params.size - 4).toInt())
                reply(if (more) 100 else 200, bytes(0x0D, 0, 2) + ByteArray(6) + le(piece.size.toLong(), 2) + piece)
            }
            else -> reply(404, ByteArray(0))
        }
    }

    private fun piece(whole: ByteArray, from: Int): Pair<ByteArray, Boolean> {
        val to = minOf(whole.size, from + 200)
        return whole.copyOfRange(from, to) to (to < whole.size)
    }

    /** Deset záznamů na odpověď, začíná i kusem před žádaným časem a končí místem se starými daty. */
    private fun series(all: List<ByteArray>, header: Int, more: Int, time: (ByteArray) -> Long, since: Long, reply: (Int, ByteArray) -> Unit) {
        val from = (all.indexOfFirst { time(it) > since } - 1).coerceAtLeast(0)
        val page = if (all.isEmpty() || time(all.last()) <= since) emptyList() else all.drop(from).take(10)
        val stale = if (page.isEmpty()) ByteArray(0) else all.first()
        reply(if (from + page.size < all.size && page.isNotEmpty()) more else 200, page.fold(ByteArray(header - 8)) { a, b -> a + b } + stale)
    }

    private fun stream(path: String) {
        val data = workouts.getValue(path.split('/')[3].toLong()).packed
        var at = 0
        while (streaming && at < data.size) {
            val piece = data.copyOfRange(at, minOf(at + 120, data.size))
            val out = ByteArrayOutputStream()
            out.write(ByteArray(10))
            out.write(le(at.toLong(), 4) + le(piece.size.toLong(), 2) + ByteArray(6) + piece)
            send(FrameType.BULK, 0, out.toByteArray())
            at += piece.size
        }
    }
}
