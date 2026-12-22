package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Telefony nalezené na Wi-Fi (mDNS), které zatím nejde ověřit jako kontakt: v telefonu ještě žádný kontakt není,
 * nebo protistrana nás ještě nemá (párování dokončí každá strana zvlášť). Dřív se zahodily a kontakt přidaný
 * později se na Wi-Fi našel až po restartu aplikace nebo novém připojení k síti. Ověření se zkusí znovu, když
 * přibude kontakt nebo když nám po Wi-Fi napíše kontakt, jehož adresu neznáme.
 *
 * Drží jen náhodné jméno služby a adresu v místní síti, jen v paměti, nejvýš [capacity] položek a [ttlMs] dlouho.
 */
internal class LanPendingPeers(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    data class Endpoint(val serviceName: String, val host: String, val port: Int)

    private val entries = LinkedHashMap<String, Pair<Endpoint, Long>>()

    @Synchronized
    fun remember(endpoint: Endpoint, nowMs: Long = System.currentTimeMillis()) {
        entries.remove(endpoint.serviceName)
        entries[endpoint.serviceName] = endpoint to nowMs
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    @Synchronized
    fun forget(serviceName: String) {
        entries.remove(serviceName)
    }

    /** Platné položky, nejstarší první; prošlé se zahodí. */
    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): List<Endpoint> {
        entries.values.removeIf { (_, seenAt) -> nowMs - seenAt > ttlMs }
        return entries.values.map { it.first }
    }

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        const val DEFAULT_CAPACITY = 32
        const val DEFAULT_TTL_MS = 30L * 60_000L

        /** Nejvýš tolik telefonů z Wi-Fi si most pamatuje s adresou (ochrana před zaplavením sítě ohlášeními). */
        const val MAX_LAN_PEERS = 128

        /** Kolik zapamatovaných telefonů se při opakovaném pokusu ověřuje zároveň. */
        const val RETRY_PARALLELISM = 8

        /**
         * Ověří [endpoints] znovu, nejvýš [parallel] zároveň, a počká na všechny. Jeden po druhém by každý telefon,
         * který spojení přijme a neodpoví (uspaný, cizí zařízení na stejné adrese, zlomyslný), zdržel všechny další
         * o celou lhůtu dotazu: se dvěma takovými čekal právě přidaný kontakt půl minuty, s plným seznamem minuty.
         */
        suspend fun retryAll(endpoints: List<Endpoint>, parallel: Int = RETRY_PARALLELISM, probe: (Endpoint) -> Unit) {
            val gate = Semaphore(parallel)
            coroutineScope {
                for (endpoint in endpoints) launch { gate.withPermit { runCatchingCancellable { probe(endpoint) } } }
            }
        }
    }
}

/**
 * Spouští [work] na pozadí tak, aby běžel nejvýš jednou současně a žádné spuštění se neztratilo: požadavek během
 * běhu vyvolá ještě jeden průchod po jeho konci. Zrušený rozsah (zastavený most) spouštěč neodblokuje navždy.
 */
internal class CoalescingTrigger(
    private val launch: (suspend () -> Unit) -> Job,
    private val work: suspend () -> Unit,
) {
    private val requested = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    fun fire() {
        requested.set(true)
        if (!running.compareAndSet(false, true)) return
        val job = launch { while (requested.getAndSet(false)) work() }
        job.invokeOnCompletion { cause ->
            running.set(false)
            if (cause == null && requested.get()) fire()
        }
    }
}
