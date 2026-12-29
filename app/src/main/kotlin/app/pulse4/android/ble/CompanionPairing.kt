package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.util.UUID

/** Výsledek výběru BLE zařízení ze systémového dialogu [CompanionDeviceManager]. */
data class AssociatedBleDevice(
    val address: String,
    val name: String?,
    val device: BluetoothDevice?,
    val associationId: Int?,
)

/**
 * Sdílený výběr BLE zařízení přes [CompanionDeviceManager] (používá ranní HRV i experimentální Garmin BLE):
 * systémový dialog sám vyhledá zařízení, takže aplikace nepotřebuje oprávnění k poloze ani `BLUETOOTH_SCAN`.
 */
object CompanionPairing {
    fun isSupported(ctx: Context): Boolean =
        ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) &&
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    fun request(serviceUuid: UUID?, single: Boolean = false): AssociationRequest {
        val filter = BluetoothLeDeviceFilter.Builder().apply {
            if (serviceUuid != null) setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceUuid)).build())
        }.build()
        return AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(single).build()
    }

    /** Přidružení už spárovaných hodinek: Android se zeptá jen na souhlas, nic nehledá a párování nemění. */
    fun requestBonded(address: String): AssociationRequest =
        AssociationRequest.Builder().addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(address).build()).setSingleDevice(true).build()

    /** Umí telefon budit aplikaci podle přítomnosti přidruženého zařízení? (Android 12 a novější) */
    fun canObservePresence(ctx: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isSupported(ctx)

    /**
     * Zapne nebo vypne buzení aplikace podle přítomnosti zařízení ([android.companion.CompanionDeviceService]).
     * @return povedlo se? `false` i tehdy, když přidružení chybí (uživatel ho mohl zrušit v nastavení telefonu).
     */
    @Suppress("DEPRECATION") // varianta s adresou funguje od Androidu 12 do nejnovějšího; nová je až od Androidu 16
    fun observePresence(ctx: Context, address: String?, on: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || address == null) return false
        val cdm = ctx.getSystemService(CompanionDeviceManager::class.java) ?: return false
        return runCatchingCancellable {
            val known = cdm.associations.any { it.equals(address, ignoreCase = true) }
            if (known) {
                if (on) cdm.startObservingDevicePresence(address) else cdm.stopObservingDevicePresence(address)
            }
            known
        }.onFailure { PLog.w("CompanionPairing", it) { "presence observing (on=$on) failed" } }.getOrDefault(false)
    }

    /** Spustí výběr; [onChooser] a [onError] se vždy volají na hlavním vlákně (UI). */
    fun associate(ctx: Context, request: AssociationRequest, onChooser: (IntentSender) -> Unit, onError: (String) -> Unit) {
        val cdm = ctx.getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null || !isSupported(ctx)) {
            onError(tr("Zařízení nepodporuje výběr Bluetooth zařízení (Companion Device).", "This device does not support choosing a Bluetooth device (Companion Device)."))
            return
        }
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = onChooser(intentSender)

            @Deprecated("Android 12L a starší")
            override fun onDeviceFound(intentSender: IntentSender) = onChooser(intentSender)

            override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: tr("Výběr zařízení selhal.", "Choosing the device failed."))
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.associate(request, ContextCompat.getMainExecutor(ctx), callback)
            } else {
                @Suppress("DEPRECATION")
                cdm.associate(request, callback, Handler(Looper.getMainLooper()))
            }
        } catch (e: IllegalStateException) {
            onError(e.message ?: tr("Výběr zařízení selhal.", "Choosing the device failed."))
        }
    }

    /** Z výsledku systémového dialogu vytáhne vybrané BLE zařízení včetně názvu a ID asociace. */
    @SuppressLint("MissingPermission")
    @Suppress("ReturnCount")
    fun parseResult(data: Intent?): AssociatedBleDevice? {
        data ?: return null
        val extraDevice: android.os.Parcelable? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE, android.os.Parcelable::class.java)
        } else {
            @Suppress("DEPRECATION")
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE)
        }
        val scan = extraDevice as? ScanResult
        val info: AssociationInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
        } else {
            null
        }
        val device: BluetoothDevice? = scan?.device
            ?: (extraDevice as? BluetoothDevice)
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                info?.associatedDevice?.bleDevice?.device
            } else {
                null
            }
        val address = device?.address
            ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info?.deviceMacAddress?.toString()?.uppercase() else null)
            ?: return null
        val name = scan?.scanRecord?.deviceName
            ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info?.displayName?.toString() else null)
            ?: runCatchingCancellable { device?.name }.getOrNull()
        val associationId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info?.id else null
        return AssociatedBleDevice(address, name, device, associationId)
    }

    /** Zruší přidružení (uživatel „zapomene“ zařízení). */
    fun disassociate(ctx: Context, address: String?, associationId: Int? = null) {
        val cdm = ctx.getSystemService(CompanionDeviceManager::class.java) ?: return
        runCatchingCancellable {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && associationId != null) {
                cdm.disassociate(associationId)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && address != null) {
                cdm.myAssociations.filter { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }.forEach { cdm.disassociate(it.id) }
            } else if (address != null) {
                @Suppress("DEPRECATION")
                cdm.disassociate(address)
            }
        }
    }
}
