package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.R
import app.pulse4.android.applyAppLanguage
import androidx.compose.ui.res.stringResource
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.QueryStats
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.android.ui.theme.GlacierContainerDark
import app.pulse4.android.ui.theme.GlacierOnContainerDark
import app.pulse4.android.ui.theme.GlacierOnSecondaryDark
import app.pulse4.android.ui.theme.GlacierSecondaryDark
import app.pulse4.android.ui.theme.MineralBackgroundDark
import app.pulse4.android.ui.theme.MineralOnSurfaceDark
import app.pulse4.android.ui.theme.MineralOnSurfaceVariantDark
import app.pulse4.android.ui.theme.MineralOutlineDark
import app.pulse4.android.ui.theme.MineralSurfaceDark
import app.pulse4.android.ui.theme.MineralSurfaceVariantDark
import app.pulse4.android.ui.theme.Pulse4Typography
import app.pulse4.android.ui.theme.SageContainerDark
import app.pulse4.android.ui.theme.SageOnContainerDark
import app.pulse4.android.ui.theme.SageOnPrimaryDark
import app.pulse4.android.ui.theme.SagePrimaryDark
import app.pulse4.android.ui.theme.SandContainerDark
import app.pulse4.android.ui.theme.SandOnContainerDark
import app.pulse4.android.ui.theme.SandOnTertiaryDark
import app.pulse4.android.ui.theme.SandTertiaryDark
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.pulse4.android.Pulse4App
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import app.pulse4.ui.Fmt
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val navRequestFlow = MutableStateFlow<String?>(null)
private val playUpdateDownloadedFlow = MutableStateFlow(false)

class MainActivity : ComponentActivity() {
    private val appUpdateManager: AppUpdateManager by lazy {
        AppUpdateManagerFactory.create(applicationContext)
    }
    private val updateLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        // Nepřijatou verzi si aplikace pamatuje už od nabídky (G-V05). Po přijetí nebo chybě záznam maže,
        // aby se po neúspěšném stažení nabídla znovu.
        if (result.resultCode != RESULT_CANCELED) {
            runCatchingCancellable { PlayUpdatePrompt.clear((application as Pulse4App).services.settings) }
        }
    }
    private val installStateListener = InstallStateUpdatedListener { state ->
        if (state.installStatus() == InstallStatus.DOWNLOADED) {
            playUpdateDownloadedFlow.value = true
        }
    }

    private var zoneWatcher: PhoneZoneWatcher? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyAppLanguage()
        enableDarkEdgeToEdge()
        // Bezpečnostní audit M6: zdravotní data se neukládají do náhledu posledních aplikací (Android 13+).
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }
        val sl = (application as Pulse4App).services
        CoroutineScope(Dispatchers.IO).launch {
            // R4-1: start (i po otočení obrazovky) nikdy nespadne; poškozený klíč vede na SecretRecoveryOverlay.
            runActivityStartup(sl)
        }
        setContent {
            Pulse4Theme {
                Root(
                    sl = sl,
                    onCompletePlayUpdate = {
                        runCatchingCancellable { appUpdateManager.completeUpdate() }
                    },
                )
            }
        }
        zoneWatcher = PhoneZoneWatcher.register(this) { refreshActiveFmt(sl) }
        // H2-03: cíl z oznámení jen při novém spuštění; po otočení obrazovky se už nenaviguje znovu.
        if (savedInstanceState == null) handleCallback(intent)
        // Kontrola aktualizace přes Google Play (IPC do Play Store) až po prvním snímku,
        // aby nebrzdila studený start. Dialog se nabízí jen při novém spuštění, ne po otočení obrazovky (G-V05).
        val freshStart = savedInstanceState == null
        window.decorView.post { if (!isDestroyed) checkPlayInAppUpdate(freshStart) }
    }

    override fun onStart() {
        super.onStart()
        (application as? app.pulse4.android.Pulse4App)?.onUiVisible()
    }

    override fun onStop() {
        (application as? app.pulse4.android.Pulse4App)?.onUiHidden()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Dohnání importů se řídí odtud: aplikace je jistě v popředí.
        (application as? app.pulse4.android.Pulse4App)?.onAppForeground()
        runCatchingCancellable {
            appUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
                if (info.installStatus() == InstallStatus.DOWNLOADED) {
                    playUpdateDownloadedFlow.value = true
                }
            }
        }
    }

    override fun onDestroy() {
        zoneWatcher?.unregister(this)
        zoneWatcher = null
        runCatchingCancellable { appUpdateManager.unregisterListener(installStateListener) }
        super.onDestroy()
    }

    private fun checkPlayInAppUpdate(freshStart: Boolean) {
        runCatchingCancellable {
            appUpdateManager.registerListener(installStateListener)
            // Po otočení obrazovky stačí posluchač; stažená aktualizace se zjišťuje i v onResume.
            if (!freshStart) return
            appUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
                if (info.installStatus() == InstallStatus.DOWNLOADED) {
                    playUpdateDownloadedFlow.value = true
                    return@addOnSuccessListener
                }
                if (
                    info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                    info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
                ) {
                    offerPlayUpdate(info)
                }
            }
        }
    }

    /** Nabídne aktualizaci, pokud tutéž verzi uživatel v posledních dnech nenechal být. */
    private fun offerPlayUpdate(info: com.google.android.play.core.appupdate.AppUpdateInfo) {
        val sl = (application as Pulse4App).services
        val version = info.availableVersionCode()
        lifecycleScope.launch {
            val offer = withContext(Dispatchers.IO) {
                // Bez připraveného úložiště (obnova klíče) se nabídne bez paměti: aktualizace může být právě oprava.
                if (!sl.awaitStartupReady()) return@withContext true
                runCatchingCancellable {
                    val now = System.currentTimeMillis()
                    PlayUpdatePrompt.shouldOffer(sl.settings, freshStart = true, availableVersionCode = version, nowMs = now)
                        .also { if (it) PlayUpdatePrompt.markOffered(sl.settings, version, now) }
                }.getOrDefault(false)
            }
            if (offer && !isDestroyed) {
                runCatchingCancellable {
                    appUpdateManager.startUpdateFlowForResult(
                        info,
                        updateLauncher,
                        AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(),
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCallback(intent)
    }

    /** Povolená navigace z notifikací a intentů. */
    private fun handleCallback(intent: android.content.Intent?) {
        // Spuštění z posledních aplikací nese původní intent znovu: oznámení už jednou navigovalo.
        if (intent != null && intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (intent?.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            app.pulse4.android.di.GarminUsbMtpService.notifyUsbEvent()
            navRequestFlow.value = "settings_sources"
            return
        }
        intent?.getStringExtra(app.pulse4.android.notify.EXTRA_NAVIGATE_TO)?.let { route ->
            intent.removeExtra(app.pulse4.android.notify.EXTRA_NAVIGATE_TO)
            notificationRoute(intent.component?.className, route)?.let { navRequestFlow.value = it }
        }
    }
}

/** Přepočítá formátování časů podle účinného pásma a jednotek (start, obnova, změna pásma telefonu). */
internal fun refreshActiveFmt(sl: app.pulse4.android.di.ServiceLocator) {
    val u = sl.settings.unitSystem
    val z = runCatchingCancellable { ZoneId.of(sl.settings.refreshZone()) }.getOrDefault(ZoneId.systemDefault())
    // Setter aktualizuje snapshot stav i activeFmtFlow (Common.kt), takže se překreslí i obrazovky mimo Root.
    activeFmt = Fmt(z, units = u)
}

/**
 * Startovní práce activity mimo hlavní vlákno (R4-1): počká na migraci a nahřeje formátování.
 * Nikdy nevyhazuje výjimku; při poškozeném / nedostupném klíči jen nechá [ServiceLocator.recoveryIssue] nastavené.
 */
internal suspend fun runActivityStartup(sl: app.pulse4.android.di.ServiceLocator) {
    if (!sl.awaitStartupReady()) return
    runCatchingCancellable {
        refreshActiveFmt(sl)
        // Přehled Dnes se načítá už pod úvodní animací.
        TodayDashboard.warmUp(sl)
    }.onFailure { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        PLog.e("MainActivity", e) { "Startup warmup failed" }
    }
}

/** Co kořen UI smí ukázat (R4-1, R4-3). */
internal enum class RootContent { RECOVERY, SPLASH, MAIN }

/**
 * Obnovovací obrazovka má přednost; dokud nedoběhne startovní migrace, ukazuje se jen lehký splash,
 * který nesahá na `sl.db` ani `sl.settings` (jinak by hlavní vlákno čekalo na lazy init v IO workeru).
 */
internal fun resolveRootContent(hasRecoveryIssue: Boolean, migrationsCompleted: Boolean): RootContent = when {
    hasRecoveryIssue -> RootContent.RECOVERY
    !migrationsCompleted -> RootContent.SPLASH
    else -> RootContent.MAIN
}

private val ALLOWED_STATIC_ROUTES = setOf(
    "today", "metrics", "activities", "training", "groups", "sharing_overview", "settings", "settings_sources", "morning_hrv", "resting_measurements",
    "guardian_requests",
    // Oznámení o náhradě zástupce, konci dohledu a nových členech kruhů dětí vedou do Nastavení → Rodina. Jiné stránky
    // Nastavení (Diagnostika) oznámení otevřít nesmí.
    app.pulse4.ui.FAMILY_ROUTE,
)

/**
 * Cíl navigace z intentu, nebo `null`. Určit ho smí jen vlastní oznámení: to přichází neexportovaným vstupem
 * [app.pulse4.android.notify.REQUEST_NOTIFICATION_ENTRY], který jiná aplikace spustit nemůže ([entryClass] je
 * komponenta, přes kterou intent přišel). Aktivita sama je exportovaná, takže extra z jiného vstupu se ignoruje;
 * cesta navíc musí být v seznamu povolených.
 */
internal fun notificationRoute(entryClass: String?, route: String?): String? =
    route?.takeIf { entryClass == app.pulse4.android.notify.REQUEST_NOTIFICATION_ENTRY && isAllowedNavigationRoute(it) }

/** Zavře stránku Nastavení otevřenou přímo z jiné obrazovky, aby se neuložila do zásobníku záložky pod ní. */
private fun NavController.leaveDirectSettings() {
    val route = currentDestination?.route.orEmpty()
    if (route == "settings_sources" || route.startsWith("settings/")) popBackStack()
}

/** Obnoví se po návratu na záložku to, co na ní bylo otevřené? Nastavení začíná vždy přehledem, ne poslední stránkou. */
// Pod Dnes se uloží i to, co z ní bylo otevřené; obnova by místo Dnes vrátila právě to.
internal fun restoresTab(route: String): Boolean = route != "today" && route != "settings"

/** Záložka spodní lišty. Klepnutí na Nastavení v Nastavení vede také na přehled. */
internal fun NavController.openTab(route: String) {
    leaveDirectSettings()
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = restoresTab(route)
    }
}

/** Otevře [route] nad současnou obrazovkou. Přímo otevřenou stránku Nastavení nahradí: jiná stránka je stejný cíl. */
private fun NavController.openOver(route: String) {
    leaveDirectSettings()
    navigate(route) { launchSingleTop = true }
}

internal fun isAllowedNavigationRoute(route: String): Boolean {
    if (route in ALLOWED_STATIC_ROUTES) return true
    if (route.startsWith("today_metric/")) {
        val typeName = route.removePrefix("today_metric/")
        return MetricType.entries.any { it.name == typeName }
    }
    if (route.startsWith("metrics/")) {
        val typeName = route.removePrefix("metrics/")
        return MetricType.entries.any { it.name == typeName }
    }
    return false
}

private val ObsidianDarkScheme = darkColorScheme(
    primary = SagePrimaryDark,
    onPrimary = SageOnPrimaryDark,
    primaryContainer = SageContainerDark,
    onPrimaryContainer = SageOnContainerDark,
    secondary = GlacierSecondaryDark,
    onSecondary = GlacierOnSecondaryDark,
    secondaryContainer = GlacierContainerDark,
    onSecondaryContainer = GlacierOnContainerDark,
    tertiary = SandTertiaryDark,
    onTertiary = SandOnTertiaryDark,
    tertiaryContainer = SandContainerDark,
    onTertiaryContainer = SandOnContainerDark,
    background = MineralBackgroundDark,
    onBackground = MineralOnSurfaceDark,
    surface = MineralSurfaceDark,
    onSurface = MineralOnSurfaceDark,
    surfaceVariant = MineralSurfaceVariantDark,
    onSurfaceVariant = MineralOnSurfaceVariantDark,
    outline = MineralOutlineDark
)

@Composable
fun Pulse4Theme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ObsidianDarkScheme,
        typography = Pulse4Typography
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            content = content
        )
    }
}

private data class Dest(val route: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Root(sl: app.pulse4.android.di.ServiceLocator, onCompletePlayUpdate: () -> Unit = {}) {
    val recoveryIssue by sl.recoveryIssue.collectAsStateWithLifecycle()
    val migrationsCompleted by sl.migrationsCompleted.collectAsStateWithLifecycle()
    val issue = recoveryIssue
    val intro = rememberPulseIntro()
    // Po dokončené obnově znovu nahřát formátování (jednotky, pásmo), které start activity bez úložiště přeskočil.
    androidx.compose.runtime.LaunchedEffect(issue == null) {
        if (issue == null) kotlinx.coroutines.withContext(Dispatchers.IO) { runActivityStartup(sl) }
    }
    if (resolveRootContent(issue != null, migrationsCompleted) == RootContent.SPLASH) {
        StartupSplash(intro)
        return
    }
    if (issue != null) {
        // G-V01: akce obnovy běží v rozsahu aplikace (sl.recovery), ne v korutině této obrazovky.
        SecretRecoveryOverlay(issue = issue, sl = sl)
        return
    }
    // Review G-01: převzetí identity čekající na restart, nepovedené převzetí a telefon, jehož identita je jinde.
    if (IdentityStateGate(sl)) return

    // H2-03: oznámení o čekajících žádostech sledují stav, dokud je aplikace vidět (i na obrazovce čekání dítěte).
    RequestNotificationsSync(sl)

    // Age gate (UI only; Reticulum transport and the share pump are started in Pulse4App / the workers and keep
    // running): first run asks child or adult, a MINOR without a verified guardian sees only the waiting screen.
    val onboardingRead by rememberOnboardingState(sl)
    val onboarding = onboardingRead?.state
    // Start je hotový, jakmile je vidět první skutečná obrazovka (věková brána nebo hlavní UI bez krytu);
    // ukládá se jako timeToFullDisplay pro Play vitals a StartupBenchmark.
    var opened by remember { mutableStateOf(false) }
    ReportDrawnWhen { opened || onboardingRead?.unreadable == true }
    // Stav věku zatím nejde přečíst: ani úvodní volba věku, ani aplikace; čtení se opakuje samo.
    if (onboarding == null && onboardingRead?.unreadable == true) { AgeStateUnreadableScreen(); return }
    if (onboarding == null || intro.holdsScreen) { StartupSplash(intro); return }
    val inApp = onboarding == app.pulse4.android.di.OnboardingState.ADULT || onboarding == app.pulse4.android.di.OnboardingState.MINOR_READY
    if (!inApp) androidx.compose.runtime.SideEffect { opened = true }
    when (onboarding) {
        app.pulse4.android.di.OnboardingState.UNKNOWN -> { FirstRunAgeScreen(sl); return }
        app.pulse4.android.di.OnboardingState.MINOR_WAITING_FOR_GUARDIAN -> {
            ChildGateScreen(sl)
            // H2-03: dítě čeká na rodiče a rodičovu žádost o propojení nebo spárování potvrzuje samo: i tady oznámení.
            StartupPermissionPrompts(sl.settings, sl.settings.networkMode, requestsPossible = true)
            return
        }
        app.pulse4.android.di.OnboardingState.ADULT, app.pulse4.android.di.OnboardingState.MINOR_READY -> Unit
    }

    // Uvítání po první volbě věku: připojit zdroj dat a sdílení, obojí přeskočitelné (bod 35).
    var welcomePending by remember { mutableStateOf(sl.settings.isWelcomePending()) }
    if (welcomePending) {
        androidx.compose.runtime.SideEffect { opened = true }
        WelcomeSetupScreen(sl.settings, onFinish = { route ->
            sl.settings.markWelcomePending(false)
            welcomePending = false
            if (route != null) navRequestFlow.value = route
        })
        return
    }

    StartupCover(
        intro,
        waitFor = { TodayDashboard.warmUp(sl).await() },
        // S přehledem z minula a při otevření z oznámení není na co čekat; po věkové bráně a uvítání není ani co krýt.
        skipWait = remember { ScreenMemoryCache.todayDashboard != null || (navRequestFlow.value ?: "today") != "today" },
        alreadyOpen = opened,
        open = { opened = true },
    ) { MainScreens(sl, onCompletePlayUpdate) }
}

/** Hlavní obrazovky se spodní lištou; skládají se až po věkové bráně a uvítání. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreens(sl: app.pulse4.android.di.ServiceLocator, onCompletePlayUpdate: () -> Unit) {
    val nav = rememberNavController()
    val drafts = remember { UnsavedDrafts() }
    ConfirmActionHost(drafts.confirm)
    val main = listOf(
        Dest("today", tr("Dnes", "Today"), Icons.Outlined.CalendarToday),
        Dest("metrics", tr("Metriky", "Metrics"), Icons.Outlined.QueryStats),
        Dest("activities", tr("Aktivity", "Activities"), PulseIcons.Steps),
        Dest("training", tr("Tréninky", "Workouts"), Icons.Outlined.Timer),
        Dest("groups", tr("Kruhy", "Circles"), Icons.Outlined.Group),
        Dest("settings", tr("Nastavení", "Settings"), Icons.Outlined.Settings)
    )
    val entry by nav.currentBackStackEntryAsState()
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val mapProv by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    val networkMode by sl.settings.networkModeFlow.collectAsStateWithLifecycle()
    val showChartPts by sl.settings.showChartPointsFlow.collectAsStateWithLifecycle()
    LaunchedEffect(showChartPts) { showChartPointsState = showChartPts }
    val currentFmt by activeFmtFlow.collectAsStateWithLifecycle()
    val navReq by navRequestFlow.collectAsStateWithLifecycle()

    LaunchedEffect(navReq) {
        val target = navReq
        if (!target.isNullOrBlank()) {
            navRequestFlow.value = null
            drafts.leave { nav.openOver(target) }
        }
    }

    // Oznámení (Android 13+) a místní síť (Android 17+) se žádají jednou, s vysvětlením (bod 34 analýzy).
    // Po nich jednorázová upozornění k práci na pozadí (konec stálého spojení, uspávání nepoužívané aplikace).
    StartupPermissionPrompts(sl.settings, networkMode, requestsPossible = rememberRequestNotificationsUseful(sl)) {
        StartupBackgroundNotices(sl) { nav.openOver(it.route) }
    }

    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    val places = rememberAppPlaces(sl) { page -> drafts.leave { nav.openOver(page.route) } }
    // Společný Snackbar pro celé UI (bod 38); odsazení obsahu ponecháno kvůli menším konfliktům.
    androidx.compose.runtime.CompositionLocalProvider(LocalPulseSnackbar provides snackbarHostState, LocalUnsavedDrafts provides drafts, LocalAppPlaces provides places) {
    Scaffold(
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbarHostState) },
        bottomBar = {
            Column(Modifier.fillMaxWidth()) {
                androidx.compose.foundation.layout.Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color.Transparent,
                                    SagePrimaryDark.copy(alpha = 0.35f),
                                    GlacierSecondaryDark.copy(alpha = 0.35f),
                                    Color.Transparent
                                )
                            )
                        )
                )
                // Vlastní řada místo NavigationBar: ta má mezi položkami mezery, kvůli kterým se šest popisků na malý displej nevejde.
                androidx.compose.foundation.layout.BoxWithConstraints(
                    Modifier.background(Color(0xFF070C13)).windowInsetsPadding(NavigationBarDefaults.windowInsets)
                ) {
                    val slot = maxWidth / main.size
                    val labelStyle = MaterialTheme.typography.labelSmall
                    val labelSize = sharedLabelSize(main.map { it.label }, labelStyle.copy(fontWeight = FontWeight.Bold), slot - 4.dp, max = 11.sp)
                    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 80.dp).selectableGroup()) {
                    val curRoute = entry?.destination?.route.orEmpty()
                    main.forEach { d ->
                        val isSelected = when (d.route) {
                            "today" -> curRoute == "today" || curRoute.startsWith("today_metric/")
                            "activities" -> curRoute == "activities" || curRoute.startsWith("activity/") || curRoute.startsWith("compare/")
                            "settings" -> curRoute == "settings" || curRoute == "settings_sources" || curRoute.startsWith("settings/")
                            else -> curRoute == d.route || curRoute.startsWith("${d.route}/")
                        }
                        NavigationBarItem(
                            selected = isSelected,
                            onClick = { drafts.leave { nav.openTab(d.route) } },
                            icon = {
                                // Zvýraznění od Material je široké 64 dp a na malém displeji by přesahovalo přes kraj.
                                androidx.compose.foundation.layout.Box(
                                    Modifier.size(minOf(64.dp, slot - 4.dp), 32.dp).clip(CircleShape)
                                        .background(if (isSelected) SagePrimaryDark.copy(alpha = 0.16f) else Color.Transparent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(d.icon, contentDescription = d.label, modifier = Modifier.size(20.dp))
                                }
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = SagePrimaryDark,
                                selectedTextColor = Color.White,
                                unselectedIconColor = MutedText,
                                unselectedTextColor = MutedText,
                                indicatorColor = Color.Transparent
                            ),
                            label = {
                                Text(
                                    d.label,
                                    style = labelStyle,
                                    fontSize = labelSize,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                    }
                }
            }
        },
    ) { pad ->
        val gwHealth by sl.gatewayHealth.collectAsStateWithLifecycle()
        var dismissedUnreachableKey by remember { mutableStateOf<String?>(null) }
        val healthKey = "${gwHealth.host}:${gwHealth.port}"
        val showUnreachableBar =
            gwHealth.state == app.pulse4.android.reticulum.GatewayHealthState.UNREACHABLE &&
                gwHealth.host.isNotBlank() &&
                networkMode != app.pulse4.android.data.NetworkMode.LOCAL_ONLY &&
                dismissedUnreachableKey != healthKey
        // Ensure Root observes currentFmt so timezone/units updates recompose active screens.
        @Suppress("UNUSED_VARIABLE")
        val observedFmt = currentFmt

        val playUpdateDownloaded by playUpdateDownloadedFlow.collectAsStateWithLifecycle()

        Column(Modifier.padding(pad).fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (playUpdateDownloaded) {
                Surface(
                    color = Color(0xFF0F2942),
                    contentColor = Color(0xFFE0F2FE),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(stringResource(R.string.ui_nova_verze_pulse4_je_stazena_a),
                            modifier = Modifier.weight(1f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFE0F2FE)
                        )
                        TextButton(onClick = onCompletePlayUpdate) {
                            Text(stringResource(R.string.ui_restartovat), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            WaitingRequestsBanner(sl) {
                nav.navigate("guardian_requests") { launchSingleTop = true }
            }
            if (showUnreachableBar) {
                Surface(
                    color = Color(0xFF3B1A1E),
                    contentColor = Color(0xFFFCA5A5),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ContentWithActions(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        actions = {
                            TextButton(
                                onClick = {
                                    nav.openOver(app.pulse4.ui.SettingsPage.CONNECTION.route)
                                }
                            ) {
                                Text(stringResource(R.string.relay_bar_pick), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                            }
                            TextButton(
                                onClick = { dismissedUnreachableKey = healthKey }
                            ) {
                                Text("✕", color = Color(0xFFFCA5A5))
                            }
                        },
                    ) {
                        Column {
                            Text(
                                stringResource(R.string.relay_bar_title),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = Color(0xFFFEE2E2)
                            )
                            Text(stringResource(R.string.relay_bar_note, "${gwHealth.host}:${gwHealth.port}"),
                                fontSize = 11.sp,
                                color = Color(0xFFFCA5A5)
                            )
                        }
                    }
                }
            }
            // Prázdný stav na Dnes: dokud se nic nesynchronizovalo, nabídnout připojení zdroje (bod 35).
            val areaStatesFlow = remember { sl.db.areaStates().all() }
            val areaStatesNow by areaStatesFlow.collectAsStateWithLifecycle(initialValue = null)
            var sourceBannerHidden by remember { mutableStateOf(sl.settings.getRaw(KEY_SOURCE_BANNER_HIDDEN) == "true") }
            // H2-12: data z hodinek přes Bluetooth, ze zálohy, z importu nebo zadaná ručně výzvu také umlčí.
            val anySourceSynced = areaStatesNow?.any { it.lastSuccessMs != null }
            val hasOwnData = rememberHasOwnData(sl)
            val onToday = entry?.destination?.route == "today"
            if (app.pulse4.ui.ConnectSourcePrompt.show(onToday, sourceBannerHidden, anySourceSynced, hasOwnData)) {
                ConnectSourceBanner(
                    onConnect = { nav.openOver(ROUTE_SETTINGS_SOURCES) },
                    onDismiss = {
                        sourceBannerHidden = true
                        sl.settings.put(KEY_SOURCE_BANNER_HIDDEN, "true")
                    },
                )
            }
            // H2-12: kdo v uvítání šel rovnou připojit zdroj, uvidí krok „Sdílení s blízkými“ po návratu na Dnes.
            WelcomeSharingReminder(sl.settings, entry?.destination?.route) { nav.navigate("groups") { launchSingleTop = true } }
            // The default NavHost transition is a 700 ms cross-fade during which both destinations are composed;
            // tab switches should feel instant, so every transition is disabled.
            val openContactSharing: (String) -> Unit = { id -> nav.navigate("sharing_contact/${Uri.encode(id)}") }
            NavHost(
                nav, "today", Modifier.weight(1f).fillMaxSize(),
                enterTransition = { androidx.compose.animation.EnterTransition.None },
                exitTransition = { androidx.compose.animation.ExitTransition.None },
                popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                popExitTransition = { androidx.compose.animation.ExitTransition.None },
            ) {
            val openResting = { nav.navigate("resting_measurements") { launchSingleTop = true } }
            composable("today") {
                TodayScreen(
                    sl = sl,
                    onOpenGroups = { nav.navigate("groups") },
                    onOpenMetric = { mType ->
                        nav.navigate("today_metric/${mType.name}")
                    },
                    onOpenActivity = { id ->
                        nav.navigate("activity/${Uri.encode(id)}")
                    },
                    onOpenResting = openResting,
                )
            }
            composable("today_metric/{type}") { backStack ->
                val tName = backStack.arguments?.getString("type").orEmpty()
                val mType = runCatchingCancellable { MetricType.valueOf(tName) }.getOrDefault(MetricType.SLEEP_DURATION)
                DedicatedMetricDetailScreen(
                    sl,
                    type = mType,
                    onBack = { nav.popBackStack() },
                    onOpenResting = openResting,
                )
            }
            composable("morning_hrv") {
                MorningHrvScreen(sl, onBack = { nav.popBackStack() })
            }
            composable("resting_measurements") {
                RestingMeasurementsScreen(
                    sl,
                    onBack = { nav.popBackStack() },
                    onOpenMorningHrv = { nav.navigate("morning_hrv") { launchSingleTop = true } },
                )
            }
            composable("metrics") {
                MetricsScreen(sl, onOpenResting = openResting)
            }
            composable("metrics/{type}") { backStack ->
                val tName = backStack.arguments?.getString("type").orEmpty()
                val mType = runCatchingCancellable { MetricType.valueOf(tName) }.getOrDefault(MetricType.HRV)
                MetricsScreen(sl, initialType = mType)
            }
            composable("activities") {
                ActivitiesScreen(
                    sl = sl,
                    onOpen = { id -> nav.navigate("activity/${Uri.encode(id)}") },
                    onCompare = { ids ->
                        val encoded = ids.joinToString(",") { Uri.encode(it) }
                        nav.navigate("compare/$encoded")
                    }
                )
            }
            composable("activity/{id}") { backStack ->
                val rawId = Uri.decode(backStack.arguments?.getString("id").orEmpty())
                ActivityDetailScreen(sl, rawId, onBack = { nav.popBackStack() })
            }
            composable("compare/{ids}") { backStack ->
                val raw = backStack.arguments?.getString("ids").orEmpty()
                val ids = raw.split(",").filter { it.isNotBlank() }.map { Uri.decode(it) }
                ActivityCompareScreen(sl, ids, onBack = { nav.popBackStack() })
            }
            composable("training") { TrainingScreen(sl, onOpenActivity = { id -> nav.navigate("activity/${Uri.encode(id)}") }) }
            composable("groups") {
                GroupsScreen(
                    sl = sl,
                    onOpenActivity = { id -> nav.navigate("activity/${Uri.encode(id)}") },
                    onCompareActivities = { ids ->
                        val encoded = ids.joinToString(",") { Uri.encode(it) }
                        nav.navigate("compare/$encoded")
                    },
                    onOpenSharingOverview = { nav.navigate("sharing_overview") },
                    onOpenContactSharing = openContactSharing,
                )
            }
            composable("sharing_overview") {
                SharingOverviewScreen(sl = sl, onBack = { nav.popBackStack() })
            }
            composable("sharing_contact/{id}") { backStack ->
                SharingOverviewScreen(sl = sl, onBack = { nav.popBackStack() }, contactId = backStack.arguments?.getString("id"))
            }
            composable("guardian_requests") {
                SharingOverviewScreen(sl = sl, onBack = { nav.popBackStack() }, initialTab = 2)
            }
            composable("settings") {
                SettingsHubScreen(
                    sl = sl,
                    onOpenSharingOverview = { nav.navigate("sharing_overview") },
                    onOpenContactSharing = openContactSharing,
                )
            }
            composable("settings_sources") {
                SettingsHubScreen(
                    sl = sl,
                    initialPage = app.pulse4.ui.SettingsPage.GARMIN,
                    garminDeviceFirst = true,
                    onOpenSharingOverview = { nav.navigate("sharing_overview") },
                    onOpenContactSharing = openContactSharing,
                    onLeave = { nav.popBackStack() },
                )
            }
            composable("settings/{page}") { backStack ->
                SettingsHubScreen(
                    sl = sl,
                    initialPage = app.pulse4.ui.SettingsPage.fromRoute(backStack.arguments?.getString("page")),
                    onOpenSharingOverview = { nav.navigate("sharing_overview") },
                    onOpenContactSharing = openContactSharing,
                    onLeave = { nav.popBackStack() },
                )
            }
        }
        }
    }
    }
}
