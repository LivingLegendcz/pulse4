package app.pulse4.android.di

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import app.pulse4.android.R
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.ble.WithingsWatchLink
import app.pulse4.android.ble.WithingsWatchScanner
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.WithingsWatchPrecedence
import app.pulse4.android.data.toRow
import app.pulse4.android.work.WithingsWatchSyncWorker
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.TimeRules
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.WatchDeclinedException
import app.pulse4.sync.Wire
import app.pulse4.withings.HcKind
import app.pulse4.withings.watch.WithingsWatchControl
import app.pulse4.withings.watch.WithingsWatchDirectMapper
import app.pulse4.withings.watch.WithingsWatchKey
import app.pulse4.withings.watch.WithingsWatchReader
import app.pulse4.withings.watch.WithingsWatchSamples
import app.pulse4.withings.watch.WppChannel
import app.pulse4.withings.watch.WppLink
import app.pulse4.withings.watch.WppStandingLink
import app.pulse4.withings.watch.WithingsIcon
import app.pulse4.withings.watch.WppException
import app.pulse4.withings.watch.WppRejectedException
import app.pulse4.withings.watch.WppSession
import app.pulse4.withings.watch.WppWrongKeyException
import app.pulse4.withings.watch.joinWatch
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** Uložené hodinky. [account] = profil Withings, ke kterému data patří. */
@Serializable
internal data class WithingsWatchState(
    val key: WithingsWatchKey? = null,
    val account: String = "",
    val name: String = "",
    val lastReadMs: Long? = null,
    val lastTryMs: Long = 0,
    val problem: WithingsWatchProblem? = null,
    /** Po čem hodinky mluví na spojení, které drží i jiná aplikace. */
    val channel: WppChannel? = null,
)

internal enum class WithingsWatchProblem(val text: Int) {
    NO_KEY(R.string.withings_watch_no_key),
    ACCOUNT(R.string.withings_watch_account),
    OTHER_WATCH(R.string.withings_watch_other),
    NOT_FOUND(R.string.withings_watch_not_found),
    WRONG_KEY(R.string.withings_watch_wrong_key),
    HELD(R.string.withings_watch_held),
    FAILED(R.string.withings_watch_failed),
}

/** Hodinky drží aplikace Withings a na jejím spojení se s nimi domluvit nepodařilo. */
private class WatchHeldException(cause: Throwable) : WppException("held, ${(cause as? WppException)?.message ?: cause.javaClass.simpleName}")

/**
 * Přímé čtení hodinek Withings přes Bluetooth vedle aplikace Withings. Vypnuté, dokud si uživatel hodinky nepřidá.
 * Z hodinek se jen čte; klíč k nim je zašifrovaný v úložišti tajemství a do diagnostiky ani zálohy nejde.
 */
class WithingsWatchService internal constructor(private val context: Context, private val sl: ServiceLocator) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _running = MutableStateFlow(false)
    @Volatile private var spoken: WppChannel? = null
    private val noted = ConcurrentHashMap<String, String>()
    val running: StateFlow<Boolean> get() = _running
    private val file get() = File(context.noBackupFilesDir, "$DIR/samples.enc")

    /** Nerušit podle telefonu: hodinky po tu dobu neukazují upozornění z telefonu. */
    val phoneMode: PhoneModeToWatch by lazy { PhoneModeToWatch(context, sl, "withingsWatch.phoneMode", { state().key != null }, emptyFlow(), ::passPhoneMode) }

    /** Upozornění z telefonu a stálé spojení, které k nim hodinky potřebují. */
    internal val companion by lazy { WithingsWatchCompanion(context, sl, this) }

    /** Otevřené stálé spojení; dokud trvá, jde přes něj všechno ostatní. */
    @Volatile private var held: Held? = null

    private class Held(val session: WppSession, val client: BleGattClient, val name: String, val key: WithingsWatchKey, val link: WppStandingLink)

    val finder by lazy { WatchFinder({ ready() }, find = ::find) }

    internal fun state(): WithingsWatchState = sl.secrets.getString(KEY)
        ?.let { runCatchingCancellable { Wire.json.decodeFromString(WithingsWatchState.serializer(), it) }.getOrNull() } ?: WithingsWatchState()

    private fun save(s: WithingsWatchState) = sl.secrets.putString(KEY, Wire.json.encodeToString(WithingsWatchState.serializer(), s))

    /** Zapomene hodinky i surové záznamy; načtené hodnoty zůstanou. */
    fun forget() {
        companion.forget()
        spoken = null
        phoneMode.forget()
        sl.secrets.delete(KEY)
        file.delete()
        WithingsWatchSyncWorker.schedule(context, enabled = false)
    }

    /** Odebrání uživatelem: upozornění, která telefon na hodinkách vypnul, se nejdřív zkusí vrátit. */
    suspend fun remove() {
        phoneMode.enable(false)
        if (phoneMode.state.value?.byPhone == true) runCatchingCancellable { passPhoneMode() }.onFailure { PLog.w(TAG, it) { "notifications not restored" } }
        forget()
    }

    /** Přepne volbu a hned ji s hodinkami vyřídí. */
    fun followPhoneMode(on: Boolean) = scope.launch {
        phoneMode.enable(on)
        if (phoneMode.due) runCatchingCancellable { passPhoneMode() }.onFailure { PLog.i(TAG) { "phone mode waits for the watch: ${it.message}" } }
    }

    private fun ready(): WithingsWatchKey {
        val key = state().key ?: throw BleException(tr("Nejdřív hodinky přidejte", "Add the watch first"))
        if (!mayRead()) throw BleException(tr("Chybí oprávnění Bluetooth nebo souhlas zákonného zástupce", "The Bluetooth permission or a guardian's approval is missing"))
        return key
    }

    /** Hledání ztracených hodinek. Když se s nimi na spojení aplikace Withings nejde domluvit, změří se aspoň jeho signál. */
    private suspend fun find(onSignal: (Int) -> Unit, ring: suspend (Ringer?) -> Unit): Unit = withContext(Dispatchers.IO) {
        val key = ready()
        mutex.withLock {
            val missing = try {
                reach(listOf(key), fast = true, SEEK_MS) { session, client, _, _ ->
                    launch { measureSignal(client, onSignal) }
                    ring(ringer(session))
                }
            } catch (e: WatchHeldException) {
                val client = BleGattClient(context, WithingsWatchScanner.linked(context).singleOrNull() ?: throw e)
                try {
                    client.connect()
                    launch { measureSignal(client, onSignal) }
                    ring(null)
                } finally {
                    client.close()
                }
                null
            }
            if (missing != null) throw outOfRange()
        }
    }

    private fun outOfRange() = BleException(tr("Hodinky jsou mimo dosah", "The watch is out of range"))

    private fun ringer(session: WppSession) = Ringer { onRinging ->
        repeat(RING_TIMES) {
            declining { WithingsWatchControl.vibrate(session) }
            onRinging()
            delay(WithingsWatchControl.VIBRATION_MS)
        }
    }

    private suspend fun passPhoneMode(): Unit = withContext(Dispatchers.IO) {
        val key = ready()
        mutex.withLock {
            _running.value = true
            try {
                reach(listOf(key), fast = true, SEEK_MS) { session, _, _, _ -> applyPhoneMode(session) }?.let { throw outOfRange() }
            } finally {
                _running.value = false
            }
        }
    }

    private suspend fun applyPhoneMode(session: WppSession) {
        val shown = try {
            WithingsWatchControl.notifications(session)
        } catch (e: WppRejectedException) {
            PLog.i(TAG) { "notifications: ${e.message}" }
            null
        }
        phoneMode.apply(shown?.not()) { quiet -> declining { WithingsWatchControl.setNotifications(session, !quiet) } }
    }

    private suspend fun declining(block: suspend () -> Unit) = try {
        block()
    } catch (e: WppRejectedException) {
        throw WatchDeclinedException(e.message.orEmpty())
    }

    /** Najde hodinky v okolí a poprvé je přečte. Běží i po odchodu z obrazovky. [typed] = klíč opsaný uživatelem. */
    fun add(typed: WithingsWatchKey? = null) = launchRead {
        val keys = typed?.let(::listOf) ?: deviceKeys()
        when {
            keys == null -> save(state().copy(problem = WithingsWatchProblem.ACCOUNT))
            keys.isEmpty() -> save(state().copy(problem = WithingsWatchProblem.NO_KEY))
            else -> read(keys, fast = true)
        }
    }

    /** Klíče zařízení z účtu, jen se stávající relací; `null` = bez přihlášení nebo výpadek. Do diagnostiky jdou počty a stavy. */
    private fun deviceKeys(): List<WithingsWatchKey>? {
        val session = sl.withings.loadWebSession()?.takeIf { it.isConnected() } ?: return null
        return runCatchingCancellable { sl.withings.webClient.getDeviceKeys(session) }
            .onSuccess { sl.withings.markWatch(it.trace) }
            .onFailure { sl.withings.markWatch("KEYS failed(${it.javaClass.simpleName})") }
            .getOrNull()?.keys
    }

    fun readNow() = launchRead { state().key?.let { read(listOf(it), fast = true) } }

    private fun launchRead(block: suspend () -> Unit) = scope.launch { exclusively(block) }

    suspend fun syncScheduled() {
        val key = state().key ?: return
        exclusively { read(listOf(key), fast = false) }
    }

    /** Otevření aplikace; volat i opakovaně, odstup se hlídá tady. */
    suspend fun syncOnOpen(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - state().lastTryMs !in 0 until OPEN_SPACING_MS) syncScheduled()
    }

    /** Jedno spojení naráz; kdo přijde během čtení, nemusí ho opakovat. */
    private suspend fun exclusively(block: suspend () -> Unit) {
        if (!mutex.tryLock()) return
        _running.value = true
        try {
            if (mayRead()) block()
        } finally {
            _running.value = false
            mutex.unlock()
        }
    }

    /** Nezletilý čekající na souhlas zákonného zástupce nic nestahuje, stejně jako u ostatních zdrojů. */
    private fun mayRead() = HeartRateScanner.canScan(context) && !runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)

    private suspend fun read(keys: List<WithingsWatchKey>, fast: Boolean) {
        val nowMs = System.currentTimeMillis()
        val before = state()
        val problem = runCatchingCancellable { connect(keys, fast, nowMs) }.getOrElse { e ->
            PLog.w(TAG, e) { "Withings watch read failed" }
            noteRead(fast, "failed(${(e as? WppException)?.message ?: e.javaClass.simpleName})")
            when {
                e is WppWrongKeyException -> WithingsWatchProblem.WRONG_KEY
                e is WatchHeldException -> WithingsWatchProblem.HELD
                e is BleException && !fast -> WithingsWatchProblem.NOT_FOUND
                else -> WithingsWatchProblem.FAILED
            }
        }
        // Odebrané hodinky (i odpojením účtu během čtení) se nesmí vrátit.
        // Hodinky mimo dosah jsou na pozadí běžné; upozorní se až na klíč, který přestal platit.
        val shown = if (fast || problem == WithingsWatchProblem.WRONG_KEY) problem else before.problem
        if (problem != null && (before.key == null || state().key != null)) save(state().copy(lastTryMs = nowMs, problem = shown))
    }

    /**
     * Spojí se s hodinkami a provede [block]. Nejdřív přes spojení, které už drží jiná aplikace, protože takové hodinky se
     * neohlašují; teprve potom je hledá v okolí. Vrací `null`, nebo co se našlo, když hodinky poblízku nejsou.
     */
    private suspend fun reach(
        keys: List<WithingsWatchKey>, fast: Boolean, seekMs: Long, block: suspend CoroutineScope.(WppSession, BleGattClient, name: String, WithingsWatchKey) -> Unit,
    ): WithingsWatchScanner.Found? {
        held?.takeIf { it.key in keys && it.client.isConnected }?.let {
            overHeld(it, block)
            return null
        }
        val tried = HashSet<String>()
        var failure: Throwable? = null
        suspend fun joined(): Boolean {
            for (device in WithingsWatchScanner.linked(context).filter { tried.add(it.address) }) for (key in keys) {
                var signedIn = false
                runCatchingCancellable {
                    opened(device, key, shared = true) { session, client, name ->
                        signedIn = true
                        block(session, client, name, key)
                    }
                }.onSuccess { return true }.onFailure { if (signedIn) throw it else failure = it }
            }
            return false
        }
        if (joined()) return null
        val found = WithingsWatchScanner.find(context, keys, fast, if (tried.isEmpty()) seekMs else SEEK_LINKED_MS)
        if (found.device != null && found.key != null) {
            opened(found.device, found.key, shared = false) { session, client, name -> block(session, client, name, found.key) }
            return null
        }
        // Aplikace Withings se mohla spojit až během hledání.
        if (joined()) return null
        failure?.let { throw it as? WppWrongKeyException ?: WatchHeldException(it) }
        return found
    }

    @SuppressLint("MissingPermission") // ověřuje exclusively()
    private suspend fun opened(device: BluetoothDevice, key: WithingsWatchKey, shared: Boolean, standing: Standing? = null, block: suspend CoroutineScope.(WppSession, BleGattClient, name: String) -> Unit): Unit = coroutineScope {
        val client = BleGattClient(context, device)
        var link: WithingsWatchLink? = null
        var channel = WppChannel.OPEN
        suspend fun leave() = link?.leave(unsubscribe = shared && channel == WppChannel.OPEN)
        suspend fun open(on: WppChannel): WppLink {
            leave()
            channel = on
            val raw = WithingsWatchLink.open(client, on, this, shared).also { link = it }
            if (standing == null) return raw
            return WppStandingLink(raw, this, guest = shared && on == WppChannel.BONDED, standing.icon) { scope.launch { syncOnOpen() } }.also { standing.link = it }
        }
        try {
            if (standing == null) client.connect() else client.connect(STAY_CONNECT_MS, requireBond = true, whenAvailable = true, onLinked = standing.linked)
            val bonded = device.bondState == BluetoothDevice.BOND_BONDED
            suspend fun signIn(): Pair<WppSession, String> = if (shared) {
                joinWatch(key.secret, bonded, ::open, { client.isConnected }, spoken ?: state().channel) { note(it.take(JOIN_KEY) + (standing != null), if (standing == null) it else "link $it") }.also { spoken = channel }
            } else {
                WppSession(open(if (bonded) WppChannel.BONDED else WppChannel.OPEN)).let { it to it.authenticate(key.secret) }
            }
            val (session, name) = if (standing == null) signIn() else mutex.withLock { signIn() }
            block(session, client, name)
        } finally {
            leave()
            client.close()
            coroutineContext.cancelChildren()
        }
    }

    /** Přes stálé spojení. Když na něm hodinky mlčí, zavře se a [WithingsWatchCompanion] ho otevře znovu. */
    private suspend fun overHeld(h: Held, block: suspend CoroutineScope.(WppSession, BleGattClient, name: String, WithingsWatchKey) -> Unit) = try {
        h.link.forgetOld()
        coroutineScope {
            block(h.session, h.client, h.name, h.key)
            coroutineContext.cancelChildren()
        }
    } catch (e: WppException) {
        if (e !is WppRejectedException) h.client.close()
        throw e
    }

    internal fun usable() = state().key != null && mayRead()

    /** Spáruje přidané hodinky s telefonem. */
    internal suspend fun pair(): Unit = withContext(Dispatchers.IO) {
        val key = ready()
        mutex.withLock { reach(listOf(key), fast = true, SEEK_MS) { _, client, _, _ -> client.awaitBond() }?.let { throw outOfRange() } }
    }

    /**
     * Drží spojení se spárovanými hodinkami [device], dokud trvá; mimo dosah na ně čeká. Přihlášení počká na jiné spojení
     * s hodinkami, potom už [mutex] nedrží. [onOpen] se zavolá, až hodinky upozornění z telefonu přijmou.
     */
    internal suspend fun stay(device: BluetoothDevice, linked: () -> Unit, icon: (String, Int, Int) -> WithingsIcon?, onOpen: () -> Unit) {
        val key = ready()
        val standing = Standing(linked, icon)
        opened(device, key, shared = WithingsWatchScanner.linked(context).any { it.address == device.address }, standing) { session, client, name ->
            val link = checkNotNull(standing.link)
            try {
                mutex.withLock {
                    // Ztišené telefonem zůstanou ztišené; jinak je zapnout, teprve tím si o ně hodinky řeknou.
                    companion.notices.mtu(client.mtu)
                    phoneMode.refresh()
                    if (phoneMode.state.value?.byPhone != true) WithingsWatchControl.setNotifications(session, on = true)
                    if (phoneMode.due) applyPhoneMode(session)
                    held = Held(session, client, name, key, link)
                }
                onOpen()
                link.awaitEnd()
            } finally {
                held = null
            }
        }
    }

    private class Standing(val linked: () -> Unit, val icon: (String, Int, Int) -> WithingsIcon?) {
        var link: WppStandingLink? = null
    }

    /** Co se opakuje každých 15 minut, zapíše se jen při změně, jinak by to z diagnostiky vytlačilo všechno ostatní. */
    private fun note(about: String, result: String) {
        if (noted.put(about, result) != result) sl.withings.markWatch(result)
    }

    /** [byUser] = čtení spuštěné uživatelem, to se zapíše vždy. */
    private fun noteRead(byUser: Boolean, result: String) = if (byUser) sl.withings.markWatch("read $result") else note("auto", "auto $result")

    /** Řádek do hlavičky diagnostiky: poslední čtení i pokus, ať je spustil kdokoli, a co se děje právě teď. */
    internal fun diagnosticSummary(): String? = state().takeIf { it.key != null }?.let { s ->
        fun at(ms: Long?) = ms?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.of(sl.settings.zoneId)).toLocalDateTime().truncatedTo(ChronoUnit.SECONDS) } ?: "-"
        val rest = "${s.channel ?: "?"}, ${tr("upozornění", "notices")}=${companion.phase.value}"
        tr(
            "Hodinky: čteno=${at(s.lastReadMs)}, pokus=${at(s.lastTryMs)}, čte se=${if (running.value) "ano" else "ne"}, kanál=$rest",
            "Watch: read=${at(s.lastReadMs)}, tried=${at(s.lastTryMs)}, reading=${running.value}, channel=$rest",
        )
    }

    private suspend fun connect(keys: List<WithingsWatchKey>, fast: Boolean, nowMs: Long): WithingsWatchProblem? {
        val added = state().key
        val missing = reach(keys, fast, if (fast) ADD_MS else SEEK_MS) { session, _, name, key ->
            if (added != null && phoneMode.due) applyPhoneMode(session)
            val account = state().account.ifEmpty { sl.withings.loadWebSession()?.primaryUserId?.toString().orEmpty() }
            val read = WithingsWatchReader.read(session, loadSamples(nowMs), nowMs)
            runCatchingCancellable { session.finish() } // data už jsou v telefonu
            if (state().key != added) return@reach
            store(read.samples, account, name, nowMs)
            save(WithingsWatchState(key, account, name, lastReadMs = nowMs, lastTryMs = nowMs, channel = spoken ?: state().channel))
            if (added == null) WithingsWatchSyncWorker.schedule(context, enabled = true)
            if (key != added) companion.retry()
            noteRead(fast, if (fast) "ok(${read.samples.series.entries.joinToString(",") { "${it.key}=${it.value.size}" }},refused=${read.failed.size})" else "ok")
        } ?: return null
        if (fast) sl.withings.markWatch("scan none,others=${missing.others}") else noteRead(byUser = false, "none")
        return if (missing.others > 0) WithingsWatchProblem.OTHER_WATCH else WithingsWatchProblem.NOT_FOUND
    }

    private fun loadSamples(nowMs: Long): WithingsWatchSamples =
        runCatchingCancellable { Wire.json.decodeFromString(WithingsWatchSamples.serializer(), sl.sealedFiles.open(file.readBytes()).decodeToString()) }.getOrNull()
            ?: WithingsWatchSamples(WithingsWatchDirectMapper.startFor(TimeRules.localDate(nowMs, sl.settings.zoneId).minusDays(FIRST_DAYS), sl.settings.zoneId))

    private suspend fun store(samples: WithingsWatchSamples, account: String, name: String, nowMs: Long) {
        val zone = sl.settings.zoneId
        WithingsWatchPrecedence.install(sl.db)
        store(sl.db, WithingsWatchDirectMapper.map(samples, account, zone, name, nowMs), account, WithingsWatchDirectMapper.firstDay(samples, zone).toString())
        val kept = samples.keepFrom(WithingsWatchDirectMapper.startFor(TimeRules.localDate(nowMs, zone).minusDays(KEPT_DAYS), zone))
        file.parentFile?.mkdirs()
        file.writeBytes(sl.sealedFiles.seal(Wire.json.encodeToString(WithingsWatchSamples.serializer(), kept).encodeToByteArray()))
    }

    companion object {
        const val DIR = "withings-watch"
        private const val KEY = "withings.watch"
        private const val TAG = "WithingsWatch"
        private const val ADD_MS = 60_000L
        private const val SEEK_MS = 30_000L
        private const val SEEK_LINKED_MS = 8_000L
        private const val STAY_CONNECT_MS = 30 * 60_000L
        private const val RING_TIMES = 10

        /** Délka „join 3“: poslední výsledek se pamatuje pro každý kanál zvlášť. */
        private const val JOIN_KEY = 6
        private const val OPEN_SPACING_MS = 5 * 60_000L

        /** Hodinky drží asi týden dat; surová se v telefonu nechávají jen kvůli dopočítání posledních dnů. */
        private const val FIRST_DAYS = 6L
        private const val KEPT_DAYS = 1L
        private val TYPES = HcKind.SLEEP.types + setOf(
            MetricType.STEPS, MetricType.DISTANCE, MetricType.HEART_RATE, MetricType.RESTING_HEART_RATE, MetricType.HRV, MetricType.RESPIRATION,
            MetricType.SPO2, MetricType.TEMPERATURE,
        )

        /**
         * Nahradí řádky z hodinek ode dne [firstDay]. Zapisuje jen změny: řádek přebitý údajem z účtu tak zůstane skrytý
         * a beze změny se nic nepřepočítává ani nesdílí.
         */
        internal fun store(db: AppDatabase, rows: List<MetricObservation>, account: String, firstDay: String) = db.runInTransaction {
            val dao = db.observations()
            val stored = dao.ofProvider(Provider.WITHINGS_DIRECT.name, TYPES.map { it.name }, firstDay, LAST_DAY).filter { it.accountId == account }.associateBy { it.id }
            val excluded = db.exclusions().allIds().toSet()
            val fresh = rows.filter { it.id !in excluded }.map { it.toRow() }
            (stored.keys - fresh.mapTo(HashSet()) { it.id } - excluded).chunked(ID_BATCH).forEach(dao::remove)
            fresh.filter { it != stored[it.id]?.copy(deleted = false) }.let { if (it.isNotEmpty()) dao.upsert(it) }
        }

        private const val ID_BATCH = 500
        private const val LAST_DAY = "9999-12-31"
    }
}
