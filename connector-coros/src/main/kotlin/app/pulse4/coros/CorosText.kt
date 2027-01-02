package app.pulse4.coros

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Coros odpovídá textem určeným pro čtení a jeho tvar smí změnit. Proto se bere jen to, co odpovídá známému tvaru;
 * čemu nerozumíme, to se neuloží a do diagnostiky jde jen [shape]. Tvary jsou podle živých odpovědí z prosince 2026,
 * zdroje jsou v docs/coros.md.
 */
@Suppress("TooManyFunctions") // jedna malá funkce na druh odpovědi
internal object CorosText {
    private const val MS = 1000L
    private const val MINUTES_PER_HOUR = 60
    private const val HOURS_PER_DAY = 24
    private const val DAY_MS = 24 * 3_600_000L
    private const val MINUTE_MS = 60_000L
    private const val LONGEST_MS = 7 * DAY_MS
    private val BPM = 25..250
    private val DAY_HEADING = Regex("""(?m)^[ \t]*(?:---[ \t]*)?(\d{4}-?\d{2}-?\d{2})[ \t]*:?[ \t]*(?:---)?[ \t]*$""")
    private val NOTHING = Regex("""(?i)\bno (?:data|[a-z ]*(?:records|samples|checks|results|activities|devices|workouts))|not available|not found|\(0 records\)""")
    private val LABEL = Regex("([A-Za-z][A-Za-z0-9 ]{0,30})[:=]")

    fun date(text: String): LocalDate? = try {
        LocalDate.parse(text.filter { it.isDigit() }, DateTimeFormatter.BASIC_ISO_DATE)
    } catch (_: DateTimeException) {
        null
    }

    /** Zda odpověď sama říká, že nic nemá. Jinak je prázdný výsledek nepřečtená odpověď. */
    fun saysNothing(text: String): Boolean = text.isBlank() || NOTHING.containsMatchIn(text)

    /** Jen názvy položek odpovědi bez hodnot, aby se dal nový tvar poznat z diagnostiky. */
    fun shape(text: String): String =
        text.lineSequence().filterNot { RECORD_START.containsMatchIn(it) || "location" in it.lowercase() }.flatMap { LABEL.findAll(it) }
            .map { it.groupValues[1].trim() }.distinct().take(SHAPE_LABELS).joinToString("/")

    private fun blocks(text: String, heading: Regex = DAY_HEADING): List<Pair<LocalDate, String>> {
        val starts = heading.findAll(text).toList()
        return starts.mapIndexedNotNull { i, m ->
            val end = starts.getOrNull(i + 1)?.range?.first ?: text.length
            date(m.groupValues[1])?.let { it to text.substring(m.range.last + 1, end) }
        }
    }

    private fun number(text: String, pattern: Regex): Double? = pattern.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

    private fun Double?.inRange(range: IntRange): Int? = this?.takeIf { it >= range.first && it <= range.last }?.let(Math::round)?.toInt()

    // ---------- dny ----------

    private val STEPS = Regex("""(?im)^\s*Steps:\s*([\d,]+)""")
    private val KCAL = Regex("""(?i)\bCalories:\s*([\d,]+)\s*kcal""")
    private val RESTING = Regex("""(?im)^\s*(?:Test RHR|Resting HR|Resting Heart Rate):\s*(\d+)\s*bpm""")
    private val STRESS = Regex("""(?im)^\s*(?:Average Stress:|Stress:\s*Avg)\s*(\d+)""")

    /** `queryDailyHealthData`. Řádek „Sleep HR“ je tep noci, ne dne, a nebere se. */
    fun days(text: String): List<CorosDay> = blocks(text).map { (date, block) ->
        CorosDay(
            date, number(block, STEPS).inRange(0..MAX_STEPS), number(block, KCAL).inRange(1..MAX_KCAL),
            number(block, RESTING).inRange(BPM), number(block, STRESS).inRange(1..PERCENT),
        )
    }.filter { it != CorosDay(it.date) }

    private val SCORE = Regex("""(?i)\bSleep Score:\s*(\d+)""")
    private val HRV = Regex("""(?i)\bHRV Avg:\s*(\d+(?:\.\d+)?)\s*ms""")

    fun sleepScores(text: String): Map<LocalDate, Int> = blocks(text).mapNotNull { (d, b) -> number(b, SCORE).inRange(1..PERCENT)?.let { d to it } }.toMap()

    /** `querySleepHrv`: souhrny nocí. Průběh pod nimi má stejné nadpisy dnů, ale žádný průměr. */
    fun sleepHrv(text: String): Map<LocalDate, Double> =
        blocks(text).mapNotNull { (d, b) -> number(b, HRV)?.takeIf { it in 1.0..MAX_HRV }?.let { d to it } }.toMap()

    // ---------- průběhy ----------

    private val HEART_HEADING = Regex("""(?im)^\s*Heart rate (\d{4}-\d{2}-\d{2}) \((?:UTC|GMT)([+-]\d{2}:?\d{2})?\).*$""")
    private val HEART_ROW = Regex("""(?m)^[ \t]*(\d{2}):00[ \t]+(\S.*)$""")
    private val HEART_VALUE = Regex("""(\d{2,3})(?:\.\d+)?(?:\+(\d{1,2}))?""")

    /**
     * `queryHeartRateTimeSeries`: řádek je hodina a má 60 minut; `-` je minuta bez tepu, `/` odděluje víc měření
     * v minutě a `+` udává jejich sekundu. Řádek s neznámým zápisem se celý vynechá, aby se hodnoty neposunuly.
     */
    fun heartRate(text: String): List<CorosSample> {
        val starts = HEART_HEADING.findAll(text).toList()
        return starts.flatMapIndexed { i, m ->
            val offset = offset(m.groupValues[2].ifEmpty { "+00:00" })
            val midnight = date(m.groupValues[1])?.atStartOfDay()
            val block = text.substring(m.range.last + 1, starts.getOrNull(i + 1)?.range?.first ?: text.length)
            if (offset == null || midnight == null) emptyList() else HEART_ROW.findAll(block).flatMap { hour(midnight, offset, it) }.toList()
        }
    }

    @Suppress("ReturnCount") // jediná neznámá hodnota znamená vynechat celý řádek
    private fun hour(midnight: LocalDateTime, offset: ZoneOffset, row: MatchResult): List<CorosSample> {
        val slots = row.groupValues[2].trim().split(Regex("""\s+"""))
        val hour = row.groupValues[1].toInt()
        if (slots.size > MINUTES_PER_HOUR || hour >= HOURS_PER_DAY) return emptyList()
        val at = midnight.plusHours(hour.toLong()).toInstant(offset).toEpochMilli()
        return slots.flatMapIndexed { minute, slot ->
            if (slot == "-") return@flatMapIndexed emptyList()
            slot.split('/').map { part ->
                val m = HEART_VALUE.matchEntire(part) ?: return emptyList()
                CorosSample(at + (minute * MINUTES_PER_HOUR + (m.groupValues[2].toIntOrNull() ?: 0)) * MS, m.groupValues[1].toDouble())
            }
        }.filter { it.value.toInt() in BPM }
    }

    private val STRESS_POINT = Regex("""timestamp=(\d{9,10}),\s*timezone=-?\d+,\s*stress=(\d+)""")

    fun stress(text: String): List<CorosSample> = STRESS_POINT.findAll(text).map { CorosSample(it.groupValues[1].toLong() * MS, it.groupValues[2].toDouble()) }
        .filter { it.value in 1.0..PERCENT.toDouble() }.distinctBy { it.timeMs }.toList()

    private val LIST_POINT = Regex("""(\d{9,10})\s*=\s*(\d+(?:\.\d+)?)""")

    /** Seznam jednoho údaje z `queryHealthCheckTimeSeries`, například `SpO2 List: [1793636665=97%, …]`. */
    fun checkList(text: String, label: String, valid: ClosedFloatingPointRange<Double>): List<CorosSample> =
        Regex("""(?im)^\s*${Regex.escape(label)} List\s*:\s*\[([^\]]*)\]""").findAll(text).flatMap { LIST_POINT.findAll(it.groupValues[1]) }
            .map { CorosSample(it.groupValues[1].toLong() * MS, it.groupValues[2].toDouble()) }.filter { it.value in valid }.distinctBy { it.timeMs }.toList()

    // ---------- spánek ----------

    private val WAKE_DAY = Regex("""(?m)^\s*Sleep stages, wake-up day (\d{4}-\d{2}-\d{2}).*$""")
    private const val CLOCK = """(\d{2}:\d{2}(?::\d{2})?)"""
    private val PERIOD = Regex("""^\s*(\S.*?)\s+(\d{4}-\d{2}-\d{2})\s+$CLOCK\s*[–-]\s*(\d{4}-\d{2}-\d{2})\s+$CLOCK\s*\((?:UTC|GMT)?([+-]\d{2}:?\d{2})\b.*$""")
    private val SPAN = Regex("""^\s+$CLOCK\s*[–-]\s*$CLOCK\s+([A-Za-z]+)\b.*$""")

    /** `querySleepStages`: úseky mají jen hodiny, přes půlnoc se proto posouvá den. */
    fun sleeps(text: String): List<CorosSleep> = blocks(text, WAKE_DAY).flatMap { (day, block) ->
        val out = ArrayList<CorosSleep>()
        var at: LocalDateTime? = null
        for (line in block.lineSequence()) {
            val period = PERIOD.find(line)
            val current = out.lastOrNull()
            val span = SPAN.find(line)
            if (period != null) {
                val sleep = period(day, period)
                at = sleep?.let { LocalDateTime.ofEpochSecond(it.startMs / MS, 0, ZoneOffset.ofTotalSeconds(it.offsetSeconds)) }
                sleep?.let(out::add)
            } else if (span != null && at != null && current != null) {
                val start = at.at(span.groupValues[1])
                val end = start.at(span.groupValues[2])
                at = end
                val zone = ZoneOffset.ofTotalSeconds(current.offsetSeconds)
                val stage = CorosStageSpan(stage(span.groupValues[3]), start.toInstant(zone).toEpochMilli(), end.toInstant(zone).toEpochMilli())
                if (stage.endMs > stage.startMs && stage.endMs <= current.endMs + MINUTE_MS) out[out.lastIndex] = current.copy(stages = current.stages + stage)
            }
        }
        out.filter { it.stages.isNotEmpty() }
    }

    /** Nejbližší okamžik s těmito hodinami, který není dřív než tento. */
    private fun LocalDateTime.at(clock: String): LocalDateTime = toLocalDate().atTime(LocalTime.parse(clock)).let { if (it < this) it.plusDays(1) else it }

    private fun period(day: LocalDate, m: MatchResult): CorosSleep? = try {
        val (name, startDay, start, endDay, end) = m.destructured
        val zone = offset(m.groupValues[6])
        if (zone == null) null else {
            val from = LocalDate.parse(startDay).atTime(LocalTime.parse(start)).toInstant(zone).toEpochMilli()
            val to = LocalDate.parse(endDay).atTime(LocalTime.parse(end)).toInstant(zone).toEpochMilli()
            CorosSleep(day, !name.equals("Main sleep", ignoreCase = true), from, to, zone.totalSeconds, emptyList()).takeIf { to - from in 1..DAY_MS }
        }
    } catch (_: DateTimeException) {
        null
    }

    private fun offset(text: String): ZoneOffset? = try {
        ZoneOffset.of(text)
    } catch (_: DateTimeException) {
        null
    }

    private fun stage(name: String): CorosStage = when (name.lowercase()) {
        "deep" -> CorosStage.DEEP
        "light" -> CorosStage.LIGHT
        "rem" -> CorosStage.REM
        "awake" -> CorosStage.AWAKE
        else -> CorosStage.OTHER
    }

    private val CURSOR = Regex("""(?m)^\s*Next cursor:\s*(\S+)\s*$""")

    fun nextCursor(text: String): String? = CURSOR.find(text)?.groupValues?.get(1)

    // ---------- aktivity ----------

    private val RECORD_START = Regex("""(?m)^\s*\d+\.\s+""")
    private val TITLE = Regex("""^(.+?)\s+[—-]\s+\d{4}-\d{2}-\d{2}\s*$""")
    private val RUNNING_NOW = Regex("(?i)in progress")
    private fun field(name: String) = Regex("""(?i)\b$name\s*[:=]\s*(\d+)""")
    private val LABEL_ID = field("labelId")
    private val SPORT = field("sportType")
    private val START = field("startTimestamp")
    private val END = field("endTimestamp")
    private val AVG_HR = field("Avg HR")
    private val DURATION = Regex("""(?i)\bDuration:\s*(?:(\d+):)?(\d{1,2}):(\d{2})""")
    private val KM = Regex("""(?i)\bDistance:\s*([\d,.]+)\s*km\b""")
    private val M = Regex("""(?i)\bDistance:\s*([\d,.]+)\s*m\b""")

    /** `querySportRecords`. Záznam bez jednoznačného čísla, sportu nebo času se nebere; probíhající aktivita počká. */
    @Suppress("ComplexCondition", "MagicNumber") // všechny údaje musí být jednoznačné; čísla jsou pořadí skupin výrazu
    fun records(text: String): List<CorosRecord> = text.split(RECORD_START).drop(1).mapNotNull { block ->
        fun one(pattern: Regex) = pattern.findAll(block).map { it.groupValues[1] }.distinct().singleOrNull()
        val start = one(START)?.toLongOrNull()?.times(MS)
        val end = one(END)?.toLongOrNull()?.times(MS)
        val label = one(LABEL_ID)
        val sport = one(SPORT)?.toIntOrNull()
        if (label == null || sport == null || start == null || end == null || end - start !in 1..LONGEST_MS || RUNNING_NOW.containsMatchIn(block)) return@mapNotNull null
        CorosRecord(
            label, sport, start, end, TITLE.find(block.lineSequence().first())?.groupValues?.get(1).orEmpty().take(MAX_TITLE),
            DURATION.find(block)?.let { m -> (m.groupValues[1].toIntOrNull() ?: 0) * HOUR_S + m.groupValues[2].toInt() * MINUTES_PER_HOUR + m.groupValues[3].toInt() },
            number(block, KM)?.times(MS) ?: number(block, M),
            number(block, AVG_HR).inRange(BPM), number(block, KCAL).inRange(1..MAX_KCAL),
        )
    }

    /** Počet záznamů v odpovědi, i těch nepřevzatých: podle něj se pozná, že odpověď narazila na strop. */
    fun recordCount(text: String): Int = RECORD_START.findAll(text).count()

    private val FILE = Regex("""https://[^\s"'<>\])]+\.fit\b[^\s"'<>\])]*""", RegexOption.IGNORE_CASE)

    fun fileUrl(text: String): String? = FILE.find(text)?.value?.takeIf(CorosWire::isOwn)

    private val DEVICE = Regex("""(?m)^\s*Model name:\s*(\S.*?)\s*$""", RegexOption.IGNORE_CASE)
    private val DEVICE_ITEM = Regex("""(?m)^\s*1\.\s+(\S.*?)\s*$""")

    fun device(text: String): String? = (DEVICE.find(text) ?: DEVICE_ITEM.find(text))?.groupValues?.get(1)?.take(MAX_TITLE)

    private const val HOUR_S = 3600
    private const val PERCENT = 100
    private const val MAX_STEPS = 200_000
    private const val MAX_KCAL = 30_000
    private const val MAX_HRV = 300.0
    private const val MAX_TITLE = 80
    private const val SHAPE_LABELS = 20
}
