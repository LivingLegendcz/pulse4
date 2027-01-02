package app.pulse4.android.brand.polar

import app.pulse4.brand.BrandActivity
import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandLink
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandProgress
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSource
import app.pulse4.brand.BrandWatchData
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarDeviceNotConnected
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.model.sleep.PolarSleepFetchResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Hodinky Polar přes Bluetooth. Co je ověřené a co ne, popisuje docs/polar-ble.md. */
internal class PolarDriver(private val polar: PolarLink) : BrandDriver {
    override val brand = SourceBrand.POLAR
    override val link = BrandLink.BLUETOOTH

    override suspend fun connect(how: BrandConnect): BrandSource? {
        val found = polar.nearby()
        if (found.isEmpty()) throw BrandException(BrandProblem.NOT_FOUND, "nothing nearby")
        return how.choose(found)
    }

    override suspend fun read(source: BrandSource, how: BrandRead) = polar.opened(source, how.interactive) { watch ->
        PLog.i(TAG) { "features: ${watch.features}" }
        if (watch.features.isEmpty()) throw BrandException(BrandProblem.UNSUPPORTED, "live data only")
        if (!watch.startSync()) throw BrandException(BrandProblem.BUSY, "sync refused")
        val parts = Parts(how.memory)
        try {
            readDays(watch, how, parts)
            readTrainings(watch, source, how, parts)
        } finally {
            withContext(NonCancellable) { withTimeoutOrNull(END_MS) { runCatchingCancellable { watch.endSync() } } }
        }
        parts.finish()
    }

    private suspend fun readDays(watch: PolarWatch, how: BrandRead, parts: Parts) {
        val (from, to) = how.fromDay to how.today
        suspend fun <T> list(feature: PolarFeature, part: String, read: suspend () -> List<T>): List<T> =
            if (feature in watch.features) parts.read(part, read).orEmpty() else emptyList()

        val summaries = list(PolarFeature.ACTIVITY, "summary") { watch.summaries(from, to) }
        val steps = list(PolarFeature.ACTIVITY, "steps") { watch.steps(from, to) }
        val nights = list(PolarFeature.SLEEP, "sleep") {
            watch.sleep(from, to).also { all -> all.firstNotNullOfOrNull { it as? PolarSleepFetchResult.Failure }?.let { throw it.cause } }
        }.filterIsInstance<PolarSleepFetchResult.Available>().map { it.result }
        val recharge = list(PolarFeature.ACTIVITY, "recharge") { watch.recharge(from, to) }
        val spo2 = list(PolarFeature.SPO2, "spo2") { watch.spo2(from, to) }
        how.store(
            BrandWatchData(
                days = PolarMapper.days(summaries, steps),
                sleep = nights.mapNotNull(PolarMapper::sleep),
                nights = recharge.mapNotNull(PolarMapper::night),
                spo2 = spo2.mapNotNull { PolarMapper.spo2(it, how.zone) },
                temperature = nights.mapNotNull(PolarMapper::temperature),
                batteryPercent = watch.batteryPercent,
            ),
        )
        for (day in generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }) {
            val samples = list(PolarFeature.ACTIVITY, "heart-rate") { watch.heartRate(day) }.flatMap { PolarMapper.heartRate(it, how.zone) }
            if (samples.isNotEmpty()) how.store(BrandWatchData(heartRate = samples))
        }
    }

    private suspend fun readTrainings(watch: PolarWatch, source: BrandSource, how: BrandRead, parts: Parts) {
        if (PolarFeature.TRAINING !in watch.features) return
        val fresh = parts.read("trainings") { watch.trainings(how.fromDay, how.today) }.orEmpty()
            .mapNotNull { r -> PolarTrainings.externalId(r.path)?.let { it to r } }
            .filterNot { (id, _) -> how.known(id) || parts.givenUp(id) }.sortedByDescending { it.first }
        fresh.forEachIndexed { i, (id, reference) ->
            how.progress(BrandProgress(i + 1, fresh.size))
            val item: BrandActivity? = parts.read(id) { PolarTrainings.activity(id, watch.training(reference), source.id, how.zone) ?: error("no summary") }
            if (item != null) how.store(BrandWatchData(activities = listOf(item)))
        }
    }

    /**
     * Jeden údaj, který hodinky nevydají, nesmí zastavit ostatní. Zkusí se znovu při dalším čtení a po několika
     * neúspěších po sobě se přestane počítat za chybu: tenhle model ho nejspíš nemá.
     */
    private class Parts(private val memory: BrandMemory) {
        private val before = memory.get(MEMORY)?.decodeToString().orEmpty().lines().mapNotNull { l -> l.split('=').takeIf { it.size == 2 }?.let { it[0] to (it[1].toIntOrNull() ?: 0) } }.toMap()
        private val failed = LinkedHashSet<String>()
        private val done = HashSet<String>()

        fun givenUp(part: String) = (before[part] ?: 0) >= ATTEMPTS

        suspend fun <T> read(part: String, block: suspend () -> T): T? = runCatchingCancellable { block() }.onSuccess { done += part }.getOrElse { e ->
            if (e is PolarDeviceDisconnected || e is PolarDeviceNotConnected) throw e
            PLog.w(TAG, e) { "$part not read" }
            if (e !is PolarOperationNotSupported) failed += part
            null
        }

        fun finish() {
            val counts = (before - done).mapValues { (part, n) -> if (part in failed) n + 1 else n } + (failed - before.keys).associateWith { 1 }
            memory.put(MEMORY, counts.entries.toList().takeLast(KEPT).joinToString("\n") { "${it.key}=${it.value}" }.ifEmpty { null }?.encodeToByteArray())
            val open = failed.filter { (counts[it] ?: 0) < ATTEMPTS }
            if (open.isNotEmpty()) throw BrandException(BrandProblem.FAILED, "not read: $open")
        }
    }

    private companion object {
        const val TAG = "PolarDriver"
        const val MEMORY = "failures"
        const val ATTEMPTS = 3
        const val KEPT = 200
        const val END_MS = 5_000L
    }
}
