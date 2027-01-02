package app.pulse4.coros

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Jedno čtení účtu. Každá část je samostatná: co se nepodaří, doplní příští čtení. Volá se z vlákna pro síť. */
@Suppress("TooManyFunctions") // jedna malá funkce na krok čtení
class CorosReader(private val client: CorosClient, private val now: () -> Long = System::currentTimeMillis) {
    private val trace = ArrayList<String>()
    private var partial = false
    private var outage: IOException? = null

    /** [known] jsou čísla aktivit, které už aplikace má nebo je uživatel smazal. */
    suspend fun read(progress: CorosProgress, known: Set<String>, zone: ZoneId): CorosReading {
        trace.clear()
        partial = false
        outage = null
        val today = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        val last = progress.lastDay?.let(LocalDate::parse)?.coerceAtMost(today)
        // Den zpět navíc: poslední uložený den nebyl úplný a pásmo účtu se může lišit od telefonu.
        val from = (last?.minusDays(1) ?: today.minusDays(FIRST_DAYS)).coerceAtLeast(today.minusDays(FIRST_DAYS))
        val seriesFrom = from.coerceAtLeast(today.minusDays(FIRST_SERIES_DAYS))

        val device = progress.device ?: part(CorosTool.DEVICES, null) { ask(it)?.let(CorosText::device) }
        val days = part(CorosTool.DAYS, emptyList()) { tool -> gather(tool, from, today, WEEK, CorosText::days) { put("metrics", "all") } }
        // Souhrn „all“ v dokumentaci tep neuvádí vždy, proto se klidový tep případně dočte zvlášť.
        val resting = if (days.isNotEmpty() && days.none { it.restingHeartRate != null }) {
            part(CorosTool.DAYS, emptyList()) { tool -> gather(tool, from, today, WEEK, CorosText::days) { put("metrics", "heartRate") } }
        } else {
            emptyList()
        }
        val checks = part(CorosTool.CHECKS, "") { tool -> ask(tool) { range(from, today) }.orEmpty() }
        val data = CorosData(
            device = device,
            days = withResting(days, resting),
            sleeps = part(CorosTool.SLEEP_STAGES, emptyList()) { paged(it, from, today, CorosText::sleeps) },
            sleepScores = part(CorosTool.SLEEP, emptyList()) { tool -> gather(tool, from, today, WEEK, { CorosText.sleepScores(it).toList() }) }.toMap(),
            sleepHrv = part(CorosTool.SLEEP_HRV, emptyList()) { tool -> gather(tool, from, today, WEEK, { CorosText.sleepHrv(it).toList() }) }.toMap(),
            heartRate = part(CorosTool.HEART_RATE, emptyList()) { paged(it, seriesFrom, today, CorosText::heartRate) },
            stress = part(CorosTool.STRESS, emptyList()) { tool -> gather(tool, seriesFrom, today, WEEK, CorosText::stress) },
            spo2 = CorosText.checkList(checks, "SpO2", SPO2),
            respiration = CorosText.checkList(checks, "Respiration Rate", RESPIRATION),
        )
        val listedFrom = if (last == null) today.minusDays(FIRST_ACTIVITY_DAYS) else from.coerceAtMost(today.minusDays(WEEK))
        val listed = part(CorosTool.ACTIVITIES, emptyList()) { records(it, listedFrom, today) }
        val settled = progress.done + known
        val waiting = (progress.waiting + listed).distinctBy { it.label }.filter { it.label !in settled }.sortedByDescending { it.startMs }
        val (activities, after) = files(progress.copy(waiting = waiting, device = device))
        val read = data.copy(activities = activities)
        outage?.let { if (read.copy(device = null) == CorosData()) throw it }
        // Po výpadku se dny příště čtou znovu od stejného místa.
        val newest = data.days.filter { it.steps != null && outage == null }.maxOfOrNull { it.date }
        return CorosReading(read, after.copy(lastDay = listOfNotNull(newest, last).maxOrNull()?.toString()), trace.toList(), partial)
    }

    private fun withResting(days: List<CorosDay>, more: List<CorosDay>): List<CorosDay> {
        val resting = more.associate { it.date to it.restingHeartRate }
        return days.map { it.copy(restingHeartRate = it.restingHeartRate ?: resting[it.date]) }
    }

    /** Po výpadku se na další části server už neptá; co se do té doby přečetlo, platí. */
    private suspend fun <T> part(tool: CorosTool, empty: T, read: suspend (CorosTool) -> T): T {
        coroutineContext.ensureActive()
        if (outage != null) return empty
        return try {
            read(tool).also { trace += "${tool.id}=${(it as? Collection<*>)?.size ?: "ok"}" }
        } catch (e: CorosSignedOutException) {
            throw e
        } catch (e: IOException) {
            if (e is CorosBusyException || e !is CorosException) outage = e
            partial = true
            trace += "${tool.id} ${e.javaClass.simpleName}"
            empty
        }
    }

    private fun ask(tool: CorosTool, arguments: JsonObjectBuilder.() -> Unit = {}): String? =
        client.call(tool, buildJsonObject(arguments)).takeUnless { it.isBlank() }

    private fun JsonObjectBuilder.range(from: LocalDate, to: LocalDate) {
        put("startDate", DAY.format(from))
        put("endDate", DAY.format(to))
    }

    private fun <T> checked(tool: CorosTool, text: String, rows: List<T>): List<T> {
        if (rows.isEmpty() && !CorosText.saysNothing(text)) {
            partial = true
            trace += "${tool.id} unread(${CorosText.shape(text)})"
        }
        return rows
    }

    /** Dotaz po úsecích nejvýš [step] dnů. */
    private suspend fun <T> gather(
        tool: CorosTool, from: LocalDate, to: LocalDate, step: Long, parse: (String) -> List<T>, more: JsonObjectBuilder.() -> Unit = {},
    ): List<T> {
        val out = ArrayList<T>()
        var start = from
        while (start <= to) {
            coroutineContext.ensureActive()
            val end = minOf(start.plusDays(step - 1), to)
            val text = ask(tool) { range(start, end); more() }.orEmpty()
            out += checked(tool, text, parse(text))
            start = end.plusDays(1)
        }
        return out
    }

    private suspend fun <T> paged(tool: CorosTool, from: LocalDate, to: LocalDate, parse: (String) -> List<T>): List<T> {
        val out = ArrayList<T>()
        val seen = HashSet<String>()
        var cursor: String? = null
        do {
            coroutineContext.ensureActive()
            val at = cursor
            val text = ask(tool) { if (at == null) range(from, to) else put("cursor", at) }.orEmpty()
            out += checked(tool, text, parse(text))
            cursor = CorosText.nextCursor(text)
        } while (cursor != null && seen.add(cursor) && seen.size <= MAX_PAGES)
        return out
    }

    /** Seznam aktivit. Coros neříká, že vrátil jen část, proto se plná odpověď rozdělí na kratší období. */
    private suspend fun records(tool: CorosTool, from: LocalDate, to: LocalDate): List<CorosRecord> {
        coroutineContext.ensureActive()
        val text = ask(tool) { range(from, to); put("limit", LIST_LIMIT) }.orEmpty()
        if (CorosText.recordCount(text) >= LIST_LIMIT && from < to) {
            val middle = from.plusDays((to.toEpochDay() - from.toEpochDay()) / 2)
            return records(tool, from, middle) + records(tool, middle.plusDays(1), to)
        }
        return checked(tool, text, CorosText.records(text))
    }

    private suspend fun files(start: CorosProgress): Pair<List<CorosActivity>, CorosProgress> {
        val recent = start.downloadsMs.filter { now() - it in 0 until QUOTA_WINDOW_MS }.toMutableList()
        val out = ArrayList<CorosActivity>()
        val later = ArrayList<CorosRecord>()
        var stopped = outage != null
        for (record in start.waiting) {
            coroutineContext.ensureActive()
            if (stopped || out.size >= FILES_PER_READ || recent.size >= FILES_PER_DAY) {
                later += record
                continue
            }
            try {
                recent += now()
                out += file(record)
            } catch (e: CorosRefusedException) {
                trace += "file ${CorosTool.ACTIVITY_FILES.id} refused"
                stopped = LIMIT.containsMatchIn(e.message.orEmpty())
                retry(record, counted = !stopped)?.let(later::add) ?: out.add(CorosActivity(record, null))
            } catch (e: CorosFormatException) {
                trace += "file ${e.javaClass.simpleName}"
                retry(record, counted = true)?.let(later::add) ?: out.add(CorosActivity(record, null))
            } catch (e: CorosSignedOutException) {
                throw e
            } catch (e: IOException) {
                trace += "file ${e.javaClass.simpleName}"
                outage = e
                stopped = true
                later += record
            }
        }
        if (stopped) partial = true
        trace += "files=${out.size},waiting=${later.size}"
        val done = (start.done + out.map { it.record.label }).toList().takeLast(KEPT_LABELS).toSet()
        return out to start.copy(waiting = later, done = done, downloadsMs = recent)
    }

    private fun file(record: CorosRecord): CorosActivity {
        val text = client.call(CorosTool.ACTIVITY_FILES, buildJsonObject { put("labelId", record.label); put("sportType", record.sportType) })
        val url = CorosText.fileUrl(text)
        if (url == null && NO_FILE.containsMatchIn(text)) return CorosActivity(record, null)
        return CorosActivity(record, client.download(url ?: throw CorosFormatException("no file address")))
    }

    /** `null` = soubor už se nezkouší a aktivita se uloží ze souhrnu. Vyčerpaný denní počet se za pokus nepočítá. */
    private fun retry(record: CorosRecord, counted: Boolean): CorosRecord? =
        if (counted) record.copy(attempts = record.attempts + 1).takeIf { it.attempts < MAX_ATTEMPTS } else record

    companion object {
        /** Nejkratší odstup čtení, o který Coros žádá. */
        const val MIN_INTERVAL_MS = 3_600_000L
        private const val WEEK = 7L
        private const val FIRST_DAYS = 29L
        private const val FIRST_SERIES_DAYS = 13L
        private const val FIRST_ACTIVITY_DAYS = 89L
        private const val LIST_LIMIT = 50
        private const val MAX_PAGES = 40
        private const val QUOTA_WINDOW_MS = 24 * 3_600_000L

        /** Coros dovolí 50 souborů za den; pár jich zůstane pro ostatní propojené aplikace. */
        private const val FILES_PER_DAY = 40
        private const val FILES_PER_READ = 20
        private const val MAX_ATTEMPTS = 3
        private const val KEPT_LABELS = 2_000
        private val DAY: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE
        private val SPO2 = 50.0..100.0
        private val RESPIRATION = 4.0..60.0
        private val LIMIT = Regex("""(?i)\b(?:limit|quota|too many)\b""")
        private val NO_FILE = Regex("(?i)did not return a FIT file|no FIT file")
    }
}
