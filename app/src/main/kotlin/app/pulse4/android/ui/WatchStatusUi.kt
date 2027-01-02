package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.di.GarminDirectStatus
import app.pulse4.android.di.WatchBattery
import app.pulse4.android.di.WatchLinkPhase
import app.pulse4.android.di.WatchListenPhase
import app.pulse4.domain.tr

/** Stav vybraných hodinek: krátce, jestli teď komunikují, a pod tím případně proč ne. [fix] = tlačítko, které to spraví. */
internal data class WatchState(val label: String, val color: Color, val detail: String? = null, val fix: String? = null) {
    companion object {
        private val CONNECTED get() = tr("Připojeno", "Connected")

        fun of(s: GarminDirectStatus, listen: WatchListenPhase, link: WatchLinkPhase): WatchState {
            val state = when {
                !s.permissionGranted -> WatchState(
                    tr("Chybí oprávnění", "Permission missing"), SettingsWarn,
                    tr("Bez oprávnění „Zařízení v okolí“ se k hodinkám nelze připojit.", "Connecting to the watch is not possible without the “Nearby devices” permission."),
                    fix = tr("Povolit „Zařízení v okolí“", "Allow “Nearby devices”"),
                )
                s.coexistenceMode -> ofListening(s.listen.enabled, listen)
                else -> ofLink(s.listen.enabled, link)
            }
            if (!s.running) return state
            return if (state.label == CONNECTED) state.copy(label = tr("Připojeno, čtu data", "Connected, reading data")) else WatchState(tr("Čtu data z hodinek…", "Reading data from the watch…"), SettingsAccent)
        }

        private fun ofListening(enabled: Boolean, phase: WatchListenPhase) = when {
            !enabled -> WatchState(tr("Čtení je vypnuté", "Reading is off"), SettingsWarn)
            phase == WatchListenPhase.CONNECTED -> WatchState(CONNECTED, SettingsGood)
            phase == WatchListenPhase.NO_WATCH_DATA -> WatchState(
                tr("Bez dat z hodinek", "No watch data"), SettingsWarn,
                tr(
                    "Vybrané zařízení se spojilo, ale data hodinek Garmin nenabízí. Zkouší se to dál. Když to potrvá, vyberte jiné hodinky.",
                    "The chosen device connected but does not offer Garmin watch data. Still trying. If this goes on, choose another watch.",
                ),
            )
            else -> away(radioOff = phase == WatchListenPhase.RADIO_OFF, stopped = phase == WatchListenPhase.OFF)
        }

        private fun ofLink(enabled: Boolean, phase: WatchLinkPhase) = when {
            !enabled -> WatchState(
                tr("Stálé spojení je vypnuté", "The permanent connection is off"), SettingsMuted,
                tr("Data se stahují jen občas a na tlačítko.", "Data downloads only now and then and with the button."),
            )
            phase == WatchLinkPhase.CONNECTED -> WatchState(CONNECTED, SettingsGood)
            phase == WatchLinkPhase.BUSY -> WatchState(tr("Drží je jiná aplikace", "Held by another app"), SettingsWarn, WatchCompanionTexts.BUSY)
            else -> away(radioOff = phase == WatchLinkPhase.RADIO_OFF, stopped = phase == WatchLinkPhase.OFF)
        }

        private fun away(radioOff: Boolean, stopped: Boolean) = when {
            radioOff -> WatchState(
                tr("Bluetooth je vypnutý", "Bluetooth is off"), SettingsWarn,
                tr("Jakmile bude zapnutý, hodinky se připojí samy.", "Once it is on, the watch connects by itself."),
                fix = tr("Zapnout Bluetooth", "Turn on Bluetooth"),
            )
            stopped -> WatchState(
                tr("Nepřipojeno", "Not connected"), SettingsWarn,
                tr("Čtení je zapnuté, ale teď neběží.", "Reading is turned on but not running now."),
                fix = tr("Spustit čtení", "Start reading"),
            )
            else -> WatchState(
                tr("Čekám na hodinky", "Waiting for the watch"), SettingsWarn,
                tr("Připojí se samy, až budou u telefonu.", "It connects by itself once it is near the phone."),
            )
        }
    }
}

/** První karta hodinek: které to jsou a jestli zrovna komunikují. Volby a vysvětlení patří do karet pod ní. */
@Composable
internal fun WatchStatusCard(s: GarminDirectStatus, state: WatchState, onFix: () -> Unit, onFind: () -> Unit, onSettings: () -> Unit, actions: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.5.dp, state.color.copy(alpha = 0.7f)),
        colors = CardDefaults.cardColors(containerColor = state.color.copy(alpha = 0.09f).compositeOver(SettingsSurface)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.cardArtwork(CardArt.Watch).fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp).background(state.color.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Watch, contentDescription = null, tint = state.color, modifier = Modifier.size(28.dp))
                }
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                    Text(tr("Vaše hodinky", "Your watch"), style = MaterialTheme.typography.labelSmall, color = SettingsMuted)
                    Text(s.name ?: s.address.orEmpty(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    Text(state.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = state.color)
                    s.battery?.let { Text(batteryLine(it, System.currentTimeMillis()), style = MaterialTheme.typography.bodySmall, color = if (it.percent <= LOW_BATTERY) SettingsWarn else SettingsSoft) }
                }
                FindButton(onFind)
            }
            val lines = listOfNotNull(state.detail) + if (s.coexistenceMode) {
                listOfNotNull(GarminDirectTexts.lastHeard(s.listen, activeFmt::time), GarminDirectTexts.listenFiles(s.listen, activeFmt::time))
            } else {
                listOfNotNull(s.lastSyncMs?.let(GarminDirectTexts::lastSync))
            }
            if (lines.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsSoft) }
            }
            state.fix?.let { OutlinedButton(onClick = onFix, modifier = Modifier.fillMaxWidth()) { Text(it) } }
            actions()
            HorizontalDivider(color = state.color.copy(alpha = 0.25f))
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onSettings).padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Tune, contentDescription = null, tint = SettingsAccent)
                Column(Modifier.weight(1f)) {
                    Text(tr("Nastavení hodinek", "Watch settings"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White)
                    Text(tr("Budíky, displej, zvuky a další", "Alarms, display, sounds and more"), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
                }
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = SettingsMuted)
            }
        }
    }
}

private const val LOW_BATTERY = 15
private const val BATTERY_FRESH_MS = 3 * 3_600_000L

/** Starší údaj má u sebe čas, aby nevypadal jako současný. */
internal fun batteryLine(b: WatchBattery, nowMs: Long): String =
    tr("Baterie ${b.percent} %", "Battery ${b.percent}%") + if (nowMs - b.atMs > BATTERY_FRESH_MS) " (${activeFmt.time(b.atMs)})" else ""

/** Malé tlačítko přímo u jména hodinek. */
@Composable
internal fun FindButton(onFind: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClickLabel = tr("Najít hodinky", "Find the watch"), onClick = onFind).padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(44.dp).background(SettingsAccent.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Radar, contentDescription = null, tint = SettingsAccent)
        }
        Text(tr("Najít", "Find"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = SettingsAccent)
    }
}
