package app.pulse4.android.brand

import android.content.Context
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.ble.WatchSignalSearch
import app.pulse4.android.di.Ringer
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchFinder
import app.pulse4.android.work.BleSessions
import app.pulse4.android.work.BrandSyncWorker
import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandLink
import app.pulse4.brand.BrandMemory
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandProgress
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSource
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.PLog
import app.pulse4.domain.TimeRules
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.Wire
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
internal data class BrandState(
    val source: BrandSource? = null,
    val lastReadMs: Long? = null,
    val lastTryMs: Long = 0,
    val problem: BrandProblem? = null,
    val batteryPercent: Int? = null,
    /** Tréninky, které aplikace vědomě nemá: přinesl je lepší zdroj, nebo je uživatel smazal pod jiným číslem. */
    val skipped: List<String> = emptyList(),
)

/** Co se právě děje; [choices] čeká na výběr uživatele. */
internal data class BrandActivityNow(val running: Boolean = false, val progress: BrandProgress? = null, val choices: List<BrandSource> = emptyList())

/**
 * Hodinky nebo účet jedné značky: přidání, čtení na přání i na pozadí a odebrání. Co je u značky jiné, dělá [BrandDriver].
 * Vypnuté, dokud si uživatel nic nepřidá. Přidaný zdroj i paměť ovladače leží zašifrované mimo zálohy.
 */
class BrandSourceService internal constructor(
    private val context: Context,
    private val sl: ServiceLocator,
    internal val driver: BrandDriver,
    private val lock: Mutex,
    private val phone: BrandPhone = AndroidBrandPhone(context, sl, driver),
) {
    val brand get() = driver.brand
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy { BrandStore(sl.db, brand) }
    private val key = "brand.${brand.name.lowercase()}"
    internal val memory = SealedMemory(File(context.noBackupFilesDir, "${BrandSources.DIR}/${brand.name.lowercase()}"), { sl.sealedFiles.seal(it) }, { sl.sealedFiles.open(it) })
    private val chosen = AtomicReference<CompletableDeferred<BrandSource?>?>()
    private val running = AtomicReference<Job?>()
    private val _now = MutableStateFlow(BrandActivityNow())
    internal val now: StateFlow<BrandActivityNow> get() = _now

    /** Hledání ztracených hodinek podle signálu. Čtení na pozadí zatím počká, aby si hodinky nevzalo. */
    val finder by lazy { WatchFinder(::readyToFind, rings = false, find = ::find) }

    private fun readyToFind(): BrandSource {
        val source = state().source ?: throw BleException(tr("Nejdřív hodinky přidejte", "Add the watch first"))
        if (!HeartRateScanner.canScan(context) || !phone.mayRead()) {
            throw BleException(tr("Chybí oprávnění Bluetooth nebo souhlas zákonného zástupce", "The Bluetooth permission or a guardian's approval is missing"))
        }
        return source
    }

    private suspend fun find(onSignal: (Int) -> Unit, ring: suspend (Ringer?) -> Unit): Unit = withContext(Dispatchers.IO) {
        val source = readyToFind()
        val mine = lock.tryLock()
        try {
            WatchSignalSearch.find(context, { address, name -> brand.isWatch(source, address, name) }, onSignal, ring)
        } finally {
            if (mine) lock.unlock()
        }
    }

    internal fun state(): BrandState = sl.secrets.getString(key)
        ?.let { runCatchingCancellable { Wire.json.decodeFromString(BrandState.serializer(), it) }.getOrNull() } ?: BrandState()

    private fun save(s: BrandState) = sl.secrets.putString(key, Wire.json.encodeToString(BrandState.serializer(), s))

    fun forget() {
        sl.secrets.delete(key)
        memory.clear()
        phone.schedule(enabled = false)
    }

    /** Odebrání uživatelem. Načtená data zůstanou. */
    suspend fun remove() {
        running.get()?.cancelAndJoin()
        state().source?.let { source ->
            runCatchingCancellable { withTimeoutOrNull(DISCONNECT_MS) { driver.disconnect(source, memory) } }.onFailure { PLog.w(TAG, it) { "$brand disconnect failed" } }
        }
        forget()
    }

    /** Najde nebo přihlásí zdroj a poprvé ho přečte. Běží i po odchodu z obrazovky. */
    fun connect(): Job = interactive {
        val added = driver.connect(BrandConnect(memory, ::choose)) ?: return@interactive
        // Jiné hodinky začínají od prvního dne, tytéž pokračují.
        save(state().let { if (it.source?.id == added.id) it.copy(source = added, problem = null) else BrandState(added) })
        phone.schedule(enabled = true)
        read(added, interactive = true)
    }

    fun readNow(): Job = interactive { state().source?.let { read(it, interactive = true) } }

    /** Ukončí hledání nebo čtení; co už se uložilo, zůstane. */
    fun cancel() {
        running.get()?.cancel()
    }

    fun answer(choice: BrandSource?) {
        chosen.get()?.complete(choice)
    }

    /** Samo na pozadí i při otevření aplikace; dřív než po odstupu značky nic neudělá. */
    suspend fun syncScheduled(nowMs: Long = System.currentTimeMillis()) {
        val s = state()
        val source = s.source ?: return
        // Bez nového přihlášení by čtení jen znovu selhalo.
        if (s.problem == BrandProblem.SIGN_IN || nowMs - s.lastTryMs in 0 until driver.spacingMs - SPACING_SLACK_MS) return
        exclusively {
            withTimeoutOrNull(BACKGROUND_MS) { attempt(interactive = false) { read(source, interactive = false) } }
                ?: PLog.i(TAG) { "$brand background read stopped after the limit" }
        }
    }

    private suspend fun choose(found: List<BrandSource>): BrandSource? {
        if (found.size <= 1) return found.firstOrNull()
        val answer = CompletableDeferred<BrandSource?>()
        chosen.set(answer)
        _now.value = _now.value.copy(choices = found)
        return try {
            withTimeoutOrNull(CHOICE_MS) { answer.await() }
        } finally {
            chosen.set(null)
            _now.value = _now.value.copy(choices = emptyList())
        }
    }

    private fun interactive(block: suspend () -> Unit): Job = scope.launch {
        exclusively {
            attempt(interactive = true) {
                phone.foreground {
                    running.set(currentCoroutineContext().job) // pod službou v popředí běží práce ve vlastní úloze
                    block()
                }
            }
        }
    }

    /** Jedno spojení naráz; kdo přijde během čtení, nemusí ho opakovat. */
    private suspend fun exclusively(block: suspend () -> Unit) {
        if (!lock.tryLock()) return
        _now.value = BrandActivityNow(running = true)
        try {
            coroutineScope {
                val job = async(start = CoroutineStart.LAZY) { if (phone.mayRead()) block() }
                running.set(job)
                job.await()
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // jinak čtení ukončil uživatel
            PLog.i(TAG) { "$brand read cancelled: ${e.message}" }
        } finally {
            running.set(null)
            _now.value = BrandActivityNow()
            lock.unlock()
        }
    }

    private suspend fun attempt(interactive: Boolean, block: suspend () -> Unit) {
        val before = state().source
        val nowMs = System.currentTimeMillis()
        val failure = runCatchingCancellable { block() }.exceptionOrNull() ?: return
        PLog.w(TAG, failure) { "$brand read failed" }
        if (failure is BleException && interactive) return // ukončil uživatel z oznámení
        val problem = (failure as? BrandException)?.problem ?: BrandProblem.FAILED
        val s = state()
        // Zdroj odebraný během čtení se nesmí vrátit. Na pozadí se ohlásí jen to, co musí vyřešit uživatel.
        if (before != null && s.source == null) return
        save(s.copy(lastTryMs = nowMs, problem = if (interactive || problem == BrandProblem.SIGN_IN) problem else s.problem))
    }

    private suspend fun read(source: BrandSource, interactive: Boolean) {
        val startMs = System.currentTimeMillis()
        val zone = sl.settings.zoneId
        val before = state()
        val today = TimeRules.localDate(startMs, zone)
        val oldest = today.minusDays(driver.firstDays - 1L)
        val fromDay = before.lastReadMs?.let { maxOf(oldest, TimeRules.localDate(it, zone).minusDays(OVERLAP_DAYS)) } ?: oldest
        val skipped = LinkedHashSet(before.skipped)
        var battery = before.batteryPercent
        driver.read(
            source,
            BrandRead(
                interactive, zone, today, fromDay, memory,
                known = { it in skipped || store.has(it) },
                progress = { _now.value = _now.value.copy(progress = it) },
                store = { data ->
                    if (state().source?.id == source.id) {
                        skipped += store.store(data, source, zone)
                        battery = data.batteryPercent ?: battery
                        if (skipped.size != before.skipped.size) save(state().copy(skipped = skipped.toList().takeLast(SKIPPED_MAX)))
                    }
                },
            ),
        )
        val s = state()
        if (s.source?.id != source.id) return
        save(s.copy(lastReadMs = startMs, lastTryMs = startMs, problem = null, batteryPercent = battery))
        PLog.i(TAG) { "$brand read finished" }
    }

    private companion object {
        const val TAG = "BrandSource"
        const val OVERLAP_DAYS = 1L
        const val SKIPPED_MAX = 1_000
        const val CHOICE_MS = 2 * 60_000L
        const val DISCONNECT_MS = 20_000L

        /** Android dává úloze na pozadí nejvýš deset minut. */
        const val BACKGROUND_MS = 9 * 60_000L

        /** Úlohu na pozadí Android občas spustí o chvíli dřív. */
        const val SPACING_SLACK_MS = 2 * 60_000L
    }
}

/** Je to ohlašující se zařízení [source]? U Corosu je zdrojem účet, hodinky se proto poznají jen podle značky v názvu. */
internal fun SourceBrand.isWatch(source: BrandSource, address: String, name: String?): Boolean = when (this) {
    SourceBrand.POLAR -> name.orEmpty().trim().endsWith(source.id, ignoreCase = true)
    SourceBrand.SUUNTO -> address.equals(source.id, ignoreCase = true)
    SourceBrand.COROS -> name.orEmpty().startsWith("$title ", ignoreCase = true)
}

/** Co čtení potřebuje od telefonu. */
internal interface BrandPhone {
    fun mayRead(): Boolean
    fun schedule(enabled: Boolean)

    /** Čtení, na které uživatel čeká, doběhne i se zhasnutým displejem. */
    suspend fun foreground(work: suspend () -> Unit)
}

private class AndroidBrandPhone(private val context: Context, private val sl: ServiceLocator, private val driver: BrandDriver) : BrandPhone {
    /** Nezletilý čekající na souhlas zákonného zástupce nic nestahuje, stejně jako u ostatních zdrojů. */
    override fun mayRead() = (driver.link == BrandLink.ACCOUNT || HeartRateScanner.canScan(context)) &&
        !runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)

    override fun schedule(enabled: Boolean) = BrandSyncWorker.schedule(context, driver, enabled)

    override suspend fun foreground(work: suspend () -> Unit) =
        if (driver.link == BrandLink.BLUETOOTH) BleSessions.runWatchTask(context, BleSessions.Kind.BRAND_READ, work) else work()
}

/** Paměť ovladače: každá položka je zašifrovaný soubor. */
internal class SealedMemory(private val dir: File, private val seal: (ByteArray) -> ByteArray, private val open: (ByteArray) -> ByteArray) : BrandMemory {
    private fun file(name: String): File {
        require(NAME.matches(name)) { "memory name" }
        return File(dir, "$name.enc")
    }

    override fun get(name: String): ByteArray? = file(name).takeIf { it.exists() }?.let { f -> runCatchingCancellable { open(f.readBytes()) }.getOrNull() }

    override fun put(name: String, value: ByteArray?) {
        val f = file(name)
        if (value == null) {
            f.delete()
            return
        }
        dir.mkdirs()
        val temp = File(dir, "$name.tmp").apply { writeBytes(seal(value)) }
        if (!temp.renameTo(f)) error("memory not stored")
    }

    fun clear() {
        dir.deleteRecursively()
    }

    private companion object {
        val NAME = Regex("[a-z0-9-]{1,40}")
    }
}
