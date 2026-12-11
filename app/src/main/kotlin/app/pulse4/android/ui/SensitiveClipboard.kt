package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle

/**
 * Bezpečnostní audit L9: zkopíruje text označený jako citlivý, takže ho Android 13+ neukáže v náhledu
 * schránky a klávesnice ho neukládá do historie. Vrací `false`, když schránka není dostupná.
 */
fun copySensitiveToClipboard(context: Context, label: String, text: String): Boolean {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
    return runCatchingCancellable {
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply {
            val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ClipDescription.EXTRA_IS_SENSITIVE
            } else {
                "android.content.extra.IS_SENSITIVE"
            }
            putBoolean(key, true)
        }
        cm.setPrimaryClip(clip)
    }.isSuccess
}
