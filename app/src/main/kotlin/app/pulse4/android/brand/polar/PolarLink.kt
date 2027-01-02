package app.pulse4.android.brand.polar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Environment
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandSource
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import com.polar.androidcommunications.api.ble.model.DisInfo
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApi.PolarBleSdkFeature
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.PolarBleDisconnectInfo
import com.polar.sdk.api.PolarBleRecoveryAction
import com.polar.sdk.api.PolarBleSdkOptions
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarHealthThermometerData
import com.polar.sdk.api.model.PolarSpo2TestData
import com.polar.sdk.api.model.activity.Polar247HrSamplesData
import com.polar.sdk.api.model.activity.PolarDailySummaryData
import com.polar.sdk.api.model.activity.PolarStepsData
import com.polar.sdk.api.model.sleep.PolarNightlyRechargeData
import com.polar.sdk.api.model.sleep.PolarSleepFetchResult
import com.polar.sdk.api.model.trainingsession.PolarTrainingSession
import com.polar.sdk.api.model.trainingsession.PolarTrainingSessionReference
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Co hodinky podle knihovny umějí vydat. */
internal enum class PolarFeature(val sdk: PolarBleSdkFeature) {
    ACTIVITY(PolarBleSdkFeature.FEATURE_POLAR_ACTIVITY_DATA),
    SLEEP(PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA),
    SPO2(PolarBleSdkFeature.FEATURE_POLAR_SPO2_TEST_DATA),
    TRAINING(PolarBleSdkFeature.FEATURE_POLAR_TRAINING_DATA),
}

/** Otevřené spojení. Jen čtení: knihovna umí i mazat, tady se to nenabízí. Volání se nesmějí překrývat. */
internal interface PolarWatch {
    val features: Set<PolarFeature>
    val batteryPercent: Int?

    /** Hodinky zapíšou rozpracovaný den do souborů; `false` = teď nemohou, typicky při tréninku. */
    suspend fun startSync(): Boolean
    suspend fun endSync()
    suspend fun summaries(from: LocalDate, to: LocalDate): List<PolarDailySummaryData>
    suspend fun steps(from: LocalDate, to: LocalDate): List<PolarStepsData>
    suspend fun heartRate(day: LocalDate): List<Polar247HrSamplesData>
    suspend fun sleep(from: LocalDate, to: LocalDate): List<PolarSleepFetchResult>
    suspend fun recharge(from: LocalDate, to: LocalDate): List<PolarNightlyRechargeData>
    suspend fun spo2(from: LocalDate, to: LocalDate): List<PolarSpo2TestData>
    suspend fun trainings(from: LocalDate, to: LocalDate): List<PolarTrainingSessionReference>
    suspend fun training(reference: PolarTrainingSessionReference): PolarTrainingSession
}

internal interface PolarLink {
    suspend fun nearby(): List<BrandSource>
    suspend fun opened(source: BrandSource, interactive: Boolean, block: suspend (PolarWatch) -> Unit)
}

/** Spojení přes oficiální knihovnu Polaru. Na proces smí být jediná, proto žije jen po dobu jednoho hledání nebo čtení. */
@SuppressLint("MissingPermission") // oprávnění ověřuje BrandSourceService
internal class SdkPolarLink(private val context: Context) : PolarLink {
    override suspend fun nearby(): List<BrandSource> = withApi { api ->
        val found = LinkedHashMap<String, PolarDeviceInfo>()
        withTimeoutOrNull(SEARCH_MS) { api.searchForDevice(NAME).collect { found[it.deviceId] = it } }
        PLog.i(TAG) { "nearby: ${found.size}, with files: ${found.values.count { it.hasSAGRFCFileSystem }}" }
        // Hrudní pásy a pažní snímače téže značky tu čím číst nemají.
        found.values.filter { it.hasSAGRFCFileSystem }.sortedByDescending { it.rssi }.map { BrandSource(it.deviceId, it.name) }
    }

    override suspend fun opened(source: BrandSource, interactive: Boolean, block: suspend (PolarWatch) -> Unit) {
        // Nové párování by na pozadí ukázalo nečekaný dotaz.
        if (!interactive && !isBonded(source.id)) throw BrandException(BrandProblem.SIGN_IN, "not bonded")
        withApi { api ->
            val events = Events(source.id)
            api.setApiCallback(events)
            try {
                api.connectToDevice(source.id)
                withTimeoutOrNull(if (interactive) CONNECT_MS else CONNECT_BACKGROUND_MS) { events.connected.await() }
                    ?: throw BrandException(BrandProblem.NOT_FOUND, "no connection")
                // Při prvním spojení se tu čeká i na potvrzení párování na telefonu a hodinkách.
                val ready = withTimeoutOrNull(READY_MS) { events.ready.await() } ?: throw BrandException(BrandProblem.SIGN_IN, "services not ready")
                if (PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER !in ready) {
                    throw BrandException(if (isBonded(source.id)) BrandProblem.UNSUPPORTED else BrandProblem.SIGN_IN, "file transfer not ready")
                }
                block(SdkPolarWatch(api, source.id, PolarFeature.entries.filterTo(HashSet()) { it.sdk in ready }))
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                throw events.problem()?.let { BrandException(it, "disconnected: ${events.lost?.reason}", e) } ?: e
            } finally {
                withContext(NonCancellable) {
                    runCatchingCancellable { api.disconnectFromDevice(source.id) }
                    delay(CLOSE_MS) // ať se spojení zavře dřív než knihovna
                }
            }
        }
    }

    private suspend fun <T> withApi(block: suspend (PolarBleApi) -> T): T = withContext(Dispatchers.Main) {
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = PolarBleApiDefaultImpl.defaultImplementation(context.applicationContext, FEATURES, options)
        try {
            api.setAutomaticReconnection(false)
            withContext(Dispatchers.IO) { block(api) }
        } finally {
            api.shutDown()
            withContext(NonCancellable + Dispatchers.IO) { runCatchingCancellable { removeCapabilityCopy() } }
        }
    }

    /** Knihovna si do sdílených Dokumentů ukládá seznam modelů. Smazat jde jen vlastní kopie, cizí Android nevydá. */
    private fun removeCapabilityCopy() {
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "PolarConfig")
        File(folder, "polar_device_capabilities.json").delete()
        if (folder.list()?.isEmpty() == true) folder.delete()
    }

    /** Hodinky v názvu nesou své číslo, adresa se může měnit. */
    private fun isBonded(id: String): Boolean = runCatchingCancellable {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            .any { it.bondState == BluetoothDevice.BOND_BONDED && it.name.orEmpty().endsWith(id, ignoreCase = true) }
    }.getOrDefault(false)

    private class Events(private val id: String) : PolarBleApiCallback() {
        val connected = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<List<PolarBleSdkFeature>>()

        @Volatile
        var lost: PolarBleDisconnectInfo? = null

        override fun disInformationReceived(identifier: String, disInfo: DisInfo) = Unit

        override fun htsNotificationReceived(identifier: String, data: PolarHealthThermometerData) = Unit

        override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
            if (polarDeviceInfo.deviceId == id) connected.complete(Unit)
        }

        override fun bleSdkFeaturesReadiness(identifier: String, ready: List<PolarBleSdkFeature>, unavailable: List<PolarBleSdkFeature>) {
            if (identifier == id) this.ready.complete(ready)
        }

        override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo, info: PolarBleDisconnectInfo) {
            if (polarDeviceInfo.deviceId != id) return
            lost = info
            val failure = BrandException(problem() ?: BrandProblem.FAILED, "disconnected: ${info.reason}")
            connected.completeExceptionally(failure)
            ready.completeExceptionally(failure)
        }

        fun problem(): BrandProblem? = when (lost?.recoveryAction) {
            PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN, PolarBleRecoveryAction.RETRY_PAIRING -> BrandProblem.SIGN_IN
            else -> null
        }
    }

    private companion object {
        const val TAG = "PolarWatch"
        const val NAME = "Polar"
        const val SEARCH_MS = 8_000L
        const val CONNECT_MS = 45_000L
        const val CONNECT_BACKGROUND_MS = 25_000L
        const val READY_MS = 60_000L
        const val CLOSE_MS = 500L
        val FEATURES = setOf(
            PolarBleSdkFeature.FEATURE_BATTERY_INFO, PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER, PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL,
        ) + PolarFeature.entries.map { it.sdk }
    }
}

private class SdkPolarWatch(private val api: PolarBleApi, private val id: String, override val features: Set<PolarFeature>) : PolarWatch {
    override val batteryPercent: Int? get() = api.getBatteryLevel(id).takeIf { it in 0..100 }
    override suspend fun startSync() = api.sendInitializationAndStartSyncNotifications(id)
    override suspend fun endSync() = api.sendTerminateAndStopSyncNotifications(id)
    override suspend fun summaries(from: LocalDate, to: LocalDate) = api.getDailySummaryData(id, from, to)
    override suspend fun steps(from: LocalDate, to: LocalDate) = api.getSteps(id, from, to)
    override suspend fun heartRate(day: LocalDate) = api.get247HrSamples(id, day, day)
    override suspend fun sleep(from: LocalDate, to: LocalDate) = api.getSleepResults(id, from, to)
    override suspend fun recharge(from: LocalDate, to: LocalDate) = api.getNightlyRecharge(id, from, to)
    override suspend fun spo2(from: LocalDate, to: LocalDate) = api.getSpo2TestData(id, from, to)
    override suspend fun trainings(from: LocalDate, to: LocalDate) = api.getTrainingSessionReferences(id, from, to).toList()
    override suspend fun training(reference: PolarTrainingSessionReference) = api.getTrainingSession(id, reference)
}
