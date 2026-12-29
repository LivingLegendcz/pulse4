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
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.fit.SleepContent
import app.pulse4.garmin.ble.DirectoryEntry
import app.pulse4.garmin.ble.GarminDataSink
import app.pulse4.garmin.ble.GarminWatchFiles
import java.io.File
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
        val mgr = usbManager() ?: return@withContext tr("Telefon nepodporuje USB Host (OTG).", "The phone does not support USB Host (OTG).")
        val device = findGarminDevice() ?: return@withContext tr("Hodinky Garmin nejsou připojené přes USB-C kabel.", "No Garmin watch is connected with a USB-C cable.")
        if (!mgr.hasPermission(device) && !requestPermission(mgr, device)) {
            return@withContext tr("Přístup k USB zařízení nebyl povolen.", "Access to the USB device was not allowed.")
        }
        if (mutex.isLocked) return@withContext mutex.withLock { tr("USB synchronizace už proběhla.", "A USB sync is already running.") }
        mutex.withLock {
            _running.value = true
            val msg = try {
                runMtpSync(mgr, device, lastDaysOnly, nowMs)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                GarminSyncFailures.message(e, tr("USB synchronizace", "USB sync")) ?: throw e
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
        val conn = mgr.openDevice(device) ?: return tr("Nepodařilo se otevřít USB spojení s hodinkami.", "Could not open the USB connection to the watch.")
        val mtp = MtpDevice(device)
        if (!mtp.open(conn)) {
            conn.close()
            return tr(
                "Hodinky neodpovídají na protokol MTP (zkontrolujte, že nejsou v režimu Garmin/nabíjení).",
                "The watch does not respond to the MTP protocol (check that it is not in Garmin/charging mode).",
            )
        }
        try {
            val model = mtp.deviceInfo?.model?.takeIf { it.isNotBlank() }
                ?: device.productName?.takeIf { it.isNotBlank() }
                ?: "Garmin USB"
            val serial = mtp.deviceInfo?.serialNumber?.takeIf { it.isNotBlank() }
            val origin = if (serial != null) "$model #$serial" else model
            val discovered = discoverFitFiles(mtp)
            // Společná evidence s BLE: soubor stažený vzduchem se kabelem znovu nezpracuje (a naopak).
            val ledger = GarminSyncLedger.forDir(dir)
            val notBefore = lastDaysOnly?.let { nowMs - it.toLong() * DAY_MS }
            val selection = GarminWatchFiles.selectToSync(
                files = discovered.map { it.first },
                ledger = ledger,
                notBeforeMs = notBefore,
            )
            val reader = MtpFileReader(mtp, discovered.associate { (ref, handle) -> ref.ledgerKey to handle })
            sl.garminDirect.relabelOldImportsOnce()
            sl.garminDirect.rebuildDayCountersOnce()
            val sink = buildSink(nowMs)
            val watchZone = java.time.ZoneId.systemDefault().id
            val report = GarminWatchFiles.importSelected(selection.toImport, reader, ledger, nowMs) { ref, bytes ->
                GarminWatchFiles.ingestFit(ref, bytes, sl.settings.accountId, sl.settings.zoneId, origin, sink, watchZoneId = watchZone)
            }
            if (countsAsSync(report.imported + report.sameContent, report.failed)) sl.settings.put(K_LAST_SYNC, nowMs.toString())
            return buildString {
                append("$model (USB): ")
                if (report.imported == 0 && report.failed == 0) {
                    append(tr(
                        "nic nového (celkem ${discovered.size} FIT, už načteno ${selection.skippedAlreadySynced + report.sameContent})",
                        "nothing new (${discovered.size} FIT in total, ${selection.skippedAlreadySynced + report.sameContent} already loaded)",
                    ))
                } else {
                    append(
                        tr(
                            "${app.pulse4.ui.CzechPlural.files(report.imported)}, ${report.observations} měření, ",
                            "${app.pulse4.ui.CzechPlural.files(report.imported)}, ${report.observations} measurements, ",
                        ) +
                            app.pulse4.ui.CzechPlural.activities(report.activities),
                    )
                }
                if (report.failed > 0) append(", ${app.pulse4.ui.CzechPlural.filesFailed(report.failed)}")
                GarminDirectStore.sleepNote(
                    context,
                    withoutStages = report.sleep.count { it == SleepContent.UNSTAGED },
                    unreadable = report.sleep.count { it == SleepContent.NO_SLEEP_STAGES },
                )?.let { append(". ").append(it) }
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
            sl.importService.importFit(bytes, nowMs, sourceProvider = app.pulse4.domain.Provider.GARMIN_DIRECT)
        }

        override suspend fun observations(items: List<MetricObservation>) = GarminDirectStore.store(sl.db, items)
    }

    /** Čtení souborů přes MTP. */
    private class MtpFileReader(private val mtp: MtpDevice, private val handles: Map<String, Int>) : GarminWatchFiles.FileReader {
        override fun read(ref: GarminWatchFiles.WatchFileRef): ByteArray? =
            handles[ref.ledgerKey]?.let { mtp.getObject(it, ref.sizeBytes.toInt()) }
    }

    companion object {
        private val _usbEvents = MutableStateFlow(0)
        /** Inkrementuje se při `USB_DEVICE_ATTACHED` z `MainActivity`, aby karta v UI okamžitě obnovila stav. */
        val usbEvents: StateFlow<Int> get() = _usbEvents
        fun notifyUsbEvent() {
            _usbEvents.value += 1
        }

        private const val ACTION_USB_PERMISSION = "app.pulse4.android.USB_MTP_PERMISSION"
        private const val ROOT_PARENT = -1
        private const val PERMISSION_TIMEOUT_MS = 30_000L
        private const val DEFAULT_WINDOW_DAYS = 30
        private const val DAY_MS = 24L * 3600_000L
        /** Čas „Naposledy synchronizováno“ se posune jen tehdy, když se něco načetlo nebo nebylo co načíst, ne když vše selhalo. */
        internal fun countsAsSync(read: Int, failed: Int): Boolean = read > 0 || failed == 0

        private const val K_LAST_SYNC = "garminUsb.lastSyncMs"
        private const val K_LAST_RESULT = "garminUsb.lastResult"
    }
}
