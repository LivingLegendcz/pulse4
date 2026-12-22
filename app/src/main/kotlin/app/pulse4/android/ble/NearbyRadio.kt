package app.pulse4.android.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import app.pulse4.android.reticulum.NearbyChannel
import app.pulse4.android.reticulum.NearbyLink
import app.pulse4.android.reticulum.RnsCrypto
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Co telefon při předání vysílá: verze, jestli umí sám hledat, číslo L2CAP kanálu a náhodné číslo relace. Nic z toho
 * není trvalé: číslo relace i adresa Bluetooth jsou při každém předání jiné, takže podle nich nejde nikoho sledovat.
 */
data class NearbyAdvert(val canScan: Boolean, val psm: Int, val token: String) {
    fun encode(): ByteArray =
        byteArrayOf(VERSION, if (canScan) FLAG_CAN_SCAN else 0, (psm shr BYTE_BITS).toByte(), psm.toByte()) + RnsCrypto.hexToBytes(token)

    companion object {
        const val VERSION: Byte = 1
        private const val FLAG_CAN_SCAN: Byte = 1
        private const val BYTE_BITS = 8
        private const val HEADER_BYTES = 4

        fun decode(data: ByteArray?): NearbyAdvert? {
            if (data == null || data.size != HEADER_BYTES + NearbyLink.TOKEN_BYTES || data[0] != VERSION) return null
            val psm = ((data[2].toInt() and 0xFF) shl BYTE_BITS) or (data[3].toInt() and 0xFF)
            if (psm == 0) return null
            return NearbyAdvert((data[1].toInt() and 1) != 0, psm, RnsCrypto.bytesToHex(data.copyOfRange(HEADER_BYTES, data.size)))
        }
    }
}

enum class NearbyRadioError { BLUETOOTH_OFF, NOT_SUPPORTED, PERMISSION, FAILED }

/** Rádiová část předání oddělená kvůli testům bez Bluetooth. */
interface NearbyRadio {
    /** Nalezený telefon; [connect] blokuje a při neúspěchu vyhodí [IOException]. */
    class Peer(val advert: NearbyAdvert, val connect: () -> NearbyChannel)

    interface Listener {
        fun onPeerSeen(peer: Peer)
        fun onIncoming(channel: NearbyChannel)
        fun onError(error: NearbyRadioError)
    }

    /** Umí tento telefon sám hledat? (Android 12+; starší verze by k tomu chtěly oprávnění k poloze) */
    val canScan: Boolean

    /** Vidí nás ostatní? Některé telefony vysílat neumějí a musí se připojovat samy. */
    val isVisible: Boolean

    fun start(token: String, listener: Listener)

    /** Během přenosu se nehledá: rádio má jen jedno a hledání by přenos zpomalilo. */
    fun pauseDiscovery()
    fun resumeDiscovery()
    fun stop()
}

object NearbyBluetooth {
    /** Náhodně zvolené UUID služby „předání Pulse4“. */
    val SERVICE: UUID = UUID.fromString("7a5e1c94-3b0d-4f6e-9c27-50f1d2b84e63")

    /** L2CAP kanály má Android od verze 10. */
    fun isSupported(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    /** Android 12+: jedna otázka „Zařízení v okolí“ pro všechna tři. Starší verze se neptají. */
    val permissions: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        emptyArray()
    }

    fun granted(ctx: Context): Boolean = permissions.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

    fun isEnabled(ctx: Context): Boolean =
        runCatchingCancellable { ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true }.getOrDefault(false)

    internal fun scanFilter(): ScanFilter =
        ScanFilter.Builder().setServiceData(ParcelUuid(SERVICE), byteArrayOf(NearbyAdvert.VERSION), byteArrayOf(-1)).build()

    /** Android 10 a 11: hledá za nás systémový dialog, takže aplikace nepotřebuje polohu. */
    fun chooserRequest(): AssociationRequest = AssociationRequest.Builder()
        .addDeviceFilter(BluetoothLeDeviceFilter.Builder().setScanFilter(scanFilter()).build())
        .build()

    /** Telefon vybraný v systémovém dialogu. Přidružení se hned zruší: jde o jedno předání, ne o doprovodné zařízení. */
    fun peerFromChooser(ctx: Context, data: Intent?): NearbyRadio.Peer? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        @Suppress("DEPRECATION")
        val scan = data?.getParcelableExtra<android.os.Parcelable>(CompanionDeviceManager.EXTRA_DEVICE) as? ScanResult ?: return null
        CompanionPairing.disassociate(ctx, scan.device.address)
        return peerOf(scan)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    internal fun peerOf(result: ScanResult): NearbyRadio.Peer? {
        val advert = NearbyAdvert.decode(result.scanRecord?.getServiceData(ParcelUuid(SERVICE))) ?: return null
        val device = result.device ?: return null
        return NearbyRadio.Peer(advert) { connect(device, advert.psm) }
    }

    /**
     * Spojení bez systémového párování („insecure“): nevyžaduje potvrzovat kód a nenechá v telefonu cizí zařízení.
     * Ověření a šifrování zajišťuje [NearbyLink] a obálky E2EE.
     */
    @SuppressLint("MissingPermission") // relace se spouští až po udělení oprávnění; bez něj SecurityException -> IOException
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun connect(device: BluetoothDevice, psm: Int): NearbyChannel {
        val socket = try {
            device.createInsecureL2capChannel(psm)
        } catch (e: SecurityException) {
            throw IOException("Bluetooth permission missing", e)
        }
        // Čekání na telefon, který mezitím odešel, by jinak mohlo trvat i půl minuty.
        val guard = thread(name = "pulse4-nearby-connect-guard", isDaemon = true) {
            try {
                Thread.sleep(CONNECT_TIMEOUT_MS)
                runCatchingCancellable { socket.close() }
            } catch (_: InterruptedException) {
                // Spojeno včas.
            }
        }
        try {
            socket.connect()
        } catch (e: SecurityException) {
            runCatchingCancellable { socket.close() }
            throw IOException("Bluetooth permission missing", e)
        } catch (e: IOException) {
            runCatchingCancellable { socket.close() }
            throw e
        } finally {
            guard.interrupt()
        }
        return channelOf(socket)
    }

    internal fun channelOf(socket: BluetoothSocket): NearbyChannel =
        NearbyChannel(socket.inputStream, PacketOutputStream(socket.outputStream, socket.maxTransmitPacketSize)) { socket.close() }

    private const val CONNECT_TIMEOUT_MS = 12_000L
}

/** Zápis po částech, které se vejdou do jednoho L2CAP paketu (větší zápis některé telefony odmítnou). */
internal class PacketOutputStream(private val out: OutputStream, maxPacket: Int) : OutputStream() {
    private val chunk = if (maxPacket > 0) maxPacket else DEFAULT_PACKET

    override fun write(b: Int) = out.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) {
        var pos = off
        val end = off + len
        while (pos < end) {
            val n = minOf(chunk, end - pos)
            out.write(b, pos, n)
            pos += n
        }
    }

    override fun flush() = out.flush()
    override fun close() = out.close()

    private companion object {
        const val DEFAULT_PACKET = 512
    }
}

/** [NearbyRadio] nad Bluetooth LE: ohlášení a hledání po dobu otevřené obrazovky, data přes L2CAP kanál. */
@SuppressLint("MissingPermission") // start() oprávnění ověří; ztráta za běhu skončí chybou relace
@RequiresApi(Build.VERSION_CODES.Q)
class BluetoothNearbyRadio(context: Context) : NearbyRadio {
    private val ctx = context.applicationContext
    private val adapter get() = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private var server: BluetoothServerSocket? = null
    private var advert: NearbyAdvert? = null
    private var listener: NearbyRadio.Listener? = null
    private var discovering = false

    @Volatile
    override var isVisible: Boolean = false
        private set

    override val canScan: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isVisible = true
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) return
            PLog.w(TAG) { "Ohlášení přes Bluetooth selhalo ($errorCode)" }
            isVisible = false
            // Telefon, který nevysílá ani nehledá, nikdo nenajde.
            if (!canScan) listener?.onError(NearbyRadioError.NOT_SUPPORTED)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            NearbyBluetooth.peerOf(result)?.let { listener?.onPeerSeen(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            if (errorCode == SCAN_FAILED_ALREADY_STARTED) return
            PLog.w(TAG) { "Hledání přes Bluetooth selhalo ($errorCode)" }
            if (!isVisible) listener?.onError(NearbyRadioError.FAILED)
        }
    }

    @Synchronized
    override fun start(token: String, listener: NearbyRadio.Listener) {
        stop()
        val bt = adapter
        val problem = when {
            bt == null || !NearbyBluetooth.isSupported(ctx) -> NearbyRadioError.NOT_SUPPORTED
            !NearbyBluetooth.granted(ctx) -> NearbyRadioError.PERMISSION
            !bt.isEnabled -> NearbyRadioError.BLUETOOTH_OFF
            else -> null
        }
        if (bt == null || problem != null) {
            listener.onError(problem ?: NearbyRadioError.NOT_SUPPORTED)
            return
        }
        this.listener = listener
        try {
            val socket = bt.listenUsingInsecureL2capChannel()
            server = socket
            advert = NearbyAdvert(canScan, socket.psm, token)
            thread(name = "pulse4-nearby-accept", isDaemon = true) { acceptLoop(socket, listener) }
            resumeDiscovery()
        } catch (e: IOException) {
            failStart(listener, e, NearbyRadioError.FAILED)
        } catch (e: SecurityException) {
            failStart(listener, e, NearbyRadioError.PERMISSION)
        }
    }

    private fun failStart(listener: NearbyRadio.Listener, cause: Exception, error: NearbyRadioError) {
        PLog.w(TAG, cause) { "Předání přes Bluetooth nejde spustit" }
        stop()
        listener.onError(error)
    }

    private fun acceptLoop(socket: BluetoothServerSocket, listener: NearbyRadio.Listener) {
        while (true) {
            val incoming = try {
                socket.accept()
            } catch (_: IOException) {
                return // stop() zavřel server
            }
            listener.onIncoming(NearbyBluetooth.channelOf(incoming))
        }
    }

    @Synchronized
    override fun resumeDiscovery() {
        val own = advert ?: return
        if (discovering) return
        discovering = true
        val advertiser = adapter?.bluetoothLeAdvertiser
        if (advertiser != null) {
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceData(ParcelUuid(NearbyBluetooth.SERVICE), own.encode())
                .build()
            runCatchingCancellable { advertiser.startAdvertising(settings, data, advertiseCallback) }
        } else if (!canScan) {
            listener?.onError(NearbyRadioError.NOT_SUPPORTED)
        }
        if (canScan) {
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            runCatchingCancellable { adapter?.bluetoothLeScanner?.startScan(listOf(NearbyBluetooth.scanFilter()), settings, scanCallback) }
        }
    }

    @Synchronized
    override fun pauseDiscovery() {
        if (!discovering) return
        discovering = false
        isVisible = false
        runCatchingCancellable { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        if (canScan) runCatchingCancellable { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    @Synchronized
    override fun stop() {
        pauseDiscovery()
        runCatchingCancellable { server?.close() }
        server = null
        advert = null
        listener = null
    }

    private companion object {
        const val TAG = "NearbyRadio"
    }
}
