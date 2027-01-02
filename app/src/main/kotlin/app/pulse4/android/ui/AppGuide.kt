package app.pulse4.android.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MobileOff
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.analytics.TrainingChoice
import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.domain.MetricType
import app.pulse4.sharing.AgeState
import app.pulse4.ui.SettingsPage
import kotlinx.coroutines.launch

private enum class GuideStep(@StringRes val title: Int, @StringRes val body: Int) {
    TODAY(R.string.guide_today_title, R.string.guide_today_body),
    PLACES(R.string.guide_places_title, R.string.guide_places_body),
    TRAINING(R.string.guide_training_title, R.string.guide_training_body),
    CIRCLES(R.string.guide_circles_title, R.string.guide_circles_body),
    DELIVERY(R.string.guide_delivery_title, R.string.guide_delivery_body),
    SOURCES(R.string.guide_sources_title, R.string.guide_sources_body),
}

/** Stránky zdrojů, které nabízí poslední krok. */
private val SOURCES = listOf(SettingsPage.GARMIN, SettingsPage.WITHINGS, SettingsPage.OTHER_WATCHES, SettingsPage.HEALTH_CONNECT)

private val SAMPLE_WEEK = listOf(0.7f, 0.82f, 0.62f, 0.9f, 0.76f, 1f, 0.86f)

/** Na širokém displeji se ukázky neroztahují přes celou šířku. */
private val MAX_WIDTH = 520.dp

/**
 * Průvodce aplikací: pár kroků s ukázkami, každý jde přeskočit. Ukáže se jednou po první instalaci ([firstRun])
 * a kdykoli znovu z Nastavení. [onFinish] dostane stránku zdroje, kterou chce uživatel připojit, nebo `null`.
 */
@Composable
internal fun AppGuide(settings: Settings, firstRun: Boolean, modifier: Modifier = Modifier, onFinish: (SettingsPage?) -> Unit) {
    val steps = GuideStep.entries
    val pager = rememberPagerState { steps.size }
    val scope = rememberCoroutineScope()
    val last = pager.currentPage == steps.lastIndex
    fun go(page: Int) { scope.launch { pager.animateScrollToPage(page) } }
    BackHandler(enabled = pager.currentPage > 0) { go(pager.currentPage - 1) }

    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth()) { index ->
            val step = steps[index]
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.widthIn(max = MAX_WIDTH).fillMaxWidth()) {
                    Text(stringResource(step.title), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(step.body), style = MaterialTheme.typography.bodyLarge, color = SettingsSoft)
                    Spacer(Modifier.height(20.dp))
                    when (step) {
                        GuideStep.TODAY -> TodaySample()
                        GuideStep.PLACES -> Places()
                        GuideStep.TRAINING -> TrainingSample()
                        GuideStep.CIRCLES -> CirclesExplained(settings)
                        GuideStep.DELIVERY -> DeliveryExplained(settings)
                        GuideStep.SOURCES -> Sources(firstRun, onFinish)
                    }
                }
            }
        }
        StepDots(pager.currentPage, steps.size)
        Row(
            Modifier.widthIn(max = MAX_WIDTH).fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val back = last || !firstRun
            when {
                !back -> TextButton(onClick = { onFinish(null) }) { Text(stringResource(R.string.guide_skip)) }
                pager.currentPage > 0 -> TextButton(onClick = { go(pager.currentPage - 1) }) { Text(stringResource(R.string.guide_back)) }
                else -> Spacer(Modifier)
            }
            Button(onClick = { if (last) onFinish(null) else go(pager.currentPage + 1) }) {
                Text(stringResource(if (!last) R.string.guide_next else if (firstRun) R.string.guide_start else R.string.guide_done), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun StepDots(current: Int, count: Int) {
    val label = stringResource(R.string.guide_step, current + 1, count)
    Row(Modifier.padding(top = 8.dp).clearAndSetSemantics { contentDescription = label }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(count) { i -> Box(Modifier.size(if (i == current) 22.dp else 8.dp, 8.dp).background(if (i == current) DAY_CALM else Color(0xFF334155), CircleShape)) }
    }
}

/** Karta ve vzhledu skutečné, nadepsaná jako ukázka, aby si nikdo nemyslel, že jde o jeho data. */
@Composable
private fun SampleCard(title: String, accent: Color, artwork: Artwork, content: @Composable ColumnScope.() -> Unit) =
    DayCard(stringResource(R.string.guide_sample, title), accent, artwork) {
        content()
        Spacer(Modifier.height(8.dp))
    }

/** Věta s ikonou pod ukázkou. */
@Composable
private fun Hint(icon: ImageVector, text: String) = Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    Icon(icon, contentDescription = null, tint = DAY_CALM, modifier = Modifier.size(20.dp))
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = SettingsSoft)
}

@Composable
private fun TodaySample() {
    SampleCard(stringResource(R.string.day_title), DAY_CALM, CardArt.Day) {
        DayHeadline(stringResource(R.string.day_usual))
        DayFacts(
            listOf(MetricType.SLEEP_DURATION to 26_400.0, MetricType.RESTING_HEART_RATE to 52.0, MetricType.HRV to 61.0)
                .map { (type, value) -> stringResource(dayMetricName(type)) to dayMetricValue(type, value) },
        )
    }
    Hint(Icons.Outlined.TouchApp, stringResource(R.string.guide_today_tap))
    Spacer(Modifier.height(14.dp))
    val sleep = getMetricUiConfig(MetricType.SLEEP_DURATION).color
    SampleCard(stringResource(R.string.day_sleep), sleep, metricArtwork(MetricType.SLEEP_DURATION)) { WeekBars(sleep) }
}

/** Ukázka grafu: sedm nocí, poslední je ta z karty nad ním. */
@Composable
private fun WeekBars(color: Color) = Row(Modifier.fillMaxWidth().padding(top = 8.dp).height(110.dp), Arrangement.spacedBy(10.dp), Alignment.Bottom) {
    SAMPLE_WEEK.forEachIndexed { i, share ->
        Box(Modifier.weight(1f).fillMaxHeight(share).background(color.copy(alpha = if (i == SAMPLE_WEEK.lastIndex) 1f else 0.45f), RoundedCornerShape(6.dp)))
    }
}

@Composable
private fun Places() = SettingsCard(artwork = CardArt.App) {
    mainTabs().forEachIndexed { i, tab ->
        if (i > 0) HorizontalDivider(Modifier.padding(start = 38.dp), color = Color(0xFF1E293B))
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(tab.icon, contentDescription = null, tint = DAY_CALM, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(tab.label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, color = Color.White)
                Text(stringResource(tabText(tab.route)), style = MaterialTheme.typography.bodyMedium, color = SettingsSoft)
            }
        }
    }
}

@StringRes
private fun tabText(route: String): Int = when (route) {
    "today" -> R.string.guide_tab_today
    "metrics" -> R.string.guide_tab_metrics
    "activities" -> R.string.guide_tab_activities
    "training" -> R.string.guide_tab_training
    "groups" -> R.string.guide_tab_groups
    else -> R.string.guide_tab_settings
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrainingSample() {
    var picked by rememberSaveable { mutableStateOf(TrainingChoice.RUN) }
    SampleCard(stringResource(R.string.daily_title), DAY_CALM, picked.artwork()) {
        DayHeadline(stringResource(R.string.guide_training_headline))
        FlowRow(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(TrainingChoice.RUN, TrainingChoice.RIDE, TrainingChoice.STRENGTH).forEach { c -> KindChip(choiceName(c), choiceLook(c), c == picked) { picked = c } }
        }
        DayFacts(listOf(stringResource(R.string.guide_training_length) to "40 min", stringResource(R.string.guide_training_effort) to stringResource(R.string.guide_training_easy)))
    }
    Hint(Icons.Outlined.Watch, stringResource(R.string.guide_training_send))
}

/** Jak fungují kruhy: ukázkový kruh a tři kroky k vlastnímu. Stejné vysvětlení otevře i odkaz na stránce Kruhy. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CirclesExplained(settings: Settings) {
    val age by settings.ageStateFlow.collectAsStateWithLifecycle()
    SampleCard(stringResource(R.string.guide_circle_name), CardArt.People.tint ?: DAY_CALM, CardArt.People) { Members() }
    Spacer(Modifier.height(16.dp))
    NumberedStep(1, R.string.guide_circles_pair, R.string.guide_circles_pair_body)
    NumberedStep(2, R.string.guide_circles_new, R.string.guide_circles_new_body)
    NumberedStep(3, R.string.guide_circles_share, R.string.guide_circles_share_body) {
        FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ShareExample(R.string.guide_share_sleep, on = true)
            ShareExample(R.string.guide_share_steps, on = true)
            ShareExample(R.string.guide_share_route, on = false)
        }
    }
    Hint(Icons.Outlined.Lock, stringResource(R.string.guide_circles_private) + " " + stringResource(if (age == AgeState.MINOR) R.string.guide_circles_minor else R.string.guide_circles_child))
}

/** Kdo v ukázkovém kruhu co ukazuje: každý něco jiného, podle sebe. */
@Composable
private fun Members() = Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Member(R.string.guide_circle_first, CardArt.Family.tint, R.string.guide_circle_shares, R.string.guide_circle_share_first)
    Member(R.string.guide_circle_me, DAY_CALM, R.string.guide_circle_shares_me, R.string.guide_circle_share_mine)
    Member(R.string.guide_circle_second, CardArt.Day.tint, R.string.guide_circle_shares, R.string.guide_circle_share_second)
}

@Composable
private fun RowScope.Member(@StringRes name: Int, tint: Color?, @StringRes verb: Int, @StringRes shares: Int) =
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Bubble(tint ?: DAY_CALM) { Text(stringResource(name), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = it, maxLines = 1) }
        Text(stringResource(verb), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = SettingsMuted)
        Text(stringResource(shares), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White, textAlign = TextAlign.Center)
    }

@Composable
private fun Bubble(color: Color, size: Dp = 60.dp, content: @Composable (Color) -> Unit) =
    Box(Modifier.size(size).background(color.copy(alpha = 0.22f).compositeOver(SettingsSurface), CircleShape), contentAlignment = Alignment.Center) { content(color) }

/** Kudy data jdou: tři situace, každá s obrázkem, a co k tomu nastavit. */
@Composable
private fun DeliveryExplained(settings: Settings) {
    val age by settings.ageStateFlow.collectAsStateWithLifecycle()
    Situation(R.string.guide_delivery_wifi, R.string.guide_delivery_wifi_body, Icons.Outlined.Wifi, R.string.guide_node_wifi, SettingsGood, CardArt.Link)
    Situation(R.string.guide_delivery_server, R.string.guide_delivery_server_body, Icons.Outlined.Dns, R.string.guide_node_server, SettingsAccent, CardArt.Connection)
    Situation(R.string.guide_delivery_mailbox, R.string.guide_delivery_mailbox_body, Icons.Outlined.Inbox, R.string.guide_node_mailbox, SettingsWarn, CardArt.Mail, delivered = false)
    DaySection(stringResource(R.string.guide_delivery_setup))
    DayDetail(stringResource(if (age == AgeState.MINOR) R.string.guide_delivery_setup_minor else R.string.guide_delivery_setup_body))
    MoreInfo(stringResource(R.string.guide_delivery_more_body), stringResource(R.string.guide_delivery_more))
}

/** Cesta ode mě k Petrovi přes [through]; nedoručená zásilka ([delivered] = ne) zatím čeká uprostřed. */
@Composable
private fun Situation(@StringRes title: Int, @StringRes body: Int, icon: ImageVector, @StringRes through: Int, color: Color, artwork: Artwork, delivered: Boolean = true) {
    SettingsCard(stringResource(title), artwork = artwork) {
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, verticalAlignment = Alignment.CenterVertically) {
            PathNode(Icons.Outlined.PhoneAndroid, stringResource(R.string.guide_circle_me), DAY_CALM)
            PathLine(color)
            PathNode(icon, stringResource(through), color)
            PathLine(if (delivered) color else SettingsMuted.copy(alpha = 0.35f))
            PathNode(if (delivered) Icons.Outlined.PhoneAndroid else Icons.Outlined.MobileOff, stringResource(R.string.guide_circle_second), if (delivered) CardArt.Day.tint ?: DAY_CALM else SettingsMuted)
        }
        CardLead(stringResource(body))
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun PathNode(icon: ImageVector, label: String, color: Color) = Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Bubble(color, 44.dp) { Icon(icon, contentDescription = null, tint = it, modifier = Modifier.size(24.dp)) }
    Text(label, style = MaterialTheme.typography.labelMedium, color = SettingsSoft, maxLines = 1)
}

@Composable
private fun RowScope.PathLine(color: Color) = HorizontalDivider(Modifier.weight(1f).padding(start = 6.dp, end = 6.dp, bottom = 16.dp), thickness = 2.dp, color = color)

@Composable
private fun NumberedStep(number: Int, @StringRes title: Int, @StringRes body: Int, example: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(32.dp).background(DAY_CALM.copy(alpha = 0.2f), CircleShape), contentAlignment = Alignment.Center) {
            Text("$number", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = DAY_CALM)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, color = Color.White)
            Text(stringResource(body), style = MaterialTheme.typography.bodyMedium, color = SettingsSoft)
            example()
        }
    }

/** Jen obrázek volby, ne přepínač: v průvodci se nic opravdu nezapíná. */
@Composable
private fun ShareExample(@StringRes name: Int, on: Boolean) {
    val color = if (on) SettingsGood else SettingsMuted
    val label = stringResource(if (on) R.string.guide_share_on else R.string.guide_share_off, stringResource(name))
    Row(
        Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 6.dp).clearAndSetSemantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(if (on) Icons.Outlined.Check else Icons.Outlined.Close, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
        Text(stringResource(name), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = color)
    }
}

@Composable
private fun Sources(firstRun: Boolean, onPick: (SettingsPage) -> Unit) {
    SOURCES.forEach { page ->
        val texts = page.texts() ?: return@forEach
        RowsCard(page.artwork() ?: CardArt.Watch) { PageRow(texts.icon, stringResource(texts.title), stringResource(if (page == SettingsPage.OTHER_WATCHES) R.string.guide_sources_other else texts.body), SettingsSoft) { onPick(page) } }
        Spacer(Modifier.height(10.dp))
    }
    if (firstRun) DayNote(stringResource(R.string.guide_sources_again))
}

/** Odkaz na stránce Kruhy, který otevře jen vysvětlení kruhů a cesty dat. */
@Composable
internal fun CirclesGuideLink(settings: Settings) = GuideLink(R.string.guide_circles_open, R.string.guide_circles_title) {
    DayDetail(stringResource(R.string.guide_circles_body))
    Spacer(Modifier.height(12.dp))
    CirclesExplained(settings)
    DayHeadline(stringResource(R.string.guide_delivery_title), Modifier.padding(top = 28.dp, bottom = 4.dp))
    DayDetail(stringResource(R.string.guide_delivery_body))
    Spacer(Modifier.height(12.dp))
    DeliveryExplained(settings)
}

/** Odkaz na stránce Připojení: k čemu je server a schránka. */
@Composable
internal fun DeliveryGuideLink(settings: Settings) = GuideLink(R.string.guide_delivery_open, R.string.guide_delivery_title) {
    DayDetail(stringResource(R.string.guide_delivery_body))
    Spacer(Modifier.height(12.dp))
    DeliveryExplained(settings)
}

@Composable
private fun GuideLink(@StringRes label: Int, @StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    DayLink(label) { open = true }
    if (open) FullScreenDialog(stringResource(title), nested = false, onBack = { open = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp), content = content)
    }
}
