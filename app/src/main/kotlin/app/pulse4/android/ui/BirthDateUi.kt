package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sharing.AgeState
import app.pulse4.ui.BirthDateInput
import app.pulse4.ui.BirthDatePolicy
import app.pulse4.ui.MinorModePolicy
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Datum narození (ISO). Zůstává jen v nastavení tohoto zařízení: nesdílí se, neposílá a nepatří do zálohy. */
internal const val KEY_BIRTH_DATE = "age.birthDate"

/** Kolikrát už uživatel datum narození opravil (viz [BirthDatePolicy.MAX_CORRECTIONS]). */
internal const val KEY_BIRTH_DATE_CORRECTIONS = "age.birthDateCorrections"

internal fun Settings.birthDateCorrections(): Int = getRaw(KEY_BIRTH_DATE_CORRECTIONS)?.toIntOrNull() ?: 0

/** Výsledek uložení data narození. */
internal enum class BirthDateOutcome { SAVED, REJECTED }

/**
 * Promítne zadané datum do stávajícího věkového modelu a uloží ho do zařízení. [declareAge] je jediná cesta
 * ke změně věku (`ShareService.declareAge`), takže pravidla věkového zámku platí beze změny.
 *
 * První zadání nastaví ADULT nebo MINOR. Oprava ([correction]) spotřebuje jedinou povolenou opravu a na
 * dospělého přepne jen tehdy, když to věkový model ještě dovolí (žádný rodič vazbu nepotvrdil); jinak vrací
 * [BirthDateOutcome.REJECTED] a stav se nemění.
 */
internal fun applyBirthDate(
    settings: Settings,
    declareAge: (AgeState) -> Boolean,
    date: LocalDate,
    correction: Boolean,
    today: LocalDate = LocalDate.now(),
): BirthDateOutcome {
    val target = BirthDatePolicy.ageState(date, today)
    val ok = if (correction) {
        val used = settings.birthDateCorrections()
        val allowed = BirthDatePolicy.canCorrect(settings.ageProfileManager.guardianLinkEverVerified(), used)
        if (allowed) settings.put(KEY_BIRTH_DATE_CORRECTIONS, (used + 1).toString())
        // Opravené datum nezletilého nic nemění: čeká se dál na rodiče.
        allowed && (target != AgeState.ADULT || declareAge(AgeState.ADULT))
    } else {
        // Příznak uvítání předem, aby ho Root viděl hned po změně stavu věku.
        settings.markWelcomePending(true)
        declareAge(target).also { if (!it) settings.markWelcomePending(false) }
    }
    if (ok) settings.put(KEY_BIRTH_DATE, BirthDatePolicy.toStored(date))
    return if (ok) BirthDateOutcome.SAVED else BirthDateOutcome.REJECTED
}

/**
 * Neutrální zadání věku (Google Play Families): tři volná pole den, měsíc, rok. Nic není předvyplněné
 * a obrazovka neříká, co z odpovědi plyne. Před uložením se datum ukáže slovy, aby se chytil překlep.
 *
 * [onCancel] je jen u opravy z čekací obrazovky; [onDone] dostane výsledek po uložení.
 */
@Composable
internal fun BirthDateEntryScreen(
    sl: ServiceLocator,
    correction: Boolean,
    onCancel: (() -> Unit)? = null,
    onDone: (BirthDateOutcome) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var day by rememberSaveable { mutableStateOf("") }
    var month by rememberSaveable { mutableStateOf("") }
    var year by rememberSaveable { mutableStateOf("") }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val input = BirthDatePolicy.parse(day, month, year, LocalDate.now())

    if (confirming && input is BirthDateInput.Valid) {
        BirthDateConfirmDialog(
            date = input.date,
            onConfirm = {
                confirming = false
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        applyBirthDate(sl.settings, { sl.shareService.declareAge(it) }, input.date, correction)
                    }
                    failed = outcome == BirthDateOutcome.REJECTED
                    onDone(outcome)
                }
            },
            onDismiss = { confirming = false },
        )
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BirthDateHeader()
        BirthDateFields(
            day = day,
            month = month,
            year = year,
            onDay = { day = it },
            onMonth = { month = it },
            onYear = { year = it },
        )
        if (input == BirthDateInput.Invalid) {
            Spacer(Modifier.height(8.dp))
            EntryError(R.string.play_birth_invalid)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = { confirming = true },
            enabled = input is BirthDateInput.Valid,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.play_birth_continue), fontWeight = FontWeight.Bold) }
        if (onCancel != null) {
            TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.play_birth_back), color = EntryMuted)
            }
        }
        if (failed) {
            Spacer(Modifier.height(8.dp))
            EntryError(R.string.play_birth_save_failed)
        }
    }
}

/** Záhlaví zadání: jen o co jde a kde datum zůstane, nic o tom, co z odpovědi plyne. */
@Composable
private fun BirthDateHeader() {
    Icon(Icons.Outlined.CalendarToday, contentDescription = null, tint = EntryAccent, modifier = Modifier.size(44.dp))
    Spacer(Modifier.height(14.dp))
    Text(
        stringResource(R.string.play_birth_title),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.ExtraBold,
        color = Color.White,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(10.dp))
    Text(
        stringResource(R.string.play_birth_body),
        style = MaterialTheme.typography.bodyMedium,
        color = EntrySoft,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(24.dp))
}

@Composable
private fun EntryError(text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun BirthDateFields(
    day: String,
    month: String,
    year: String,
    onDay: (String) -> Unit,
    onMonth: (String) -> Unit,
    onYear: (String) -> Unit,
) {
    val monthFocus = remember { FocusRequester() }
    val yearFocus = remember { FocusRequester() }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DigitsField(day, R.string.play_birth_day, DAY_MONTH_DIGITS, Modifier.weight(1f)) {
            onDay(it)
            if (it.length == DAY_MONTH_DIGITS) monthFocus.requestFocus()
        }
        DigitsField(month, R.string.play_birth_month, DAY_MONTH_DIGITS, Modifier.weight(1f).focusRequester(monthFocus)) {
            onMonth(it)
            if (it.length == DAY_MONTH_DIGITS) yearFocus.requestFocus()
        }
        DigitsField(year, R.string.play_birth_year, YEAR_DIGITS, Modifier.weight(YEAR_FIELD_WEIGHT).focusRequester(yearFocus), onYear)
    }
}

/** Číselné pole bez předvyplněné hodnoty; propustí jen číslice do dané délky. */
@Composable
private fun DigitsField(value: String, label: Int, maxDigits: Int, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { typed -> onChange(typed.filter(Char::isDigit).take(maxDigits)) },
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

@Composable
private fun BirthDateConfirmDialog(date: LocalDate, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val formatted = remember(date) { date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.play_birth_confirm_title)) },
        text = { Text(stringResource(R.string.play_birth_confirm_body, formatted)) },
        confirmButton = { Button(onClick = onConfirm) { Text(stringResource(R.string.play_birth_confirm_yes)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.play_birth_confirm_edit)) } },
    )
}

/**
 * Oprava data narození na čekací obrazovce nezletilého místo dřívějšího potvrzení „jsem dospělý".
 * Nabízí se jednou a jen dokud žádný rodič vazbu nepotvrdil; otevírá stejné neutrální zadání.
 */
@Composable
internal fun BirthDateCorrectionEntry(everVerified: Boolean?, correctionsUsed: Int?, onOpen: () -> Unit) {
    val used = correctionsUsed ?: return
    if (BirthDatePolicy.canCorrect(everVerified, used)) {
        Spacer(Modifier.height(18.dp))
        TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.play_birth_correct), color = EntryMuted)
        }
    } else if (BirthDatePolicy.correctionUsedUp(everVerified, used)) {
        Spacer(Modifier.height(18.dp))
        Text(
            stringResource(R.string.play_birth_correct_used),
            style = MaterialTheme.typography.bodySmall,
            color = EntryMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Google code scanner se spouští jen u potvrzeně dospělého (viz [MinorModePolicy]). */
@Composable
internal fun rememberGoogleScannerAllowed(sl: ServiceLocator): Boolean {
    val ageState by sl.settings.ageStateFlow.collectAsStateWithLifecycle()
    return MinorModePolicy.googleScannerAllowed(ageState)
}

/** Náhrada tlačítka skeneru v režimu nezletilého: kód se ukáže dospělému nebo vloží jako text. */
@Composable
internal fun NoScannerHint(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = EntrySoft)
}

private const val DAY_MONTH_DIGITS = 2
private const val YEAR_DIGITS = 4
private const val YEAR_FIELD_WEIGHT = 1.4f
private val EntryAccent = Color(0xFF2DD4BF)
private val EntrySoft = Color(0xFFCBD5E1)
private val EntryMuted = Color(0xFF94A3B8)
