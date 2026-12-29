package app.pulse4.android.ui

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.DataErasure
import app.pulse4.android.di.ErasurePreview
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sharing.AgeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val warning = Color(0xFFF59E0B)
private val muted = Color(0xFF94A3B8)
private const val PROGRESS_REFRESH_MS = 3_000L

@Composable
private fun NoticeCard(border: Color, content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, border.copy(alpha = 0.45f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

/**
 * Detail kruhu: členové, se kterými uživatel není spárovaný, od něj nic nedostanou (jeho aplikace pro ně nemá
 * ověřený klíč). Bez upozornění by sdílení „do kruhu“ vypadalo zapnuté pro všechny.
 */
@Composable
internal fun UnpairedMembersBanner(sl: ServiceLocator, groupId: String, refreshKey: Any?, onOpenPairing: () -> Unit) {
    val unpaired by io(groupId to refreshKey) { sl.shareService.unpairedRecipients(groupId) }
    val count = unpaired?.size ?: 0
    if (count == 0) return
    NoticeCard(warning) {
        Text(pluralStringResource(R.plurals.sharing_unpaired_members, count, count), fontWeight = FontWeight.Bold, color = Color.White)
        Text(stringResource(R.string.sharing_unpaired_members_explanation), style = MaterialTheme.typography.bodySmall, color = muted)
        TextButton(onClick = onOpenPairing) { Text(stringResource(R.string.sharing_pair_now)) }
    }
}

/** Příjemci, kteří se dva týdny neozvali: aplikace pro ně přestala vytvářet zprávy a ptá se, co dál. */
@Composable
internal fun SilentRecipientsCard(sl: ServiceLocator, nameOf: (String) -> String, onNotice: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val silent by io(tick) { sl.shareService.silentRecipients() }
    val retried = stringResource(R.string.sharing_silent_retry_done)
    val waiting = stringResource(R.string.sharing_silent_wait_done)
    silent.orEmpty().forEach { recipient ->
        val days = ((System.currentTimeMillis() - recipient.silentSinceMs) / DAY_MS).toInt().coerceAtLeast(1)
        NoticeCard(warning) {
            Text(stringResource(R.string.sharing_silent_title, nameOf(recipient.identity)), fontWeight = FontWeight.Bold, color = Color.White)
            Text(
                stringResource(R.string.sharing_silent_explanation, pluralStringResource(R.plurals.sharing_days, days, days)),
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { sl.shareService.retrySilentRecipient(recipient.identity) }
                        onNotice(retried)
                        tick++
                    }
                }) { Text(stringResource(R.string.sharing_silent_retry)) }
                OutlinedButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { sl.shareService.keepWaitingFor(recipient.identity) }
                        onNotice(waiting)
                        tick++
                    }
                }) { Text(stringResource(R.string.sharing_silent_wait)) }
            }
            ButtonNote(stringResource(R.string.note_silent))
        }
    }
}

private const val DAY_MS = 24L * 3600 * 1000

/**
 * „Smazat všechna moje data“ (Soukromí & Záloha). Nejdřív se odvolají sdílení a opustí kruhy, karta ukazuje, kolik
 * žádostí o odebrání už odešlo, a teprve potom nabídne smazání místních dat.
 */
@Composable
internal fun DataErasureCard(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val erasure = remember(sl) {
        DataErasure(sl.shareService, sl.outbox, sl.settings::getRaw, sl.settings::put) { sl.bridge.ensureStarted().deliveryHash }
    }
    var tick by remember { mutableStateOf(0) }
    val progress by io(tick) { erasure.progress() }
    var preview by remember { mutableStateOf<ErasurePreview?>(null) }
    var confirmWipe by remember { mutableStateOf(false) }
    var failures by remember { mutableStateOf<List<String>>(emptyList()) }
    val isMinor = sl.settings.ageState != AgeState.ADULT

    // Dokud žádosti čekají, stav se obnovuje sám.
    LaunchedEffect(progress?.startedAtMs) {
        while (progress != null) {
            delay(PROGRESS_REFRESH_MS)
            tick++
        }
    }

    NoticeCard(MaterialTheme.colorScheme.error) {
        Text(stringResource(R.string.sharing_erase_title), fontWeight = FontWeight.ExtraBold, color = Color.White)
        val state = progress
        if (state == null) {
            Text(stringResource(R.string.sharing_erase_intro), style = MaterialTheme.typography.bodySmall, color = muted)
            OutlinedButton(onClick = { scope.launch { preview = withContext(Dispatchers.IO) { erasure.preview() } } }) {
                Text(stringResource(R.string.sharing_erase_start), color = MaterialTheme.colorScheme.error)
            }
        } else {
            Text(
                stringResource(R.string.sharing_erase_progress, state.confirmed, state.total, state.onTheWay, state.waitingOnPhone),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White,
            )
            if (state.total > 0) {
                LinearProgressIndicator(progress = { (state.total - state.waitingOnPhone).toFloat() / state.total }, modifier = Modifier.fillMaxWidth())
            }
            Text(
                stringResource(if (state.everythingLeftPhone) R.string.sharing_erase_ready else R.string.sharing_erase_waiting),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.everythingLeftPhone) muted else warning,
            )
            failures.forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = warning) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { confirmWipe = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.sharing_erase_wipe)) }
                TextButton(onClick = { scope.launch { withContext(Dispatchers.IO) { erasure.forget() }; tick++ } }) {
                    Text(stringResource(R.string.sharing_erase_keep_data))
                }
            }
        }
    }

    preview?.let { p ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.sharing_erase_title), fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.sharing_erase_confirm_steps, p.ownGrants, p.circlesToLeave, p.circlesToHandOver))
                    Text(stringResource(R.string.sharing_erase_confirm_backup), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.sharing_erase_confirm_irreversible), style = MaterialTheme.typography.bodySmall, color = warning)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        preview = null
                        scope.launch {
                            failures = withContext(Dispatchers.IO) { erasure.begin(System.currentTimeMillis()) }
                            tick++
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.sharing_erase_confirm_button)) }
            },
            dismissButton = { TextButton(onClick = { preview = null }) { Text(stringResource(R.string.ui_zrusit)) } },
        )
    }

    if (confirmWipe) {
        val leftPhone = progress?.everythingLeftPhone ?: true
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text(stringResource(R.string.sharing_erase_wipe), fontWeight = FontWeight.ExtraBold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!leftPhone) Text(stringResource(R.string.sharing_erase_wipe_early), color = warning)
                    Text(stringResource(if (isMinor) R.string.sharing_erase_wipe_minor else R.string.sharing_erase_wipe_adult))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmWipe = false
                        scope.launch {
                            withContext(Dispatchers.IO) { wipeLocalData(ctx, sl, erasure, isMinor) }
                            tick++
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.sharing_erase_wipe)) }
            },
            dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text(stringResource(R.string.ui_zrusit)) } },
        )
    }
    Spacer(Modifier.height(4.dp))
}

/**
 * Dospělý účet: smaže se úložiště aplikace celé (databáze, klíče, identita) a aplikace skončí. Účet nezletilého:
 * smažou se zdravotní data a fronta; věkový zámek, rodinná vazba a kontakty zůstávají, aby mazání zámek neobešlo.
 */
private fun wipeLocalData(ctx: Context, sl: ServiceLocator, erasure: DataErasure, isMinor: Boolean) {
    if (isMinor) {
        // Připravená záloha je kopie mazaných dat: karta zálohy ji přestane nabízet a soubor zmizí s pracovní složkou.
        sl.backupController.discard()
        sl.offlineMaps.cancel()
        sl.settings.flushPendingWrites()
        DataErasure.signOutSources(sl)
        DataErasure.wipeHealthData(sl.db, DataErasure.healthDataDirs(ctx.noBackupFilesDir, ctx.cacheDir))
        sl.settings.reloadFromDb()
        sl.offlineMaps.refresh()
        erasure.forget()
    } else {
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).clearApplicationUserData()
    }
}
