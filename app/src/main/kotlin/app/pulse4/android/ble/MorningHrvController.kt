package app.pulse4.android.ble

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.android.data.toRow
import app.pulse4.android.di.GarminWatchBeats
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.physio.MorningHrvConfig
import app.pulse4.physio.MorningHrvOutcome
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.physio.MorningHrvSession
import app.pulse4.physio.MorningHrvSnapshot
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Drží [HeartRateBleClient] a [MorningHrvController] přes změnu konfigurace (otočení displeje),
 * aby rozběhnuté ranní měření nespadlo. Při odchodu z obrazovky [onCleared] spojení ukončí.
 * Přijatý výsledek uloží [result] hned po vyhodnocení (H2-V02), takže ho odchod z obrazovky nezahodí.
 */
class MorningHrvViewModel(application: Application) : AndroidViewModel(application) {
    val client = HeartRateBleClient(application)
    val source = WatchFirstHrSource(client, GarminWatchBeats { services().garminDirect }, viewModelScope)
    val controller = MorningHrvController(source, viewModelScope)

    /** Název zařízení posledního spuštěného měření (do původu uloženého záznamu). */
    private var deviceName: String? = null

    private fun services() = (getApplication<Application>() as app.pulse4.android.Pulse4App).services

    val result = MorningHrvResultKeeper(
        record = { accepted: MorningHrvOutcome.Accepted ->
            val zone = runCatchingCancellable { ZoneId.of(services().settings.zoneId) }.getOrDefault(ZoneId.systemDefault())
            val localDate = Instant.ofEpochMilli(accepted.startUtcMs).atZone(zone).toLocalDate().toString()
            MorningHrvRecord.observation(accepted, deviceName, zone.id, localDate)
        },
        save = { obs -> withContext(Dispatchers.IO) { services().db.observations().upsert(listOf(obs.toRow())) } },
        delete = { id -> withContext(Dispatchers.IO) { services().db.observations().markDeleted(listOf(id)) } },
    )

    fun start(device: PickedHrDevice, config: MorningHrvConfig) {
        deviceName = device.name
        controller.start(device, config)
    }

    fun deleteResult() {
        viewModelScope.launch { result.deleteSaved() }
    }

    fun saveResultAgain() {
        viewModelScope.launch { result.saveAgain() }
    }

    init {
        viewModelScope.launch { controller.snapshot.collect { result.onSnapshot(it) } }
        viewModelScope.holdBleSession(application, BleSessions.Kind.MORNING_HRV, controller.snapshot.map { it != null && it.phase != MorningHrvPhase.FINISHED }) { controller.cancel() }
    }

    override fun onCleared() {
        BleSessions.end(BleSessions.Kind.MORNING_HRV)
        controller.dispose()
    }
}

/** Ranní měření HRV; průběh řídí [MorningHrvSession]. */
class MorningHrvController(client: HrSource, scope: CoroutineScope, clock: () -> Long = System::currentTimeMillis) :
    HrSessionController<MorningHrvSession, MorningHrvSnapshot>(client, scope, clock) {
    fun start(device: PickedHrDevice, config: MorningHrvConfig) = start(device, MorningHrvSession(config))

    fun finishEarly() = update { finishEarly(it) }

    override fun onFinished(snapshot: MorningHrvSnapshot) {
        (snapshot.outcome as? MorningHrvOutcome.Rejected)?.let { PLog.i("HrBle") { "morning HRV ended without a result: ${it.reason}" } }
    }
}
