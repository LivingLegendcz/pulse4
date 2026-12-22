package app.pulse4.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import app.pulse4.domain.runCatchingCancellable

/**
 * Zkopíruje do schránky text, který není citlivý (verze aplikace, vlastní adresa, adresa veřejného uzlu). Citlivé
 * údaje patří do [copySensitiveToClipboard]. Vrací `false`, když schránka není dostupná; výjimku systému nepustí dál.
 */
internal fun copyPlainText(context: Context, text: String): Boolean {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    return runCatchingCancellable { clipboard.setPrimaryClip(ClipData.newPlainText(PLAIN_TEXT_LABEL, text)) }.isSuccess
}

/** Popisek položky schránky; stejný, jaký dávala dřívější schránka z Compose. */
private const val PLAIN_TEXT_LABEL = "plain text"
