package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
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
