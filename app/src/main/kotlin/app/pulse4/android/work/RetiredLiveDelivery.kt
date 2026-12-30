package app.pulse4.android.work

import android.app.NotificationManager
import android.content.Context
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.BackgroundChangePolicy

/**
 * Úklid po zrušených stálých spojeních s kontakty: volitelném živém doručování (do 0.2.22) a ještě starší trvalé
 * službě (do 0.2.15). Kdo je používal, uvidí jednou vysvětlení; čtení hodinek se nemění.
 */
internal object RetiredLiveDelivery {
    const val KEY_CLEANED = "liveDelivery.retired"
    const val KEY_ENABLED = "liveDelivery.enabled"
    const val KEY_LEGACY_MIGRATED = "liveDelivery.legacyMigrated"
    const val KEY_LEGACY_SERVICE = "backgroundServiceEnabled"

    /** [NOTICE_PENDING], dokud uživatel neviděl vysvětlení změny. */
    const val KEY_NOTICE = "liveDelivery.legacyNotice"
    const val NOTICE_PENDING = "pending"
    const val NOTICE_DONE = "done"

    private const val OFFER_ID = 4115
    private val channels = listOf("pulse4_live_delivery", "pulse4_background_sync_min")
    private val markers = listOf("on", "since", "stopped", "offered").map { StartMarker("live-delivery.$it") }

    /** Blokující; volat mimo hlavní vlákno a až po `awaitStartupReady`. Opakované volání nic nedělá. */
    @Synchronized
    fun cleanUpOnce(context: Context, sl: ServiceLocator) {
        val settings = sl.settings
        if (settings.getRaw(KEY_CLEANED) == "true") return
        val notice = BackgroundChangePolicy.noticeNeeded(
            liveDelivery = settings.getRaw(KEY_ENABLED).toBoolean(),
            legacyHandled = settings.getRaw(KEY_LEGACY_MIGRATED) == "true",
            legacyValue = settings.getRaw(KEY_LEGACY_SERVICE),
            hasContacts = sl.db.contacts().allNow().isNotEmpty(),
        )
        if (notice) settings.put(KEY_NOTICE, NOTICE_PENDING)
        settings.put(KEY_ENABLED, "false")
        markers.forEach { it.set(context, on = false) }
        runCatchingCancellable {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(OFFER_ID)
            channels.forEach(manager::deleteNotificationChannel)
        }
        settings.put(KEY_CLEANED, "true")
        PLog.i("RetiredLiveDelivery") { "Standing connection to contacts retired; notice=$notice" }
    }
}
