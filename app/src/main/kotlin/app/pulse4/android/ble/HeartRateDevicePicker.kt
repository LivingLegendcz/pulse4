package app.pulse4.android.ble

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.IntentSender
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
 * Výběr zařízení Heart Rate profilu (0x180D) nad sdíleným [CompanionPairing] (CompanionDeviceManager).
 */
object HeartRateDevicePicker {

    fun isSupported(context: Context): Boolean = CompanionPairing.isSupported(context)

    /** Oprávnění potřebné k připojení (Android 12+). Na starších verzích stačí BLUETOOTH z manifestu. */
    fun connectPermission(): String? = BlePermissions.runtime.firstOrNull()

    fun hasConnectPermission(context: Context): Boolean = BlePermissions.granted(context)

    /**
     * Spustí vyhledání. [onChooser] dostane IntentSender systémového dialogu, který volající spustí
     * přes `StartIntentSenderForResult`; výsledek zpracuje [parseResult].
     * @param anyDevice `true` vypne filtr služby 0x180D (některé hodinky ji neinzerují v reklamě).
     */
    fun request(
        context: Context,
        anyDevice: Boolean,
        @Suppress("UNUSED_PARAMETER") executor: Executor,
        onChooser: (IntentSender) -> Unit,
        onError: (String) -> Unit,
    ) {
        val req = CompanionPairing.request(if (anyDevice) null else HeartRateGatt.SERVICE, single = false)
        CompanionPairing.associate(context, req, onChooser, onError)
    }

    fun parseResult(data: Intent?): PickedHrDevice? =
        CompanionPairing.parseResult(data)?.let { PickedHrDevice(it.address, it.name, it.device, it.associationId) }

    /** Zruší asociaci se zařízením (best effort; neznámá asociace se ignoruje). */
    fun forget(context: Context, address: String?, associationId: Int?) {
        CompanionPairing.disassociate(context, address, associationId)
    }
}
