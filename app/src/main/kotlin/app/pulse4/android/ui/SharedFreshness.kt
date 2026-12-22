package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.data.NewestSharedDays
import app.pulse4.android.di.ServiceLocator
import app.pulse4.ui.SharedDataFreshness
import java.time.LocalDate
import kotlinx.coroutines.flow.map

/** Přečtený den nejnovějších dat; `null` uvnitř znamená „nic nesdílí“, chybějící obal „ještě se čte“. */
private class LoadedDay(val day: String?)

/**
 * Čerstvost dat, která mi kontakt [author] sdílí, pro pilulku člena na Dnešku (H1-V04). Počítá se ze dne
 * nejnovějších dat, ne z poslední přijaté zprávy. Dokud se den čte, pilulka nic netvrdí; „Zatím nic nesdílí“
 * by u kontaktu, který sdílí, při každém otevření obrazovky na okamžik lhalo.
 */
@Composable
internal fun rememberSharedFreshness(sl: ServiceLocator, author: String, today: LocalDate): SharedDataFreshness.Label {
    val loaded by remember(sl, author, today) { NewestSharedDays.flow(sl.db, author, today).map(::LoadedDay) }
        .collectAsStateWithLifecycle(initialValue = null)
    val current = loaded ?: return SharedDataFreshness.LOADING
    return SharedDataFreshness.of(current.day, today, fmt)
}
