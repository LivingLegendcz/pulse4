package app.pulse4.android.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import app.pulse4.analytics.DailyTraining
import app.pulse4.android.Pulse4App
import app.pulse4.android.data.WidgetDetail
import app.pulse4.android.di.OnboardingState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.DailyTrainingLoader
import app.pulse4.android.ui.refreshActiveFmt
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.DayProgress
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "HomeWidget"
private const val ACTION_REFRESH = "app.pulse4.widget.REFRESH"

/** Widget Pulse4 na ploše telefonu: stav po noci (přes den průběh dne) a dnešní trénink. */
class Pulse4Widget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val app = context.applicationContext as? Pulse4App ?: return
        when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_UPDATE, AppWidgetManager.ACTION_APPWIDGET_OPTIONS_CHANGED, ACTION_REFRESH -> {
                val pending = goAsync()
                HomeWidget.refresh(app) { pending.finish() }
            }
            AppWidgetManager.ACTION_APPWIDGET_DISABLED -> HomeWidget.stop(app)
        }
    }
}

/**
 * Obnovování widgetu bez buzení telefonu: po nových datech, dokud proces běží (importy ho pouštějí samy), a budíkem,
 * který čeká, až telefon probudí někdo jiný. Bez widgetu na ploše se nic nesleduje ani nepočítá.
 */
internal object HomeWidget {
    /** Android nechá přijímač běžet asi 10 s; výpočet pak doběhne i bez něj. */
    private const val RECEIVER_MS = 8_000L
    /** Stahování zapisuje po částech, widget počká na celek. */
    private const val WRITE_BURST_MS = 5_000L
    /** Nejdéle takhle starý návrh: „čerstvá data“ i odpočinek po zátěži stárnou, i když nic nepřijde. */
    private const val MAX_AGE_MS = 3 * 3_600_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var watching: Job? = null
    private var shown: List<WidgetSection>? = null

    /** Překreslí widget vždy, i se stejným obsahem (nový widget, jiná velikost). */
    fun refresh(app: Pulse4App, onDone: () -> Unit = {}) {
        watch(app)
        val work = scope.launch { push(app, force = true) }
        scope.launch {
            withTimeoutOrNull(RECEIVER_MS) { work.join() }
            onDone()
        }
    }

    /** Po startu procesu a změně jazyka; bez widgetu na ploše nic nedělá. */
    fun start(app: Pulse4App) {
        scope.launch { if (ids(app).isNotEmpty()) refresh(app) }
    }

    @Synchronized
    fun stop(app: Pulse4App) {
        watching?.cancel()
        watching = null
        app.getSystemService(AlarmManager::class.java)?.cancel(refreshIntent(app))
    }

    @Synchronized
    private fun watch(app: Pulse4App) {
        if (watching?.isActive == true) return
        watching = scope.launch {
            val sl = app.services
            if (!sl.awaitStartupReady()) return@launch
            val settings = sl.settings
            merge(DailyTrainingLoader.changes(sl.db, settings), sl.db.plans().revisionCount(), settings.unitSystemFlow, settings.widgetDetailFlow, sl.shareService.onboardingState)
                .conflate().collect {
                    push(app, force = false)
                    delay(WRITE_BURST_MS)
                }
        }
    }

    private suspend fun push(app: Pulse4App, force: Boolean) = lock.withLock {
        val ids = ids(app)
        if (ids.isEmpty()) return@withLock
        val now = System.currentTimeMillis()
        runCatchingCancellable {
            val (sections, nextMs) = sections(app, now)
            schedule(app, nextMs)
            if (!force && sections == shown) return@runCatchingCancellable
            val manager = AppWidgetManager.getInstance(app)
            ids.forEach { manager.updateAppWidget(it, WidgetViews.of(app, sections, manager.getAppWidgetOptions(it))) }
            shown = sections
        }.onFailure {
            // Zůstane poslední podoba s datem a za čas se zkusí nová.
            PLog.w(TAG, it) { "widget refresh failed" }
            schedule(app, now + MAX_AGE_MS)
        }
    }

    private suspend fun sections(app: Pulse4App, nowMs: Long): Pair<List<WidgetSection>, Long> {
        val sl = app.services
        val ready = sl.awaitStartupReady()
        val texts = WidgetTexts(app.resources, if (ready) sl.settings.widgetDetail else WidgetDetail.WORDS)
        if (!ready || !isOpen(sl)) return texts.setupNeeded() to nowMs + MAX_AGE_MS
        refreshActiveFmt(sl)
        val zone = ZoneId.of(sl.settings.zoneId)
        val state = WidgetState.load(sl.db, sl.settings, zone, nowMs)
        return texts.of(state) to nextRefreshMs(nowMs, zone, (state.training as? DailyTraining.Result.Advice)?.regularFromMs)
    }

    /** Stejná brána jako v aplikaci: bez zadaného věku a u dítěte bez rodiče se žádná data neukazují. */
    private fun isOpen(sl: ServiceLocator): Boolean = when (sl.shareService.onboardingStateNow()) {
        OnboardingState.ADULT, OnboardingState.MINOR_READY -> true
        OnboardingState.UNKNOWN, OnboardingState.MINOR_WAITING_FOR_GUARDIAN -> false
    }

    /** Kdy se může změnit, co widget říká, i kdyby nová data nepřišla. */
    internal fun nextRefreshMs(nowMs: Long, zone: ZoneId, regularFromMs: Long?): Long =
        listOfNotNull(DayProgress.nextStageMs(nowMs, zone), regularFromMs?.takeIf { it > nowMs }, nowMs + MAX_AGE_MS).min()

    /** RTC bez buzení: spící telefon kvůli widgetu nevstane, obnoví ho až při prvním probuzení. */
    private fun schedule(app: Pulse4App, atMs: Long) {
        app.getSystemService(AlarmManager::class.java)?.set(AlarmManager.RTC, atMs, refreshIntent(app))
    }

    private fun refreshIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, Pulse4Widget::class.java).setAction(ACTION_REFRESH), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ids(context: Context): IntArray =
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, Pulse4Widget::class.java)) ?: IntArray(0)
}
