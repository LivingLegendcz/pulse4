package app.pulse4.android.ui

import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.runCatchingCancellable

/** Stáhne aktivity ze všech připojených zdrojů a vrátí počet nových, nebo `null`, když žádný připojený není. */
internal fun downloadActivities(sl: ServiceLocator): Int? {
    val nowMs = System.currentTimeMillis()
    val garmin = !sl.secrets.getString(SecretStore.GARMIN_API_KEY).isNullOrBlank() || sl.secrets.getString(SecretStore.GARMIN_EXT_TOKENS) != null
    val withings = sl.withings.loadWebSession()?.isConnected() == true
    if (!garmin && !withings && sl.garminDirect.address == null) return null
    val before = sl.db.activities().count()
    val fromGarmin = if (garmin) sl.importService.syncGarminActivities(nowMs) else 0
    if (withings) runCatchingCancellable { sl.withings.runImport(nowMs) }
    return maxOf(fromGarmin, sl.db.activities().count() - before)
}
