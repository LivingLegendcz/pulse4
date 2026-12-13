package app.pulse4.android.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.physio.HeartRateGatt
import java.util.concurrent.Executor

/** Zařízení vybrané uživatelem v systémovém dialogu. */
data class PickedHrDevice(
    val address: String,
    val name: String?,
    /** Objekt z výsledku výběru (zná i typ adresy), použije se pro první připojení. */
    val device: BluetoothDevice?,
    /** ID asociace CompanionDeviceManageru (Android 13+), kvůli pozdějšímu zrušení. */
    val associationId: Int?,
)

/**
 * Výběr zařízení přes [CompanionDeviceManager]: systém sám vyhledá zařízení se službou Heart Rate
 * (0x180D) a ukáže dialog, aplikace tak nepotřebuje oprávnění k poloze ani BLUETOOTH_SCAN.
 * Je to i cesta, kterou Google Play doporučuje pro párování příslušenství.
 */
object HeartRateDevicePicker {

    fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    /** Oprávnění potřebné k připojení (Android 12+). Na starších verzích stačí BLUETOOTH z manifestu. */
    fun connectPermission(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT else null

    fun hasConnectPermission(context: Context): Boolean =
        connectPermission()?.let { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED } ?: true

    /**
     * Spustí vyhledání. [onChooser] dostane IntentSender systémového dialogu, který volající spustí
     * přes `StartIntentSenderForResult`; výsledek zpracuje [parseResult].
     * @param anyDevice `true` vypne filtr služby 0x180D (některé hodinky ji neinzerují v reklamě).
     */
    fun request(
        context: Context,
        anyDevice: Boolean,
        executor: Executor,
        onChooser: (IntentSender) -> Unit,
        onError: (String) -> Unit,
    ) {
        val cdm = context.getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null || !isSupported(context)) {
            onError("Telefon nepodporuje výběr Bluetooth zařízení (Companion Device).")
            return
        }
        val filter = BluetoothLeDeviceFilter.Builder().apply {
            if (!anyDevice) setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(HeartRateGatt.SERVICE)).build())
        }.build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(false)
            .build()
        val callback = object : CompanionDeviceManager.Callback() {
            @Deprecated("Android 12 a starší")
            override fun onDeviceFound(intentSender: IntentSender) = onChooser(intentSender)
            override fun onAssociationPending(intentSender: IntentSender) = onChooser(intentSender)
            override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "Výběr zařízení selhal.")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.associate(request, executor, callback)
            } else {
                @Suppress("DEPRECATION")
                cdm.associate(request, callback, null)
            }
        } catch (e: IllegalStateException) {
            onError(e.message ?: "Výběr zařízení selhal.")
        }
    }

    @SuppressLint("MissingPermission")
    fun parseResult(data: Intent?): PickedHrDevice? {
        if (data == null) return null
        val scan: ScanResult? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE, ScanResult::class.java)
        } else {
            @Suppress("DEPRECATION")
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE)
        }
        val info: AssociationInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
        } else {
            null
        }
        val device = scan?.device
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) info?.associatedDevice?.bleDevice?.device else null
        val address = device?.address
            ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info?.deviceMacAddress?.toString()?.uppercase() else null)
            ?: return null
        val name = scan?.scanRecord?.deviceName
            ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info?.displayName?.toString() else null)
            ?: runCatchingCancellable { device?.name }.getOrNull()
        val associationId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info?.id else null
        return PickedHrDevice(address, name, device, associationId)
    }

    /** Zruší asociaci se zařízením (best effort; neznámá asociace se ignoruje). */
    fun forget(context: Context, address: String?, associationId: Int?) {
        val cdm = context.getSystemService(CompanionDeviceManager::class.java) ?: return
        runCatchingCancellable {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && associationId != null) {
                cdm.disassociate(associationId)
            } else if (address != null) {
                @Suppress("DEPRECATION")
                cdm.disassociate(address)
            }
        }
    }
}
