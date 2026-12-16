package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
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
 *
 * Kontrola běží jen při obrazovce v popředí a znovu se provede při každém návratu do popředí (H1-13): `delay`
 * v uspaném telefonu neběží, takže samotný časovač by po noci v kapse „dnes“ opravil až s hodinovým zpožděním.
 */
@Composable
internal fun rememberCurrentDate(zone: ZoneId): State<LocalDate> {
    val lifecycleOwner = LocalLifecycleOwner.current
    return produceState(LocalDate.now(zone), zone, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                value = LocalDate.now(zone)
                // Nejvýš po hodině znovu ověřit (změna času / pásma), jinak přesně o půlnoci.
                delay(minOf(millisUntilNextMidnight(ZonedDateTime.now(zone)), 3_600_000L))
            }
        }
    }
}

/** Pásmo z Nastavení jako stav: obrazovky se po jeho změně přepočítají bez restartu (H1-13). */
@Composable
internal fun rememberSettingsZone(sl: ServiceLocator): ZoneId {
    val zoneId by sl.settings.zoneIdFlow.collectAsStateWithLifecycle()
    return remember(zoneId) { runCatchingCancellable { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault()) }
}

/**
 * Dnešek v pásmu z Nastavení, který se přepne o půlnoci i po změně pásma (H1-13). Obrazovky dřív počítaly
 * `LocalDate.now()` jednou při vstupu, takže po půlnoci nebo po návratu z pozadí ukazovaly včerejšek.
 */
@Composable
internal fun rememberToday(sl: ServiceLocator): State<LocalDate> = rememberCurrentDate(rememberSettingsZone(sl))
