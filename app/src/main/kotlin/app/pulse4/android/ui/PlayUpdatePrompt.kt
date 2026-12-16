package app.pulse4.android.ui

import app.pulse4.android.data.Settings
import app.pulse4.ui.InAppUpdatePolicy

/**
 * Paměť nabídky aktualizace přes Google Play (revize G-V05): verze, kterou uživatel nepřijal, se znovu nenabízí
 * dřív než po [InAppUpdatePolicy.DECLINED_SNOOZE_MS]. Zapisuje se už při nabídce, takže platí i tehdy, když se
 * výsledek dialogu nedoručí (ukončení procesu); po přijetí nebo chybě se záznam maže.
 */
internal object PlayUpdatePrompt {
    private const val KEY_DECLINED_VERSION = "update.declinedVersionCode"
    private const val KEY_DECLINED_AT = "update.declinedAtMs"

    /** Čte nastavení; volat mimo hlavní vlákno a až po startu úložiště. */
    fun shouldOffer(settings: Settings, freshStart: Boolean, availableVersionCode: Int, nowMs: Long): Boolean =
        InAppUpdatePolicy.shouldOffer(
            freshStart = freshStart,
            availableVersionCode = availableVersionCode,
            declinedVersionCode = settings.getRaw(KEY_DECLINED_VERSION)?.toIntOrNull(),
            declinedAtMs = settings.getRaw(KEY_DECLINED_AT)?.toLongOrNull(),
            nowMs = nowMs,
        )

    fun markOffered(settings: Settings, versionCode: Int, nowMs: Long) {
        settings.put(KEY_DECLINED_VERSION, versionCode.toString())
        settings.put(KEY_DECLINED_AT, nowMs.toString())
    }

    fun clear(settings: Settings) {
        settings.put(KEY_DECLINED_VERSION, "")
        settings.put(KEY_DECLINED_AT, "")
    }
}
