package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.brand.BrandActivityNow
import app.pulse4.android.brand.BrandSourceService
import app.pulse4.android.brand.BrandState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.brand.BrandLink
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandSource
import app.pulse4.brand.SourceBrand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty, kterými se značky liší. [signIn] = co dělat, když přestalo platit párování nebo přihlášení. */
internal class BrandTexts(
    @StringRes val lead: Int, @StringRes val add: Int, @StringRes val addNote: Int, @StringRes val signIn: Int, @StringRes val details: Int,
    /** Pod tlačítkem, dokud čtení běží. */
    @StringRes val runningNote: Int = R.string.brand_running_note,
    /** Tlačítko během přidávání i čtení, dokud není znám počet tréninků. */
    @StringRes val running: Int = R.string.brand_running,
    /** Kdy se čte samo. */
    @StringRes val readNote: Int = R.string.brand_read_note,
    @StringRes val failed: Int = R.string.brand_problem_failed,
)

internal fun SourceBrand.texts(): BrandTexts = when (this) {
    SourceBrand.COROS -> BrandTexts(
        R.string.brand_coros_lead, R.string.brand_coros_add, R.string.brand_coros_add_note, R.string.brand_coros_sign_in, R.string.brand_coros_details,
        runningNote = R.string.brand_coros_running_note, running = R.string.brand_coros_running, readNote = R.string.brand_coros_read_note, failed = R.string.brand_coros_failed,
    )
    SourceBrand.POLAR ->
        BrandTexts(R.string.brand_polar_lead, R.string.brand_add_watch, R.string.brand_polar_add_note, R.string.brand_polar_sign_in, R.string.brand_polar_details)
    SourceBrand.SUUNTO -> BrandTexts(
        R.string.suunto_lead, R.string.brand_add_watch, R.string.suunto_pairing_note, R.string.suunto_sign_in, R.string.suunto_details, R.string.suunto_running_note,
    )
}

/** Vlastní vysvětlení značky kolem tlačítka [button] pro přidání; bez něj je tu jen poznámka z [BrandTexts.addNote]. */
@Composable
private fun AddFrame(brand: SourceBrand, button: @Composable () -> Unit) = when (brand) {
    // Coros žádá, aby člověk před přihlášením věděl, co se uloží.
    SourceBrand.COROS -> Column {
        CardLead(stringResource(R.string.brand_coros_stored))
        WithNote(stringResource(brand.texts().addNote), button)
    }
    SourceBrand.POLAR -> WithNote(stringResource(brand.texts().addNote), button)
    SourceBrand.SUUNTO -> SuuntoPairingNote(button)
}

private fun BrandProblem.text(brand: SourceBrand): Int = when (this) {
    BrandProblem.NOT_FOUND -> R.string.brand_problem_not_found
    BrandProblem.SIGN_IN -> brand.texts().signIn
    BrandProblem.BUSY -> R.string.brand_problem_busy
    BrandProblem.UNSUPPORTED -> R.string.brand_problem_unsupported
    BrandProblem.FAILED -> brand.texts().failed
}

/** Hodinky značek mimo Garmin a Withings, každá na své kartě. */
@Composable
internal fun BrandSourcesSettings(sl: ServiceLocator) = SettingsPageColumn {
    sl.brandSources.all.filter { it.driver.link == BrandLink.ACCOUNT || HeartRateScanner.isAvailable() }.forEach { BrandCard(it) }
}

@Composable
private fun BrandCard(service: BrandSourceService) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    val now by service.now.collectAsStateWithLifecycle()
    val loaded by io(Triple(tick, now.running, service)) { service.state() }
    val state = loaded ?: return
    val gate = rememberBluetoothGate { notice = it }
    fun start(action: () -> Unit) {
        notice = null
        if (service.driver.link == BrandLink.ACCOUNT) action() else gate.ready(HeartRateScanner.permissions, action)
    }
    var finding by remember { mutableStateOf(false) }
    if (finding) WatchFinderDialog(service.finder, state.lastReadMs.takeIf { service.driver.link == BrandLink.BLUETOOTH }, below = { FinderNote(service.brand) }) { finding = false }
    if (now.choices.isNotEmpty()) BrandChoiceDialog(now.choices, service::answer)
    BrandCardContent(
        service.brand, state, now, notice,
        onSeek = { notice = null; gate.ready(HeartRateScanner.permissions) { finding = true } }.takeIf { HeartRateScanner.isAvailable() },
        onAdd = { start { service.connect() } },
        onRead = { start { service.readNow() } },
        onCancel = service::cancel,
        onForget = { scope.launch { withContext(Dispatchers.IO) { service.remove() }; tick++ } },
    )
}

@Composable
internal fun BrandCardContent(
    brand: SourceBrand, state: BrandState, now: BrandActivityNow, notice: String?, onSeek: (() -> Unit)?, onAdd: () -> Unit, onRead: () -> Unit, onCancel: () -> Unit, onForget: () -> Unit,
) = SettingsCard(brand.title, artwork = brand.artwork()) {
    val texts = brand.texts()
    val source = state.source
    val problem = state.problem.takeUnless { now.running }
    if (source != null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                StateHeading(source.name, if (problem == null) SettingsGood else SettingsWarn)
                listOfNotNull(
                    state.lastReadMs?.let { stringResource(R.string.withings_watch_last, activeFmt.time(it)) },
                    state.batteryPercent?.let { stringResource(R.string.brand_battery, it) },
                ).takeIf { it.isNotEmpty() }?.let { CardLead(it.joinToString(" · ")) }
            }
            onSeek?.let { FindButton(it) }
        }
    } else {
        CardLead(stringResource(texts.lead))
    }
    (notice ?: problem?.let { stringResource(it.text(brand)) })?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsWarn) }
    val add = source == null || state.problem == BrandProblem.SIGN_IN
    if (now.running) {
        val progress = now.progress
        WithNote(stringResource(texts.runningNote)) {
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                Text(if (progress == null) stringResource(texts.running) else stringResource(R.string.brand_progress, progress.done, progress.total))
            }
        }
    } else {
        if (add) AddFrame(brand) {
            Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) { Text(stringResource(texts.add)) }
        } else WithNote(stringResource(texts.readNote)) {
            Button(onClick = onRead, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.withings_watch_read)) }
        }
        if (source != null) WithNote(stringResource(R.string.brand_forget_note)) {
            OutlinedButton(onClick = onForget, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.brand_forget)) }
        }
    }
    MoreInfo(stringResource(texts.details))
}

/** Hodinky Coros zná Pulse4 jen z účtu, proto je nemůže odlišit od cizích. */
@Composable
internal fun FinderNote(brand: SourceBrand) {
    if (brand == SourceBrand.COROS) SettingsCard(stringResource(R.string.brand_coros_find_title), artwork = CardArt.Search) { CardLead(stringResource(R.string.brand_coros_find_note)) }
}

/** Poblízku je víc hodinek téže značky. */
@Composable
private fun BrandChoiceDialog(found: List<BrandSource>, onAnswer: (BrandSource?) -> Unit) = AlertDialog(
    onDismissRequest = { onAnswer(null) },
    title = { Text(stringResource(R.string.brand_choose_title)) },
    text = {
        Column {
            Text(stringResource(R.string.brand_choose_note))
            found.forEach { s -> TextButton(onClick = { onAnswer(s) }, modifier = Modifier.fillMaxWidth()) { Text(s.name) } }
        }
    },
    confirmButton = { TextButton(onClick = { onAnswer(null) }) { Text(stringResource(android.R.string.cancel)) } },
)
