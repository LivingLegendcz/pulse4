package app.pulse4.android.ble

import android.app.Application
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.tr
import app.pulse4.physio.HrSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Propojuje [HrSource] s čistým stavovým automatem měření [HrSession]: přeposílá tep, každých 500 ms posouvá čas
 * a publikuje stav [S] pro obrazovku. Po skončení měření se spojení samo ukončí (šetří baterii pásu i telefonu).
 */
open class HrSessionController<T : HrSession<S>, S : Any>(
    private val client: HrSource,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
) {
    private val _snapshot = MutableStateFlow<S?>(null)
    val snapshot: StateFlow<S?> get() = _snapshot
    val connection: StateFlow<HrConnectionState> get() = client.state

    private var session: T? = null
    private var jobs: List<Job> = emptyList()
    private var connectStartedAtMs: Long = 0L

    fun start(device: PickedHrDevice, s: T) {
        stopJobs()
        client.close()
        session = s
        val now = clock()
        connectStartedAtMs = now
        s.start(now)
        publish()
        jobs = listOf(
            scope.launch {
                client.measurements.collect { m ->
                    s.onMeasurement(m, clock())
                    publish()
                }
            },
            scope.launch {
                client.state.collect { st ->
                    if (st is HrConnectionState.Connecting) {
                        // I druhý pokus jinou cestou má na připojení celý limit.
                        connectStartedAtMs = clock()
                        s.signal.onConnecting()
                    }
                    if (st is HrConnectionState.Connected) s.signal.onConnected(clock())
                    if (st is HrConnectionState.Disconnected || st is HrConnectionState.Failed) {
                        if (!s.finished) {
                            s.onDisconnected(clock())
                            publish()
                        }
                    }
                }
            },
            scope.launch {
                while (isActive) {
                    val tickNow = clock()
                    val st = client.state.value
                    if ((st is HrConnectionState.Connecting || st is HrConnectionState.DiscoveringServices) &&
                        tickNow - connectStartedAtMs >= connectTimeoutMs
                    ) {
                        client.failWithReason(
                            tr(
                                "Zařízení neodpovídá (${connectTimeoutMs / MS_PER_S} s). Zkontrolujte, že je pás nasazený a aktivní.",
                                "The device is not responding (${connectTimeoutMs / MS_PER_S} s). Check that the strap is on and active.",
                            ),
                        )
                    }
                    s.tick(tickNow)
                    publish()
                    delay(TICK_MS)
                }
            },
        )
        client.connect(device)
    }

    fun cancel() = update { cancel(it) }

    /** Zásah uživatele do běžícího měření. */
    protected fun update(action: T.(nowMs: Long) -> Unit) {
        session?.action(clock())
        publish()
    }

    /** Měření skončilo s tímto stavem (pro záznam v diagnostice). */
    protected open fun onFinished(snapshot: S) = Unit

    /** Smaže výsledek (po uložení nebo zahození). */
    fun reset() {
        stopJobs()
        client.close()
        session = null
        _snapshot.value = null
    }

    fun dispose() = reset()

    private fun publish() {
        val s = session ?: return
        val snap = s.snapshot(clock())
        _snapshot.value = snap
        if (s.finished) {
            stopJobs()
            onFinished(snap)
            // Při chybě spojení nechat stav Failed/Disconnected viditelný (důvod se ukazuje v UI).
            val st = client.state.value
            if (st !is HrConnectionState.Failed && st !is HrConnectionState.Disconnected) client.close()
        }
    }

    private fun stopJobs() {
        val current = jobs
        jobs = emptyList()
        current.forEach { it.cancel() }
    }

    private companion object {
        const val TICK_MS = 500L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000L
        const val MS_PER_S = 1000L
    }
}

/**
 * Po dobu měření běží služba v popředí (connectedDevice), aby měření doběhlo i se zhasnutým displejem (revize I-04).
 * Měření spouští uživatel na obrazovce, takže start služby je vždy z popředí. Konec obrazovky hlásí volající sám
 * přes [BleSessions.end].
 */
internal fun CoroutineScope.holdBleSession(app: Application, kind: BleSessions.Kind, measuring: Flow<Boolean>, onCancel: () -> Unit) = launch {
    measuring.distinctUntilChanged().collect { if (it) BleSessions.begin(app, kind, onCancel) else BleSessions.end(kind) }
}
