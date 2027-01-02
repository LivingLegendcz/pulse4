@file:Suppress("MagicNumber") // převody jednotek

package app.pulse4.suunto.ble

import app.pulse4.domain.Provider
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.time.ZoneId

/** Kam čtení průběžně předává hotové části, aby přerušené spojení nezahodilo, co už je přečtené. */
interface SuuntoSink {
    suspend fun blocks(blocks: List<SuuntoBlock>)
    suspend fun resources(resources: List<SuuntoResources>)
    suspend fun sleep(sleep: List<SuuntoSleep>)
    suspend fun workout(workout: SuuntoWorkout)

    /** Trénink [index] z [count]; [percent] je podíl přenesených dat. */
    fun progress(index: Int, count: Int, percent: Int) = Unit
}

/** Co se povedlo; u částí, které hodinky nedaly, krátký důvod do diagnostiky (bez sériového čísla a hodnot). */
class SuuntoReport(val problems: List<String>, val failedWorkouts: Set<Long>, val storedWorkouts: Int)

/**
 * Jedno čtení hodinek. Hodinky si drží jediné spárování a na jednu věc odpovídají pomalu (trénink asi 4,7 kB/s), proto
 * jdou napřed denní data a spánek a tréninky až po nich, nejnovější první.
 */
class SuuntoReader(
    transport: SuuntoTransport,
    private val provider: Provider,
    private val zone: ZoneId,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val board = Whiteboard(transport)
    private val problems = ArrayList<String>()
    private var silent = false

    /** Každé oznámení z [SuuntoGatt.NOTIFY] v pořadí, jak přišlo. */
    fun onNotify(data: ByteArray) = board.onNotify(data)

    /**
     * [sinceMs] je začátek nejstaršího dne, který se má doplnit; kroky dne jsou součet bloků, proto musí jít o půlnoc.
     * [skip] vyřadí tréninky, které už jsou uložené, smazané uživatelem nebo se opakovaně nepovedly.
     */
    suspend fun read(sinceMs: Long, sink: SuuntoSink, maxWorkouts: Int = Int.MAX_VALUE, skip: (Long) -> Boolean): SuuntoReport {
        board.start()
        part(tr("denní data", "daily data")) {
            val blocks = LinkedHashMap<Long, SuuntoBlock>()
            board.readSince("/Activity/TrendData", sinceMs) { body ->
                val (page, newest) = SuuntoSeries.blocks(body, now())
                page.forEach { blocks[it.timeMs] = it }
                newest
            }
            // Hodinky začínají celou stránkou, takže i kusem předchozího dne. Jeho součet by byl neúplný.
            blocks.values.filter { it.timeMs >= sinceMs }.takeIf { it.isNotEmpty() }?.let { sink.blocks(it) }
        }
        part(tr("spánek", "sleep")) {
            val sleep = board.readSleepFile()?.let(SuuntoSleepFile::read).orEmpty()
            sleep.filter { it.endMs >= sinceMs }.takeIf { it.isNotEmpty() }?.let { sink.sleep(it) }
        }
        part("zdroje") {
            val values = LinkedHashMap<Long, SuuntoResources>()
            board.readSince("/Activity/Moments/Sync/Data", sinceMs / 1000) { body ->
                val page = SuuntoSeries.resources(body, now())
                page.forEach { values[it.timeMs] = it }
                page.lastOrNull()?.let { it.timeMs / 1000 }
            }
            values.values.filter { it.timeMs >= sinceMs }.takeIf { it.isNotEmpty() }?.let { sink.resources(it) }
        }
        val failed = LinkedHashSet<Long>()
        var stored = 0
        part(tr("tréninky", "workouts")) {
            val wanted = board.entries().filterNot { skip(it.id) }.sortedByDescending { it.id }.take(maxWorkouts)
            wanted.forEachIndexed { i, entry ->
                part(tr("trénink", "workout")) {
                    failed += entry.id
                    sink.workout(workout(entry) { sink.progress(i + 1, wanted.size, it) })
                    failed -= entry.id
                    stored++
                }
            }
        }
        return SuuntoReport(problems, failed, stored)
    }

    private suspend fun workout(entry: LogEntry, progress: (Int) -> Unit): SuuntoWorkout {
        val path = "/Logbook/byId/${entry.id}"
        progress(0)
        // Tabulka polí se liší podle verze hodinek, ve které trénink vznikl, proto se čte u každého znovu. Neukládá se,
        // je v ní sériové číslo.
        val descriptors = board.readPaged("$path/Descriptors")
        val summary = board.readPaged("$path/Summary")
        val expected = entry.size - summary.size
        val data = board.readStream("$path/Data") { if (expected > 0) progress((it * 100L / expected).toInt().coerceAtMost(100)) }
        val reader = SuuntoWorkoutReader(entry.id, descriptors, summary, data, provider, zone)
        // Délka v seznamu se potvrdila na dvou modelech; kde nesedí, rozhodne, jestli data sahají do konce tréninku.
        if (data.size.toLong() != expected && !reader.reachesEnd()) throw SuuntoException(tr("Přenos tréninku skončil předčasně.", "The workout transfer ended too early."))
        return reader.read()
    }

    /** Jedna nečitelná část nesmí zastavit ostatní; mlčí-li hodinky dvakrát po sobě, spojení je pryč. */
    private suspend fun part(name: String, block: suspend () -> Unit) {
        runCatchingCancellable { block() }.onSuccess { silent = false }.onFailure { e ->
            if (e !is SuuntoException) throw e
            if (e is SuuntoSilentException && silent) throw e
            silent = e is SuuntoSilentException
            problems += "$name: ${e.message.orEmpty().replace(LONG_NUMBER, "…")}"
        }
    }

    private companion object {
        /** Číslo tréninku je čas jeho začátku, do diagnostiky nepatří. */
        val LONG_NUMBER = Regex("\\d{6,}")
    }
}
