package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.pulse4.android.R
import app.pulse4.android.work.SensitiveClipboardClearWorker
import app.pulse4.ui.SensitiveClipExpiry
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bezpečnostní audit L9: zkopíruje text označený jako citlivý, takže ho Android 13+ neukáže v náhledu
 * schránky a klávesnice ho neukládá do historie. Vrací `false`, když schránka není dostupná.
 *
 * Šestý audit, nález 14: text ve schránce nezůstane napořád. Asi po [SensitiveClipExpiry.LIFETIME_MINUTES]
 * minutách ho aplikace smaže, pokud tam pořád leží; pravidla jsou v [SensitiveClipExpiry].
 */
fun copySensitiveToClipboard(context: Context, label: String, text: String): Boolean {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
    val marker = UUID.randomUUID().toString()
    val copied = runCatchingCancellable {
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply {
            val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ClipDescription.EXTRA_IS_SENSITIVE
            } else {
                "android.content.extra.IS_SENSITIVE"
            }
            putBoolean(key, true)
            putString(SensitiveClipboardGuard.EXTRA_MARKER, marker)
        }
        cm.setPrimaryClip(clip)
    }.isSuccess
    if (copied) runCatchingCancellable { SensitiveClipboardGuard.arm(context.applicationContext, marker) }
    return copied
}

/** Věta pro uživatele: zkopírovaný text ze schránky za chvíli sám zmizí. */
fun sensitiveClipLifetimeNote(context: Context): String = context.resources.getQuantityString(
    R.plurals.ui2_clipboard_auto_clear,
    SensitiveClipExpiry.LIFETIME_MINUTES,
    SensitiveClipExpiry.LIFETIME_MINUTES,
)

/** Hláška po pokusu o zkopírování: [copiedRes] a poznámka o lhůtě, nebo že schránka není dostupná. */
fun sensitiveCopyMessage(context: Context, @StringRes copiedRes: Int, copied: Boolean): String =
    if (copied) {
        context.getString(copiedRes) + " " + sensitiveClipLifetimeNote(context)
    } else {
        context.getString(R.string.ui2_clipboard_unavailable)
    }

/**
 * Hlídá lhůtu citlivého textu ve schránce. Stav žije jen na hlavním vlákně.
 *
 * Lhůtu hlídají dva časovače. Časovač v procesu rozhoduje přesně, dokud aplikace běží. Odložená úloha
 * WorkManageru ([SensitiveClipboardClearWorker]) je záloha pro případ, že systém proces na pozadí uspí nebo
 * ukončí, což je u aplikace bez služby v popředí běžné; bez ní by se schránka smazala až při příštím otevření.
 */
internal object SensitiveClipboardGuard {
    /** Značka v popisu výstřižku. Podle ní se pozná vlastní text, aniž by aplikace četla obsah schránky. */
    const val EXTRA_MARKER = "app.pulse4.clip.marker"
    private const val WORK_NAME = "sensitive-clipboard-clear"
    private const val KEY_MARKER = "marker"
    private const val KEY_MARKER_READABLE = "markerReadable"
    private const val KEY_PROCESS = "process"
    private const val KEY_BOOT = "boot"
    private const val BACKUP_WAIT_SLACK_MS = 2_000L

    /** Odliší úlohu naplánovanou tímto během aplikace od úlohy, která přežila ukončení procesu. */
    private val processToken = UUID.randomUUID().toString()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var watch: Watch? = null

    private class Watch(val appContext: Context, val clipboardManager: ClipboardManager) {
        val clipboard = SystemClipboard(clipboardManager)
        val waiters = ArrayList<CompletableDeferred<Unit>>()
        var listening = false
        val listener = ClipboardManager.OnPrimaryClipChangedListener { expiry.onClipboardChanged() }
        val expiry: SensitiveClipExpiry = SensitiveClipExpiry(clipboard, HandlerTimer(handler), onSettled = ::settled)

        fun listen() {
            if (listening) return
            listening = runCatchingCancellable { clipboardManager.addPrimaryClipChangedListener(listener) }.isSuccess
        }

        private fun settled() {
            if (listening) runCatchingCancellable { clipboardManager.removePrimaryClipChangedListener(listener) }
            listening = false
            // Vyřízeno: záložní úloha už nesmí nic mazat, ani kdyby proces mezitím skončil.
            runCatchingCancellable { WorkManager.getInstance(appContext).cancelUniqueWork(WORK_NAME) }
            val done = waiters.toList()
            waiters.clear()
            done.forEach { it.complete(Unit) }
        }
    }

    private class SystemClipboard(private val clipboardManager: ClipboardManager) : SensitiveClipExpiry.Clipboard {
        /** Čte jen popis výstřižku: nesahá na cizí obsah a Android 12+ kvůli němu nehlásí čtení schránky. */
        override fun look(marker: String): SensitiveClipExpiry.Seen {
            val description = runCatchingCancellable { clipboardManager.primaryClipDescription }.getOrNull()
                ?: return SensitiveClipExpiry.Seen.UNKNOWN
            val found = runCatchingCancellable { description.extras?.getString(EXTRA_MARKER) }.getOrNull()
            return if (found == marker) SensitiveClipExpiry.Seen.OURS else SensitiveClipExpiry.Seen.OTHER
        }

        override fun clear() {
            runCatchingCancellable { clipboardManager.clearPrimaryClip() }
                .onFailure { runCatchingCancellable { clipboardManager.setPrimaryClip(ClipData.newPlainText("", "")) } }
        }
    }

    private class HandlerTimer(private val handler: Handler) : SensitiveClipExpiry.Timer {
        private var scheduled: Runnable? = null

        override fun schedule(delayMs: Long, action: () -> Unit) {
            cancel()
            val run = Runnable {
                scheduled = null
                action()
            }
            scheduled = run
            handler.postDelayed(run, delayMs)
        }

        override fun cancel() {
            scheduled?.let(handler::removeCallbacks)
            scheduled = null
        }
    }

    private fun watchFor(appContext: Context): Watch? {
        watch?.let { return it }
        val cm = appContext.getSystemService(ClipboardManager::class.java) ?: return null
        return Watch(appContext, cm).also { watch = it }
    }

    /** Text se značkou [marker] je ve schránce: spustí lhůtu a naplánuje záložní úlohu. */
    fun arm(appContext: Context, marker: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { arm(appContext, marker) }
            return
        }
        val current = watchFor(appContext) ?: return
        // Hned po zkopírování má aplikace zaměřené okno, takže vlastní značku musí vidět.
        val markerReadable = current.clipboard.look(marker) == SensitiveClipExpiry.Seen.OURS
        current.listen()
        current.expiry.onCopied(marker, markerReadable)
        runCatchingCancellable {
            val request = OneTimeWorkRequestBuilder<SensitiveClipboardClearWorker>()
                .setInitialDelay(SensitiveClipExpiry.LIFETIME_MS, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        KEY_MARKER to marker,
                        KEY_MARKER_READABLE to markerReadable,
                        KEY_PROCESS to processToken,
                        KEY_BOOT to bootCount(appContext),
                    ),
                )
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }

    /** Běh záložní úlohy: dokončí lhůtu, kterou proces zmeškal, a počká na výsledek. */
    suspend fun expireFromBackup(appContext: Context, input: Data) {
        val marker = input.getString(KEY_MARKER) ?: return
        // Restart telefonu schránku vyprázdnil; mazat by teď šlo jen to, co si uživatel zkopíroval po něm.
        if (input.getInt(KEY_BOOT, -1) != bootCount(appContext)) return
        val done = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main.immediate) {
            val current = watchFor(appContext)
            val handling = current?.expiry?.expireFromBackup(
                marker = marker,
                markerReadable = input.getBoolean(KEY_MARKER_READABLE, false),
                knownToThisProcess = input.getString(KEY_PROCESS) == processToken,
            ) == true
            if (current != null && handling) current.waiters += done else done.complete(Unit)
        }
        val graceMs = SensitiveClipExpiry.GRACE_CHECKS * SensitiveClipExpiry.GRACE_STEP_MS
        withTimeoutOrNull(graceMs + BACKUP_WAIT_SLACK_MS) { done.await() }
    }

    private fun bootCount(appContext: Context): Int =
        runCatchingCancellable { Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, 0) }
            .getOrDefault(0)
}
