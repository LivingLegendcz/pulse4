package app.pulse4.android.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.pulse4.android.ui.SensitiveClipboardGuard

/**
 * Záloha lhůty citlivého textu ve schránce (šestý bezpečnostní audit, nález 14). Android proces na pozadí
 * brzy uspí nebo ukončí a časovač v něm pak lhůtu zmešká; tato odložená úloha ji dokončí. Mazat schránku smí
 * aplikace i bez okna v popředí. Nepotřebuje síť, databázi ani služby aplikace.
 */
class SensitiveClipboardClearWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        SensitiveClipboardGuard.expireFromBackup(applicationContext, inputData)
        return Result.success()
    }
}
