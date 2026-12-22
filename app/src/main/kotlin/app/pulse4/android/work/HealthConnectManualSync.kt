package app.pulse4.android.work

import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Health Connect při ruční synchronizaci z obrazovky. Worker čte Health Connect jako „na pozadí“ a bez volitelného
 * oprávnění ke čtení na pozadí ho potichu přeskočí, přestože se uživatel na aplikaci právě dívá. Tlačítko Sync
 * proto čte Health Connect přímo v popředí. Nepotřebuje síť: Health Connect je úložiště v telefonu.
 */
object HealthConnectManualSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    /** Spustí čtení v popředí, pokud je Health Connect zapnutý a žádné takové čtení už neběží. */
    fun start(sl: ServiceLocator) {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                if (!sl.settings.healthConnectEnabled) return@launch
                // Stejná brána jako ImportWorker, který tlačítko spouští zároveň: při chybě brány se nečte.
                if (runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@launch
                runCatchingCancellable { sl.healthConnect.sync(System.currentTimeMillis(), background = false) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        PLog.w("HealthConnectManualSync", e) { "Health Connect sync from the Sync button failed" }
                    }
            } finally {
                running.set(false)
            }
        }
    }
}
