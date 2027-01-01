package app.pulse4.android.ui

import app.pulse4.android.R
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.RoomWithingsSubAreaStore
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.SyncArea
import app.pulse4.ui.MetricSeries
import app.pulse4.ui.TodayCards
import app.pulse4.withings.WithingsSubArea
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** Co Dnes ukazuje: poslední načtený přehled a jestli se poslední načtení nepovedlo. */
internal data class TodayDashboardState(val bundle: TodayDashboardBundle?, val failed: Boolean = false)

/** Všechno, po čem se přehled načítá znovu. Než databáze pošle první stavy, jsou [areas] a [revision] `null`. */
internal data class TodayRefreshKey(
    val day: String,
    val windowDays: Int,
    val areas: List<Pair<String, Long?>>?,
    val revision: String?,
    val display: List<Any?> = emptyList(),
    val ticks: Pair<Int, Int> = 0 to 0,
) {
    val settled: Boolean get() = areas != null && revision != null
}

/**
 * Načítání přehledu Dnes. První načtení začne hned, jak je připravené úložiště, tedy ještě pod úvodní animací
 * ([warmUp]), a obrazovka na něj naváže ([follow]). Běží vždy jen jedno: změny, které mezitím přijdou, se slijí do
 * jednoho dalšího. Dřív každá změna při startu spustila celé načtení znovu od začátku.
 */
internal object TodayDashboard {
    const val DEFAULT_WINDOW_DAYS = 14
    private const val REFRESH_DEBOUNCE_MS = 250L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var warm: Deferred<TodayDashboardBundle?>? = null

    /** První načtení; souběžná volání dostanou totéž. Nikdy nevyhazuje: neúspěch je `null` a Dnes to zkusí samo. */
    @Synchronized
    fun warmUp(sl: ServiceLocator): Deferred<TodayDashboardBundle?> = warm?.takeIf { it.isActive } ?: scope.async {
        ScreenMemoryCache.todayDashboard ?: attempt { loadAndKeep(sl, today(sl), DEFAULT_WINDOW_DAYS) }
    }.also { warm = it }

    suspend fun follow(sl: ServiceLocator, keys: Flow<TodayRefreshKey>, latest: () -> TodayRefreshKey, show: (TodayDashboardState) -> Unit) =
        follow(keys, latest, ScreenMemoryCache.todayDashboard, { warmUp(sl).await() }, show) { key ->
            withContext(Dispatchers.IO) { loadAndKeep(sl, LocalDate.parse(key.day), key.windowDays) }
        }

    internal suspend fun follow(
        keys: Flow<TodayRefreshKey>,
        latest: () -> TodayRefreshKey,
        cached: TodayDashboardBundle?,
        first: suspend () -> TodayDashboardBundle?,
        show: (TodayDashboardState) -> Unit,
        load: suspend (TodayRefreshKey) -> TodayDashboardBundle,
    ) {
        var shown = cached ?: first()?.also { show(TodayDashboardState(it)) }
        var loadedFor: TodayRefreshKey? = null
        keys.conflate().collect { changed ->
            // S dnešním přehledem na obrazovce se počká na první stavy z databáze a dávka zápisů se slije do jednoho
            // načtení. Po půlnoci nebo bez přehledu se načítá hned.
            if (shown?.today.toString() == changed.day) {
                if (!changed.settled) return@collect
                delay(REFRESH_DEBOUNCE_MS)
            }
            val key = latest()
            if (key == loadedFor) return@collect
            val fresh = attempt { load(key) }
            loadedFor = key.takeIf { fresh != null }
            shown = fresh ?: shown
            show(TodayDashboardState(shown, failed = fresh == null))
        }
    }

    private suspend fun attempt(load: suspend () -> TodayDashboardBundle): TodayDashboardBundle? =
        runCatchingCancellable { load() }
            .onFailure { PLog.e("TodayDashboard", it) { "Today dashboard load failed" } }
            .getOrNull()

    private fun today(sl: ServiceLocator): LocalDate =
        LocalDate.now(runCatchingCancellable { ZoneId.of(sl.settings.zoneIdFlow.value) }.getOrDefault(ZoneId.systemDefault()))

    private fun loadAndKeep(sl: ServiceLocator, today: LocalDate, windowDays: Int): TodayDashboardBundle =
        loadTodayDashboard(sl, today, windowDays).also { ScreenMemoryCache.todayDashboard = it }
}

/** Přehled se nepovedlo načíst a není ani starší k ukázání: místo nekonečného čekání zpráva a nový pokus. */
@Composable
internal fun TodayLoadFailed(onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.today_load_failed), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Button(onClick = onRetry) { Text(stringResource(R.string.ui_zkusit_znovu)) }
    }
}

data class TodayDashboardBundle(
    val today: LocalDate,
    val cards: List<app.pulse4.ui.Card>,
    val seriesByType: Map<MetricType, MetricSeries>,
    val todaySleepScore: Double?,
    val latestWeightObs: app.pulse4.domain.MetricObservation?,
    val latestEcgObs: app.pulse4.domain.MetricObservation? = null,
    val garminLastSyncMs: Long?,
    val withingsLastSyncMs: Long?,
    /** Odkud je [withingsLastSyncMs]: účet Withings, nebo váha z jiného zdroje (Health Connect, rodič). */
    val withingsAccount: Boolean,
    val latestByType: Map<MetricType, app.pulse4.domain.MetricObservation> = emptyMap(),
    val syncByArea: Map<SyncArea, Long?> = emptyMap(),
    /** Vstupy skóre připravenosti za pevné okno; nezávisí na přepínači délky grafů. */
    val readiness: app.pulse4.analytics.Readiness.Inputs = app.pulse4.analytics.Readiness.Inputs.NONE,
    /** Karta „Váš den“; stejně jako [readiness] z pevného okna. */
    val daySummary: app.pulse4.ui.DaySummary? = null,
    /** Co se dnes už stalo, ke kartě „Váš den“. */
    val dayProgress: app.pulse4.ui.DayProgress? = null,
    /** Obvyklá hodnota (medián 60 dní před posledním měřením) pro srovnání na kartách. */
    val usualByType: Map<MetricType, Double> = emptyMap(),
)

/** Blokující čtení z databáze; volat mimo hlavní vlákno. */
private fun loadTodayDashboard(sl: ServiceLocator, today: LocalDate, windowDays: Int): TodayDashboardBundle {
    val obsToday = sl.db.observations().forDate(today.toString()).map { it.toDomain() }
    // Grafy i pevné okno karty „Váš den“ a obvyklých hodnot jedním dotazem.
    val rangeFrom = minOf(
        today.minusDays((windowDays - 1).toLong()),
        app.pulse4.ui.DaySummaries.firstDay(today),
        app.pulse4.ui.ReadinessWindow.firstDay(today),
    ).toString()
    // Only the types the dashboard series and the readiness window actually use (not every metric type in the window).
    val rangeObs = (TODAY_SERIES_TYPES + app.pulse4.ui.ReadinessWindow.TYPES).distinct()
        .flatMap { t -> sl.db.observations().forTypeInRange(t.name, rangeFrom, today.toString()) }
        .map { it.toDomain() }
    val weightObs = runCatchingCancellable { sl.withings.trend(MetricType.WEIGHT, maxOf(windowDays, 90)) }.getOrDefault(emptyList())
    val success = SyncArea.entries.associateWith { (sl.db.areaStates().get(it.name) ?: sl.db.areaStates().get("hc.${it.name}"))?.lastSuccessMs }

    val garminLastSyncMs = SyncArea.entries.filter { it != SyncArea.WEIGHT }
        .mapNotNull { sl.db.areaStates().get(it.name)?.lastSuccessMs }
        .maxOrNull()

    val withingsConfigured = sl.settings.withingsDirectEnabled || sl.settings.healthConnectEnabled
    val withingsLastSyncMs = if (withingsConfigured) {
        sl.db.areaStates().get("withings.WEIGHT")?.lastSuccessMs
            ?: sl.db.areaStates().get(SyncArea.WEIGHT.name)?.lastSuccessMs
    } else {
        sl.db.areaStates().get("withings.WEIGHT")?.lastSuccessMs
            // Váha přeposlaná rodičem má vlastní stav; stav připojení Withings nepřepisuje.
            ?: sl.db.areaStates().get("family.WEIGHT")?.lastSuccessMs
    }

    val seriesMap = LinkedHashMap<MetricType, MetricSeries>()
    val latestMap = LinkedHashMap<MetricType, MetricObservation>()
    for (mType in TODAY_SERIES_TYPES) {
        seriesMap[mType] = MetricSeries.build(mType, rangeObs, today, windowDays)
        val latest = rangeObs.filter { it.type == mType && !it.deleted }.maxByOrNull { it.endUtcMs ?: it.startUtcMs }
            ?: sl.db.observations().latest(mType.name)?.toDomain()
        if (latest != null) latestMap[mType] = WatchWindows.lastSample(latest)
    }
    seriesMap[MetricType.WEIGHT] = MetricSeries.build(MetricType.WEIGHT, weightObs, today, windowDays)
    val todaySleepScore = obsToday.filter { it.type == MetricType.SLEEP_SCORE && !it.deleted }.maxByOrNull { it.startUtcMs }?.value
    // Váha i složení těla jen z efektivních řádků (stejná pravidla jako Metriky, detail i sdílení) –
    // surový poslední řádek z databáze by sem vrátil cizí nebo nerozhodnuté vážení.
    val latestWeightObs = weightObs.filter { !it.deleted }.maxByOrNull { it.startUtcMs }
        ?: runCatchingCancellable { sl.withings.latestEffective(MetricType.WEIGHT) }.getOrNull()
    if (latestWeightObs != null) latestMap[MetricType.WEIGHT] = latestWeightObs

    // Rozšířené metriky složení těla a cév (Withings): načítají se jen pokud má uživatel aspoň 1 záznam.
    val extTypes = EXTENDED_BODY_WIDGET_TYPES.values.filter { sl.db.observations().latest(it.name) != null }
    val extRows = runCatchingCancellable { sl.withings.effectiveBodyRows(extTypes, maxOf(windowDays, 90)) }
        .getOrDefault(emptyMap())
    val extOlder = extTypes.filter { extRows[it].isNullOrEmpty() }.takeIf { it.isNotEmpty() }
        ?.let { missing -> runCatchingCancellable { sl.withings.latestEffective(missing) }.getOrDefault(emptyMap()) }
        .orEmpty()
    for (extType in extTypes) {
        val rows = extRows[extType].orEmpty()
        val latest = rows.maxByOrNull { it.startUtcMs } ?: extOlder[extType] ?: continue
        seriesMap[extType] = MetricSeries.build(extType, rows, today, windowDays)
        latestMap[extType] = latest
    }

    val latestEcgObs = pickLatestEcgObservation(
        runCatchingCancellable { sl.withings.effectiveBodyRows(ECG_METRIC_TYPES, 30) }.getOrDefault(emptyMap()).values.flatten()
    ) ?: pickLatestEcgObservation(
        runCatchingCancellable { sl.withings.latestEffective(ECG_METRIC_TYPES) }.getOrDefault(emptyMap()).values.toList()
    )

    val usualByType = latestMap.mapNotNull { (type, latest) ->
        val day = latest.localDate?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return@mapNotNull null
        val rows = when (type) {
            MetricType.WEIGHT -> weightObs
            in TODAY_SERIES_TYPES -> rangeObs
            else -> extRows[type].orEmpty()
        }
        app.pulse4.ui.UsualValue.of(type, rows, day)?.let { type to it }
    }.toMap()

    return TodayDashboardBundle(
        today = today,
        cards = TodayCards.build(obsToday, success, fmt),
        seriesByType = seriesMap,
        todaySleepScore = todaySleepScore,
        latestWeightObs = latestWeightObs,
        latestEcgObs = DashboardEcg.recent(latestEcgObs, today),
        garminLastSyncMs = garminLastSyncMs,
        withingsLastSyncMs = withingsLastSyncMs,
        withingsAccount = sl.db.areaStates().get("withings.WEIGHT")?.lastSuccessMs != null,
        latestByType = latestMap,
        syncByArea = success,
        readiness = app.pulse4.ui.ReadinessWindow.inputs(rangeObs, today),
        daySummary = app.pulse4.ui.DaySummaries.of(rangeObs, today),
        dayProgress = ZoneId.of(sl.settings.zoneId).let { zone ->
            app.pulse4.ui.DayProgress.of(rangeObs, DailyTrainingLoader.activitiesOf(sl.db, today, zone), System.currentTimeMillis(), zone, stepsSyncedMs(sl.db))
        },
        usualByType = usualByType,
    )
}

/** Kdy se naposledy povedlo stáhnout kroky, z kteréhokoli připojeného zdroje. */
internal fun stepsSyncedMs(db: AppDatabase): Long? =
    listOf(SyncArea.STEPS_STRESS.name, "hc.${SyncArea.STEPS_STRESS.name}", RoomWithingsSubAreaStore.key(WithingsSubArea.DAILY_ACTIVITY))
        .mapNotNull { db.areaStates().get(it)?.lastSuccessMs }.maxOrNull()
