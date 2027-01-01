package app.pulse4.android.ble

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.android.Pulse4App
import app.pulse4.android.di.GarminWatchBeats
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.PLog
import app.pulse4.physio.HrRecovery
import app.pulse4.physio.HrRecoveryOutcome
import app.pulse4.physio.HrRecoveryPhase
import app.pulse4.physio.HrRecoveryRecord
import app.pulse4.physio.HrRecoverySession
import app.pulse4.physio.HrRecoverySnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Měření poklesu tepu po zátěži; přežije otočení displeje a výsledek uloží hned po skončení. */
class HrRecoveryViewModel(application: Application) : AndroidViewModel(application) {
    val client = HeartRateBleClient(application)
    val source = WatchFirstHrSource(client, GarminWatchBeats { (application as Pulse4App).services.garminDirect }, viewModelScope)
    val controller = HrRecoveryController(source, viewModelScope)
    private var deviceName: String? = null

    val result = observationKeeper<HrRecovery>(application, { it.atMs }) { r, zone, date -> HrRecoveryRecord.observation(r, deviceName, zone, date) }

    fun start(device: PickedHrDevice) {
        deviceName = device.name
        controller.start(device, HrRecoverySession())
    }

    fun deleteResult() {
        viewModelScope.launch { result.deleteSaved() }
    }

    fun saveResultAgain() {
        viewModelScope.launch { result.saveAgain() }
    }

    init {
        viewModelScope.launch { controller.snapshot.collect { result.onResult((it?.outcome as? HrRecoveryOutcome.Accepted)?.recovery) } }
        viewModelScope.holdBleSession(application, BleSessions.Kind.HR_RECOVERY, controller.snapshot.map { it != null && it.phase != HrRecoveryPhase.FINISHED }) { controller.cancel() }
    }

    override fun onCleared() {
        BleSessions.end(BleSessions.Kind.HR_RECOVERY)
        controller.dispose()
    }
}

class HrRecoveryController(client: HrSource, scope: CoroutineScope, clock: () -> Long = System::currentTimeMillis) :
    HrSessionController<HrRecoverySession, HrRecoverySnapshot>(client, scope, clock) {
    fun markStop() = update { markStop(it) }

    override fun onFinished(snapshot: HrRecoverySnapshot) {
        (snapshot.outcome as? HrRecoveryOutcome.Rejected)?.let { PLog.i("HrBle") { "heart rate recovery ended without a result: ${it.reason}" } }
    }
}
