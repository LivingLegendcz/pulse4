@file:Suppress("MagicNumber") // převody jednotek

package app.pulse4.suunto.ble

import app.pulse4.brand.BrandActivity
import app.pulse4.brand.BrandDay
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandNight
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandProgress
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSample
import app.pulse4.brand.BrandWatchData
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.PLog
import app.pulse4.domain.TimeRules
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HcSleepStage
import app.pulse4.withings.HcStage
import java.time.LocalDate
import java.time.ZoneId

/** Jedno čtení hodinek Suunto pro společnou část aplikace: od kterého dne číst, co vynechat a jak data předat. */
class SuuntoBrandRead(private val how: BrandRead, private val now: () -> Long = System::currentTimeMillis) : SuuntoSink {
    private val zone = ZoneId.of(how.zone)
    private val workouts = Attempts(how.memory, "workouts")
    private val days = Attempts(how.memory, "days")
    private var any = false

    /** [listen] dostane místo, kam patří každé oznámení z hodinek. */
    suspend fun read(transport: SuuntoTransport, listen: ((ByteArray) -> Unit) -> Unit) {
        val fromDay = days.keys().minOrNull()?.let { minOf(LocalDate.ofEpochDay(it), how.fromDay) } ?: how.fromDay
        val reader = SuuntoReader(transport, SourceBrand.SUUNTO.provider, zone, now)
        listen(reader::onNotify)
        val report = try {
            reader.read(
                fromDay.atStartOfDay(zone).toInstant().toEpochMilli(), this,
                maxWorkouts = if (how.interactive) Int.MAX_VALUE else BACKGROUND_WORKOUTS,
            ) { id -> how.known(id.toString()) || !how.interactive && workouts.count(id) >= MAX_ATTEMPTS }
        } catch (e: SuuntoException) {
            throw BrandException(problem(e), "Suunto: ${e.message}", e)
        }
        report.problems.forEach { PLog.w(TAG) { it } }
        // Co se z denních dat nepovedlo, zkusí příští čtení od téhož dne. Jen párkrát: některé modely část dat nemají vůbec.
        val tried = days.count(fromDay.toEpochDay())
        days.clear()
        if (!report.dailyComplete && tried + 1 < MAX_ATTEMPTS) days.set(fromDay.toEpochDay(), tried + 1)
        PLog.i(TAG) { "stored workouts=${report.storedWorkouts}" }
    }

    /** Spárované hodinky, které mlčí hned od začátku, pomůže jen znovu spárovat. */
    private fun problem(e: SuuntoException) = when {
        e !is SuuntoSilentException -> BrandProblem.FAILED
        any || !how.interactive -> BrandProblem.NOT_FOUND
        else -> BrandProblem.SIGN_IN
    }

    private suspend fun store(data: BrandWatchData) {
        any = true
        how.store(data)
    }

    override suspend fun blocks(blocks: List<SuuntoBlock>) {
        val byDay = blocks.groupBy { TimeRules.localDate(it.timeMs, how.zone) }.toMutableMap()
        // Hodinky pamatují asi týden a nejstarší den bývá uříznutý; jeho součet by přepsal dřívější úplný.
        val oldest = byDay.keys.min()
        val starts = oldest.atStartOfDay(zone).toInstant().toEpochMilli()
        if (oldest < how.today.minusDays(MEMORY_DAYS) && blocks.minOf { it.timeMs } > starts + BLOCK_MS) byDay -= oldest
        store(
            BrandWatchData(
                days = byDay.map { (date, all) -> BrandDay(date, steps = all.sumOf { it.steps }, activeKcal = all.sumOf { it.activeKcal }) },
                heartRate = blocks.mapNotNull { b -> b.heartRate?.let { BrandSample(b.timeMs, it.toDouble()) } },
            ),
        )
    }

    override suspend fun resources(resources: List<SuuntoResources>) =
        store(BrandWatchData(energy = resources.map { BrandSample(it.timeMs, it.percent.toDouble()) }))

    override suspend fun sleep(sleep: List<SuuntoSleep>) {
        // HRV a hodnocení dávají hodinky k úseku; za noc platí nejdelší z nich.
        val nights = sleep.filterNot { it.nap }.groupBy { TimeRules.localDate(it.endMs, how.zone) }.map { (date, all) ->
            val main = all.maxBy { it.asleepS }
            BrandNight(date, hrvMs = main.hrvMs?.toDouble(), sleepScore = main.qualityPercent?.toDouble())
        }
        store(
            BrandWatchData(
                sleep = sleep.map { s -> HcSleep("", s.startMs, s.endMs, null, s.stages.map { HcSleepStage(STAGES.getValue(it.stage), it.startMs, it.endMs) }) },
                nights = nights.filter { it.hrvMs != null || it.sleepScore != null },
            ),
        )
    }

    override fun starting(id: Long, index: Int, count: Int) {
        workouts.set(id, workouts.count(id) + 1)
        how.progress(BrandProgress(index, count))
    }

    override suspend fun workout(workout: SuuntoWorkout) {
        store(BrandWatchData(activities = listOf(BrandActivity(workout.activity, workout.track))))
        workouts.set(workout.activity.externalId!!.toLong(), 0)
    }

    /** Kolikrát se něco zkoušelo. Zapisuje se předem, aby se poznal i trénink, při kterém hodinky spojení pokaždé shodí. */
    private class Attempts(private val memory: BrandMemory, private val name: String) {
        private val counts: MutableMap<Long, Int> = memory.get(name)?.decodeToString().orEmpty().lines().mapNotNull { line ->
            val (key, count) = line.split(' ').takeIf { it.size == 2 } ?: return@mapNotNull null
            (key.toLongOrNull() ?: return@mapNotNull null) to (count.toIntOrNull() ?: return@mapNotNull null)
        }.toMap(LinkedHashMap())

        fun keys(): Set<Long> = counts.keys
        fun count(key: Long): Int = counts[key] ?: 0

        fun set(key: Long, count: Int) {
            if (count == 0) counts -= key else counts[key] = count
            save()
        }

        fun clear() {
            if (counts.isEmpty()) return
            counts.clear()
            save()
        }

        private fun save() =
            memory.put(name, counts.takeIf { it.isNotEmpty() }?.entries?.joinToString("\n") { "${it.key} ${it.value}" }?.encodeToByteArray())
    }

    private companion object {
        const val TAG = "Suunto"
        const val MAX_ATTEMPTS = 3

        /** Trénink trvá i minuty; na pozadí jich stačí pár naráz, zbytek dojde příště. */
        const val BACKGROUND_WORKOUTS = 5
        const val MEMORY_DAYS = 5L
        const val BLOCK_MS = 600_000L
        val STAGES = mapOf(
            SuuntoStage.AWAKE to HcStage.AWAKE, SuuntoStage.REM to HcStage.REM, SuuntoStage.LIGHT to HcStage.LIGHT, SuuntoStage.DEEP to HcStage.DEEP,
        )
    }
}
