package app.pulse4.android.di

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.os.Build
import androidx.core.content.ContextCompat
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.garmin.ble.DirectoryEntry
import app.pulse4.garmin.ble.GarminDataSink
import app.pulse4.garmin.ble.GarminDirectMerge
import app.pulse4.garmin.ble.GarminWatchFiles
import app.pulse4.garmin.ble.SyncLedger
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Stav připojených Garmin hodinek přes USB-C (MTP). */
data class GarminUsbStatus(
    val connectedName: String?,
    val hasPermission: Boolean,
    val lastSyncMs: Long?,
    val lastResult: String?,
    val running: Boolean,
)

/**
 * Přímé čtení FIT souborů z Garmin hodinek přes USB-C kabel (Android MTP): Fenix 7, Forerunner 955, Venu 2S
 * a další modely s MTP. Funguje bez odpárování od Garmin Connect a bez internetu; používá stejný FIT parser,
 * mapper (`Provider.GARMIN_DIRECT`) a šifrovanou databázi jako BLE cesta.
 */
class GarminUsbMtpService(private val context: Context, private val sl: ServiceLocator) {
    private val mutex = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> get() = _running

    private val dir: File get() = File(context.noBackupFilesDir, "garmin-ble").apply { mkdirs() }

    private fun usbManager(): UsbManager? = context.getSystemService(UsbManager::class.java)

    fun findGarminDevice(): UsbDevice? =
        usbManager()?.deviceList?.values?.firstOrNull { it.vendorId == GarminWatchFiles.GARMIN_USB_VENDOR_ID }

    fun status(): GarminUsbStatus {
        val mgr = usbManager()
        val dev = findGarminDevice()
        val name = dev?.let { d -> listOfNotNull(d.manufacturerName, d.productName).joinToString(" ").ifBlank { "Garmin USB" } }
        return GarminUsbStatus(
            connectedName = name,
            hasPermission = dev != null && mgr?.hasPermission(dev) == true,
            lastSyncMs = sl.settings.getRaw(K_LAST_SYNC)?.toLongOrNull(),
            lastResult = sl.settings.getRaw(K_LAST_RESULT),
            running = _running.value,
        )
    }

    /**
     * Synchronizace přes USB-C MTP. Pokud aplikace ještě nemá USB oprávnění k připojeným hodinkám,
     * vyvolá systémový dialog a počká na potvrzení uživatele.
     */
    suspend fun sync(lastDaysOnly: Int? = DEFAULT_WINDOW_DAYS, nowMs: Long = System.currentTimeMillis()): String = withContext(Dispatchers.IO) {
        if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) {
            return@withContext GarminDirectService.GUARDIAN_GATED
        }
        val mgr = usbManager() ?: return@withContext "Telefon nepodporuje USB Host (OTG)."
        val device = findGarminDevice() ?: return@withContext "Hodinky Garmin nejsou připojené přes USB-C kabel."
        if (!mgr.hasPermission(device) && !requestPermission(mgr, device)) {
            return@withContext "Přístup k USB zařízení nebyl povolen."
        }
        if (mutex.isLocked) return@withContext mutex.withLock { "USB synchronizace už proběhla." }
        mutex.withLock {
            _running.value = true
            val msg = try {
                runMtpSync(mgr, device, lastDaysOnly, nowMs)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                PLog.w(TAG, e) { "garmin usb mtp sync failed" }
                "USB synchronizace selhala: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _running.value = false
            }
            sl.settings.put(K_LAST_RESULT, msg)
            msg
        }
    }

    private suspend fun requestPermission(mgr: UsbManager, device: UsbDevice): Boolean {
        val result = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != ACTION_USB_PERMISSION) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                result.complete(granted)
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 0, intent, flags)
            mgr.requestPermission(device, pi)
            withTimeoutOrNull(PERMISSION_TIMEOUT_MS) { result.await() } == true
        } finally {
            runCatchingCancellable { context.unregisterReceiver(receiver) }
        }
    }

    private suspend fun runMtpSync(mgr: UsbManager, device: UsbDevice, lastDaysOnly: Int?, nowMs: Long): String {
        val conn = mgr.openDevice(device) ?: return "Nepodařilo se otevřít USB spojení s hodinkami."
        val mtp = MtpDevice(device)
        if (!mtp.open(conn)) {
            conn.close()
            return "Hodinky neodpovídají na protokol MTP (zkontrolujte, že nejsou v režimu Garmin/nabíjení)."
        }
        try {
            val model = mtp.deviceInfo?.model?.takeIf { it.isNotBlank() }
                ?: device.productName?.takeIf { it.isNotBlank() }
                ?: "Garmin USB"
            val serial = mtp.deviceInfo?.serialNumber?.takeIf { it.isNotBlank() }
            val origin = if (serial != null) "$model #$serial" else model
            val discovered = discoverFitFiles(mtp)
            val ledger = FileLedger(File(dir, "usb-synced.txt"))
            val notBefore = lastDaysOnly?.let { nowMs - it.toLong() * DAY_MS }
            val selection = GarminWatchFiles.selectToSync(
                files = discovered.map { it.first },
                ledger = ledger,
                notBeforeMs = notBefore,
            )
            val handleByKey = discovered.associate { (ref, handle) -> ref.ledgerKey to handle }
            val sink = buildSink(nowMs)
            var imported = 0
            var obsCount = 0
            var activities = 0
            var failed = 0
            for (ref in selection.toImport) {
                val handle = handleByKey[ref.ledgerKey] ?: continue
                val bytes = mtp.getObject(handle, ref.sizeBytes.toInt())
                if (bytes == null || bytes.isEmpty()) {
                    failed++
                    continue
                }
                val outcome = GarminWatchFiles.ingestFit(ref, bytes, sl.settings.accountId, sl.settings.zoneId, origin, sink)
                if (outcome.error != null) {
                    failed++
                } else {
                    ledger.markSynced(ref.ledgerKey, nowMs)
                    imported++
                    obsCount += outcome.observations
                    if (outcome.activity) activities++
                }
            }
            sl.settings.put(K_LAST_SYNC, nowMs.toString())
            return buildString {
                append("$model (USB): ")
                if (imported == 0 && failed == 0) {
                    append("nic nového (celkem ${discovered.size} FIT, už načteno ${selection.skippedAlreadySynced})")
                } else {
                    append("$imported souborů, $obsCount měření, $activities aktivit")
                }
                if (failed > 0) append(", $failed selhalo")
            }
        } finally {
            runCatchingCancellable { mtp.close() }
        }
    }

    private fun discoverFitFiles(mtp: MtpDevice): List<Pair<GarminWatchFiles.WatchFileRef, Int>> {
        val out = ArrayList<Pair<GarminWatchFiles.WatchFileRef, Int>>()
        val storages = mtp.storageIds ?: return out
        for (storageId in storages) {
            val rootHandles = mtp.getObjectHandles(storageId, 0, ROOT_PARENT) ?: continue
            val garminHandle = rootHandles.firstOrNull { h ->
                val info = mtp.getObjectInfo(h)
                info?.format == MtpConstants.FORMAT_ASSOCIATION && info.name.equals("GARMIN", ignoreCase = true)
            } ?: continue
            val subHandles = mtp.getObjectHandles(storageId, 0, garminHandle) ?: continue
            for (sub in subHandles) {
                val subInfo = mtp.getObjectInfo(sub) ?: continue
                if (subInfo.format != MtpConstants.FORMAT_ASSOCIATION) continue
                val kind = GarminWatchFiles.kindForFolder(subInfo.name) ?: continue
                val fileHandles = mtp.getObjectHandles(storageId, 0, sub) ?: continue
                for (fh in fileHandles) {
                    val fi = mtp.getObjectInfo(fh) ?: continue
                    if (fi.format == MtpConstants.FORMAT_ASSOCIATION || !GarminWatchFiles.isFitFileName(fi.name)) continue
                    val size = fi.compressedSizeLong.takeIf { it > 0 } ?: fi.compressedSize.toLong()
                    val modified = fi.dateModified.takeIf { it > 0 }
                    out += GarminWatchFiles.WatchFileRef(subInfo.name, fi.name, size, modified, kind) to fh
                }
            }
        }
        return out
    }

    private fun buildSink(nowMs: Long) = object : GarminDataSink {
        override suspend fun rawFile(entry: DirectoryEntry, bytes: ByteArray) {
            sl.garminDirect.saveRawFit(bytes)
        }

        override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) {
            sl.importService.importFit(bytes, nowMs)
        }

        override suspend fun observations(items: List<MetricObservation>) {
            sl.db.runInTransaction {
                val existing = items.map { it.id }.chunked(ID_BATCH).flatMap { sl.db.observations().byIds(it) }.associateBy({ it.id }, { it.toDomain() })
                sl.db.observations().upsert(items.map { GarminDirectMerge.merge(existing[it.id], it).toRow() })
            }
        }
    }

    private class FileLedger(private val file: File) : SyncLedger {
        private val keys: MutableSet<String> = if (file.exists()) file.readLines().map { it.substringBefore(' ') }.toMutableSet() else mutableSetOf()
        override fun isSynced(key: String) = key in keys
        override fun markSynced(key: String, syncedAtMs: Long) {
            if (keys.add(key)) file.appendText("$key $syncedAtMs\n")
        }
    }

    companion object {
        private val _usbEvents = MutableStateFlow(0)
        /** Inkrementuje se při `USB_DEVICE_ATTACHED` z `MainActivity`, aby karta v UI okamžitě obnovila stav. */
        val usbEvents: StateFlow<Int> get() = _usbEvents
        fun notifyUsbEvent() {
            _usbEvents.value += 1
        }

        private const val TAG = "GarminUsbMtp"
        private const val ACTION_USB_PERMISSION = "app.pulse4.android.USB_MTP_PERMISSION"
        private const val ROOT_PARENT = -1
        private const val PERMISSION_TIMEOUT_MS = 30_000L
        private const val DEFAULT_WINDOW_DAYS = 30
        private const val DAY_MS = 24L * 3600_000L
        private const val ID_BATCH = 500
        private const val K_LAST_SYNC = "garminUsb.lastSyncMs"
        private const val K_LAST_RESULT = "garminUsb.lastResult"
    }
}
