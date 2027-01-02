package app.pulse4.android.ble

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.android.Pulse4App
import app.pulse4.android.data.toRow
import app.pulse4.android.di.GarminWatchBeats
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.physio.BreathingConfig
import app.pulse4.physio.BreathingOutcome
import app.pulse4.physio.BreathingPhase
import app.pulse4.physio.BreathingRecord
import app.pulse4.physio.BreathingResult
import app.pulse4.physio.BreathingSession
import app.pulse4.physio.BreathingSnapshot
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Drží dechové cvičení přes otočení displeje. Výsledek se uloží hned po skončení, nalezené tempo se rovnou nastaví. */
class BreathingViewModel(application: Application) : AndroidViewModel(application) {
    val client = HeartRateBleClient(application)
    val source = WatchFirstHrSource(client, GarminWatchBeats { services().garminDirect }, viewModelScope)
    val controller = BreathingController(source, viewModelScope)
    private var deviceName: String? = null

    private fun services() = (getApplication<Application>() as Pulse4App).services

    val result = MorningHrvResultKeeper(
        record = { done: BreathingResult ->
            val zone = runCatchingCancellable { ZoneId.of(services().settings.zoneId) }.getOrDefault(ZoneId.systemDefault())
            BreathingRecord.observation(done, System.currentTimeMillis() - SystemClock.elapsedRealtime(), deviceName, zone.id) { startUtcMs ->
                Instant.ofEpochMilli(startUtcMs).atZone(zone).toLocalDate().toString()
            }
        },
        save = { obs -> withContext(Dispatchers.IO) { services().db.observations().upsert(listOf(obs.toRow())) } },
        delete = { id -> withContext(Dispatchers.IO) { services().db.observations().markDeleted(listOf(id)) } },
    )

    fun start(device: PickedHrDevice, config: BreathingConfig) {
        deviceName = device.name
        controller.start(device, BreathingSession(config))
    }

    fun deleteResult() {
        viewModelScope.launch { result.deleteSaved() }
    }

    fun saveResultAgain() {
        viewModelScope.launch { result.saveAgain() }
    }

    init {
        viewModelScope.launch { controller.snapshot.collect { result.onResult((it?.outcome as? BreathingOutcome.Done)?.result) } }
        viewModelScope.holdBleSession(application, BleSessions.Kind.BREATHING, controller.snapshot.map { it != null && it.phase != BreathingPhase.FINISHED }) {
            controller.cancel()
        }
    }

    override fun onCleared() {
        BleSessions.end(BleSessions.Kind.BREATHING)
        controller.dispose()
    }
}

/** Dechové cvičení nad živým tepem. Hodiny jsou stejné jako u času příchodu úderů, aby vedení a tep ležely na jedné ose. */
class BreathingController(client: HrSource, scope: CoroutineScope, clock: () -> Long = SystemClock::elapsedRealtime) :
    HrSessionController<BreathingSession, BreathingSnapshot>(client, scope, clock) {
    fun skipRest() = update { skipRest(it) }

    fun finishEarly() = update { finishEarly(it) }

    override fun onFinished(snapshot: BreathingSnapshot) {
        val text = when (val outcome = snapshot.outcome) {
            is BreathingOutcome.Failed -> "without a result: ${outcome.reason}"
            is BreathingOutcome.Done -> "stages " + outcome.result.stages.joinToString { s ->
                "${s.rate}=" + (s.response?.let { "%.1f/%.2f@%.1f".format(java.util.Locale.ROOT, it.swingBpm, it.follow, it.measuredRate) } ?: "-")
            }
            null -> return
        }
        PLog.i("HrBle") { "breathing ended, $text" }
    }
}
