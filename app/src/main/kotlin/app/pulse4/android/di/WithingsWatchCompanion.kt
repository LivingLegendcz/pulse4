package app.pulse4.android.di

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.SystemClock
import app.pulse4.android.R
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.WithingsNoticeServer
import app.pulse4.android.ble.WithingsWatchScanner
import app.pulse4.android.ble.bluetoothOn
import app.pulse4.android.work.BleSessions
import app.pulse4.android.work.BoundedWakeLock
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.LinkKeeper
import app.pulse4.garmin.ble.RadioOffException
import app.pulse4.withings.watch.WithingsIcon
import app.pulse4.withings.watch.WithingsNotice
import app.pulse4.withings.watch.WithingsNoticeKind
import app.pulse4.withings.watch.WithingsNotices
import app.pulse4.withings.watch.WppException
import app.pulse4.withings.watch.WppRejectedException
import app.pulse4.withings.watch.WppWrongKeyException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Co dělá spojení pro upozornění. [UNPAIRED]: hodinky chybí mezi spárovanými zařízeními telefonu. */
internal enum class WithingsLinkPhase { OFF, RADIO_OFF, UNPAIRED, WAITING, WRONG_KEY, REFUSED, CONNECTED }

/**
 * Stálé spojení s hodinkami Withings, po kterém chodí upozornění z telefonu. Protokol je ve [WithingsNotices], spojení
 * otevírá [WithingsWatchService.stay] a jde přes něj i čtení, hledání a Nerušit. Hostitelem je `BleSessions.startWithings`.
 */
@Suppress("TooManyFunctions") // jedna malá funkce na úkon spojení
internal class WithingsWatchCompanion(private val context: Context, private val sl: ServiceLocator, private val watch: WithingsWatchService) {
    private val _phase = MutableStateFlow(WithingsLinkPhase.OFF)
    val phase: StateFlow<WithingsLinkPhase> get() = _phase

    @Volatile private var server: WithingsNoticeServer? = null
    val notices: WithingsNotices = WithingsNotices { to, part -> server?.transmit(to, part) ?: false }
    private val icons = ConcurrentHashMap<String, Icon>()
    private val wakeLock = BoundedWakeLock("pulse4:withings-link")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turn = Mutex()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    var enabled: Boolean
        get() = sl.settings.getRaw(K_ON) == "1"
        private set(v) = sl.settings.put(K_ON, if (v) "1" else "")

    /** Balíčky aplikací, jejichž upozornění mají chodit na hodinky. Výchozí je žádná. */
    var notifiedApps: Set<String>
        get() = sl.settings.getRaw(K_APPS).orEmpty().split(',').filter { it.isNotBlank() }.toSet()
        set(v) = sl.settings.put(K_APPS, v.sorted().joinToString(","))

    private var address: String
        get() = sl.settings.getRaw(K_ADDRESS).orEmpty()
        set(v) = sl.settings.put(K_ADDRESS, v)

    /** Volat mimo hlavní vlákno. Zapínat z popředí, jinak Android službu nepustí. */
    fun enable(on: Boolean) {
        enabled = on
        if (on) BleSessions.startWithings(context) else BleSessions.stopWithings(context)
    }

    /** Hodinky z Pulse4 zmizely: zapomenout i výběr aplikací. */
    fun forget() {
        if (enabled) enable(on = false)
        notifiedApps = emptySet()
        address = ""
    }

    fun notify(n: WithingsNotice, icon: Icon?) {
        wakeLock.hold(context, NOTIFY_WAKE_MS) // jen chvíle na předání; hodinky si pro text přijdou samy
        icon?.let { icons[n.appId] = it }
        notices.post(n)
    }

    /** Spáruje hodinky s telefonem; kód k opsání ukážou hodinky. */
    fun pair() {
        scope.launch {
            runCatchingCancellable { watch.pair() }.onFailure { PLog.w(TAG, it) { "watch not paired" } }
            retry()
        }
    }

    /** Zkušební upozornění; jde stejnou cestou jako skutečné. */
    fun sample() = System.currentTimeMillis().let {
        notify(
            WithingsNotice("sample", appId(context.packageName), "Pulse4", "Pulse4", context.getString(R.string.withings_watch_notices_sample), it, WithingsNoticeKind.MESSAGE),
            Icon.createWithResource(context, R.drawable.ic_launcher_monochrome),
        )
    }

    /** Něco se změnilo (párování, klíč): zkusit to hned, ne až za půl hodiny. */
    fun retry() {
        changed.trySend(Unit)
    }

    /** Běží, dokud je posílání zapnuté; hodinky mimo dosah a vypnutý Bluetooth jen čekají. Po vypnutí a hned novém zapnutí počká na konec starého spojení. */
    suspend fun run() = turn.withLock { withContext(Dispatchers.IO) { keep() } }

    private suspend fun keep() {
        try {
            _phase.value = WithingsLinkPhase.WAITING
            LinkKeeper(bluetoothOn(context), { wakeLock.hold(context, it) }, SystemClock::elapsedRealtime).keep(
                wanted = { enabled && watch.usable() },
                onEnd = { error ->
                    _phase.value = when (error) {
                        is RadioOffException -> WithingsLinkPhase.RADIO_OFF
                        is WppWrongKeyException -> WithingsLinkPhase.WRONG_KEY
                        is WppRejectedException -> WithingsLinkPhase.REFUSED
                        else -> WithingsLinkPhase.WAITING
                    }
                    PLog.i(TAG) { "watch link ended: ${error?.message ?: "closed"}" }
                },
                attempt = ::stayOnce,
            )
        } finally {
            _phase.value = WithingsLinkPhase.OFF
            notices.clear()
            icons.clear()
            wakeLock.release()
        }
    }

    private suspend fun stayOnce(linked: () -> Unit) {
        val device = pairedWatch()
        // Služba musí existovat dřív, než si ji hodinky po připojení v telefonu najdou.
        val own = WithingsNoticeServer(context, device) { notices }
        server = own
        try {
            watch.stay(device, linked, ::icon) {
                address = device.address
                _phase.value = WithingsLinkPhase.CONNECTED
                PLog.i(TAG) { "watch link open" }
            }
        } catch (e: WppException) {
            if (e is WppWrongKeyException) {
                address = ""
                skipped = device.address
            }
            // Jiné spárované hodinky zkusit hned; odmítnutí od těch jediných se samo nezmění.
            val final = e is WppRejectedException || e is WppWrongKeyException && candidate()?.address == skipped
            if (final) {
                _phase.value = if (e is WppWrongKeyException) WithingsLinkPhase.WRONG_KEY else WithingsLinkPhase.REFUSED
                withTimeoutOrNull(REFUSED_MS) { changed.receive() }
            }
            throw e
        } finally {
            server = null
            own.close()
        }
    }

    @Volatile private var skipped = ""

    /** Hodinky upozornění berou jen po šifrovaném spojení, tedy od spárovaného telefonu. Na spárování se čeká bez hledání v okolí. */
    private suspend fun pairedWatch(): BluetoothDevice {
        while (true) {
            candidate()?.let {
                _phase.compareAndSet(WithingsLinkPhase.UNPAIRED, WithingsLinkPhase.WAITING)
                return it
            }
            _phase.value = WithingsLinkPhase.UNPAIRED
            withTimeoutOrNull(PAIR_CHECK_MS) { changed.receive() }
        }
    }

    @SuppressLint("MissingPermission") // ověřuje WithingsWatchService.usable
    private fun candidate(): BluetoothDevice? {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        val linked = WithingsWatchScanner.linked(context).map { it.address }
        return adapter.bondedDevices.orEmpty().filter(WithingsWatchScanner::isWatch)
            .minWithOrNull(compareBy({ it.address == skipped }, { it.address != address }, { it.address !in linked }))
    }

    /** Ikona aplikace bílou siluetou, jak ji telefon ukazuje ve stavovém řádku. Na cizí upozornění odpovídá jejich aplikace. */
    private fun icon(appId: String, width: Int, height: Int): WithingsIcon? {
        if (!appId.endsWith(APP_ID_MARK)) return null
        val drawable = icons[appId]?.loadDrawable(context)?.mutate() ?: return WithingsIcon { _, _ -> false }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        drawable.setTint(Color.WHITE)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(Canvas(bitmap))
        return WithingsIcon { x, y -> Color.alpha(bitmap.getPixel(x, y)) > HALF_VISIBLE }
    }

    companion object {
        /** Odliší upozornění Pulse4 od týchž upozornění, která posílá aplikace Withings. */
        private const val APP_ID_MARK = "-pulse4"
        fun appId(pkg: String) = pkg + APP_ID_MARK

        private const val TAG = "WithingsCompanion"
        private const val K_ON = "withingsWatch.notify"
        private const val K_APPS = "withingsWatch.notifyApps"
        private const val K_ADDRESS = "withingsWatch.address"
        private const val PAIR_CHECK_MS = 60_000L
        private const val REFUSED_MS = 30 * 60_000L
        private const val NOTIFY_WAKE_MS = 5_000L
        private const val HALF_VISIBLE = 115
    }
}
