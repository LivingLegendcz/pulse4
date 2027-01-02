package app.pulse4.coros

import app.pulse4.brand.BrandActivity
import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandDay
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandLink
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandNight
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandProgress
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSample
import app.pulse4.brand.BrandSource
import app.pulse4.brand.BrandWatchData
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.Activity
import app.pulse4.domain.Sport
import app.pulse4.training.Workout
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HcSleepStage
import app.pulse4.withings.HcStage
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

/**
 * Účet Coros jako jeden ze zdrojů. [open] otevře přihlášení v prohlížeči, [page] je stránka, kterou v něm uživatel uvidí
 * po přihlášení, a [log] dostává jen názvy volání a počty.
 */
class CorosDriver(
    private val http: CorosHttp,
    private val open: suspend (url: String) -> Unit,
    private val page: () -> String,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) : BrandDriver {
    override val brand = SourceBrand.COROS
    override val link = BrandLink.ACCOUNT
    override val firstDays = FIRST_DAYS
    override val spacingMs = CorosReader.MIN_INTERVAL_MS
    private val auth = CorosAuth(http, now)
    private var current: Pair<BrandMemory, CorosClient>? = null

    /** Obnovovací klíč platí jen jednou, proto čtení i odeslání tréninku sdílejí jediné spojení. */
    @Synchronized
    private fun client(memory: BrandMemory): CorosClient =
        current?.takeIf { it.first === memory }?.second ?: CorosClient(http, MemorySession(memory), auth, now).also { current = memory to it }

    override suspend fun connect(how: BrandConnect): BrandSource? = network {
        CorosCallback().use { callback ->
            val login = auth.start(callback.redirectUri)
            open(login.authorizeUrl)
            val answer = withTimeoutOrNull(SIGN_IN_MS) { callback.await(login, page()) } ?: return@network null
            val session = try {
                auth.finish(login, answer)
            } catch (_: CorosDeniedException) {
                return@network null
            }
            val before = how.memory.read(SESSION, CorosSession.serializer())
            if (before?.account != session.account) how.memory.put(PROGRESS, null)
            synchronized(this@CorosDriver) { current = null }
            how.memory.write(SESSION, CorosSession.serializer(), session)
            BrandSource(listOfNotNull("coros", session.account).joinToString("-"), device(how.memory) ?: brand.title)
        }
    }

    private fun device(memory: BrandMemory): String? = try {
        CorosText.device(client(memory).call(CorosTool.DEVICES))?.let { if (it.startsWith(brand.title, ignoreCase = true)) it else "${brand.title} $it" }
    } catch (_: IOException) {
        null // název je jen pro zobrazení, čtení případnou chybu ohlásí samo
    }

    override suspend fun read(source: BrandSource, how: BrandRead) = network {
        val sink = object : CorosSink {
            override fun known(label: String) = how.known(label)
            override suspend fun store(data: CorosData) = how.store(data.toBrand())
            override suspend fun store(activity: CorosActivity) = how.store(BrandWatchData(activities = listOf(activity.toBrand(how.zone))))
            override fun save(progress: CorosProgress) = how.memory.write(PROGRESS, CorosProgress.serializer(), progress)
            override fun files(done: Int, total: Int) = how.progress(BrandProgress(done, total))
        }
        val progress = how.memory.read(PROGRESS, CorosProgress.serializer()) ?: CorosProgress()
        val reading = CorosReader(client(how.memory), now).read(progress, ZoneId.of(how.zone), sink)
        reading.trace.forEach(log)
        reading.outage?.let { throw it }
        if (reading.empty && reading.partial) throw CorosFormatException("nothing readable")
    }

    override suspend fun disconnect(source: BrandSource, memory: BrandMemory) = network {
        memory.read(SESSION, CorosSession.serializer())?.let(auth::revoke) ?: Unit
    }

    /** Přidá trénink do kalendáře Coros; nejdřív ověřte [CorosWorkouts.issues]. */
    suspend fun send(memory: BrandMemory, workout: Workout, date: LocalDate): CorosSent = network { CorosWorkouts.send(client(memory), workout, date) }

    @Suppress("SwallowedException")
    private suspend fun <T> network(work: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            work()
        } catch (e: CorosSignedOutException) {
            throw BrandException(BrandProblem.SIGN_IN, e.message.orEmpty(), e)
        } catch (e: IOException) {
            // Text odmítnutí píše server, do diagnostiky jde jen druh chyby.
            throw BrandException(BrandProblem.FAILED, e.javaClass.simpleName)
        }
    }

    companion object {
        private const val FIRST_DAYS = 30
        private const val SIGN_IN_MS = 10 * 60_000L
        internal const val SESSION = "session"
        internal const val PROGRESS = "progress"

        private class MemorySession(private val memory: BrandMemory) : CorosSessionStore {
            override fun load() = memory.read(SESSION, CorosSession.serializer())
            override fun save(session: CorosSession) = memory.write(SESSION, CorosSession.serializer(), session)
        }

        internal fun <T> BrandMemory.read(name: String, type: KSerializer<T>): T? = try {
            get(name)?.let { CorosWire.json.decodeFromString(type, it.decodeToString()) }
        } catch (_: SerializationException) {
            null
        }

        internal fun <T> BrandMemory.write(name: String, type: KSerializer<T>, value: T) = put(name, CorosWire.json.encodeToString(type, value).toByteArray())

        private fun List<CorosSample>.samples() = map { BrandSample(it.timeMs, it.value) }

        internal fun CorosData.toBrand(): BrandWatchData {
            val nights = sleeps.filterNot { it.nap }.groupBy { it.wakeDay }
            fun breath(date: LocalDate) = nights[date].orEmpty().flatMap { n -> respiration.filter { it.timeMs in n.startMs..n.endMs } }.map { it.value }.takeIf { it.isNotEmpty() }?.average()
            val resting = days.associate { it.date to it.restingHeartRate }
            val dates = days.filter { it.restingHeartRate != null }.map { it.date } + nights.keys + sleepScores.keys + sleepHrv.keys
            return BrandWatchData(
                days = days.map { BrandDay(it.date, steps = it.steps, activeKcal = it.activeKcal?.toDouble()) },
                sleep = sleeps.map { s -> HcSleep("", s.startMs, s.endMs, s.offsetSeconds, s.stages.map { HcSleepStage(HcStage.valueOf(it.stage.name), it.startMs, it.endMs) }) },
                nights = dates.distinct().map { BrandNight(it, resting[it]?.toDouble(), sleepHrv[it], breath(it), sleepScores[it]?.toDouble()) },
                heartRate = heartRate.samples(), spo2 = spo2.samples(), stress = stress.samples(),
            )
        }

        internal fun CorosActivity.toBrand(zone: String): BrandActivity = with(record) {
            BrandActivity(
                Activity(
                    id = label, provider = SourceBrand.COROS.provider, accountId = "", externalId = label, sport = sport(sportType), startUtcMs = startMs, zoneId = zone,
                    totalTimeS = (endMs - startMs) / MS_PER_S, movingTimeS = durationS?.toDouble(), distanceM = distanceM, avgHeartRate = avgHeartRate,
                    title = title.ifBlank { null }, caloriesKcal = calories?.toDouble(),
                ),
                fit = file,
            )
        }

        private const val MS_PER_S = 1000.0
        private val SPORTS = listOf(
            100..103 to Sport.RUNNING, 104..105 to Sport.HIKING, 200..299 to Sport.CYCLING, 300..301 to Sport.SWIMMING, 402..402 to Sport.STRENGTH, 900..900 to Sport.WALKING,
        )

        /** Kódy sportů Corosu; skoky, lyže, plachtění a další nemají v aplikaci vlastní druh. */
        internal fun sport(code: Int): Sport = SPORTS.firstOrNull { code in it.first }?.second ?: Sport.OTHER
    }
}
