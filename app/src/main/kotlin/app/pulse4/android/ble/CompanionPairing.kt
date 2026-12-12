package app.pulse4.android.ble

import app.pulse4.domain.runCatchingCancellable
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Výběr zařízení přes CompanionDeviceManager: systémový dialog sám vyhledá zařízení s danou službou, takže
 * aplikace nepotřebuje oprávnění k poloze ani BLUETOOTH_SCAN a smí se k zařízení připojovat i na pozadí.
 */
object CompanionPairing {
    fun request(serviceUuid: UUID, single: Boolean = false): AssociationRequest {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(android.bluetooth.le.ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceUuid)).build())
            .build()
        return AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(single).build()
    }

    /** Spustí výběr; [onChooser] dostane IntentSender pro systémový dialog (spouští se přes ActivityResult). */
    fun associate(ctx: Context, request: AssociationRequest, onChooser: (IntentSender) -> Unit, onError: (String) -> Unit) {
        val cdm = ctx.getSystemService(CompanionDeviceManager::class.java) ?: return onError("Zařízení nepodporuje párování doprovodných zařízení")
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = onChooser(intentSender)

            @Deprecated("Android 12L a starší")
            override fun onDeviceFound(intentSender: IntentSender) = onChooser(intentSender)

            override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "Párování selhalo")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cdm.associate(request, Executor { it.run() }, callback)
        } else {
            @Suppress("DEPRECATION")
            cdm.associate(request, callback, Handler(Looper.getMainLooper()))
        }
    }

    /** Z výsledku systémového dialogu vytáhne vybrané BLE zařízení. */
    @Suppress("ReturnCount")
    fun deviceFrom(data: Intent?): BluetoothDevice? {
        data ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
                ?.associatedDevice?.bleDevice?.device?.let { return it }
        }
        @Suppress("DEPRECATION")
        return when (val extra = data.getParcelableExtra<android.os.Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)) {
            is ScanResult -> extra.device
            is BluetoothDevice -> extra
            else -> null
        }
    }

    /** Zruší přidružení (uživatel „zapomene“ hodinky). */
    fun disassociate(ctx: Context, address: String) {
        val cdm = ctx.getSystemService(CompanionDeviceManager::class.java) ?: return
        runCatchingCancellable {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.filter { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }.forEach { cdm.disassociate(it.id) }
            } else {
                @Suppress("DEPRECATION")
                cdm.disassociate(address)
            }
        }
    }
}
