package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.di.ServiceLocator
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Milisekundy do příští půlnoci v [zone] (s malou rezervou, aby se nové datum spolehlivě přečetlo). */
internal fun millisUntilNextMidnight(now: ZonedDateTime): Long {
    val next = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
    return Duration.between(now, next).toMillis().coerceAtLeast(0L) + 1_000L
}

/**
 * Dnešní datum, které se samo přepne o půlnoci. `remember { LocalDate.now() }` si „dnes“ pamatoval, dokud
 * obrazovka žila, takže po půlnoci filtr „Dnes“ ukazoval včerejšek (audit C-21).
 */
@Composable
internal fun rememberCurrentDate(zone: ZoneId): State<LocalDate> = produceState(LocalDate.now(zone), zone) {
    while (true) {
        value = LocalDate.now(zone)
        // Nejvýš po hodině znovu ověřit (změna času / pásma, uspání zařízení), jinak přesně o půlnoci.
        delay(minOf(millisUntilNextMidnight(ZonedDateTime.now(zone)), 3_600_000L))
    }
}

/** Pásmo z Nastavení jako stav: obrazovky se po jeho změně přepočítají bez restartu (H1-13). */
@Composable
internal fun rememberSettingsZone(sl: ServiceLocator): ZoneId {
    val zoneId by sl.settings.zoneIdFlow.collectAsStateWithLifecycle()
    return remember(zoneId) { runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault()) }
}

/**
 * Dnešek v pásmu z Nastavení, který se přepne o půlnoci i po změně pásma (H1-13). Obrazovky dřív počítaly
 * `LocalDate.now()` jednou při vstupu, takže po půlnoci nebo po návratu z pozadí ukazovaly včerejšek.
 */
@Composable
internal fun rememberToday(sl: ServiceLocator): State<LocalDate> = rememberCurrentDate(rememberSettingsZone(sl))
