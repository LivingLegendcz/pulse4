package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.OnboardingState
import app.pulse4.domain.PLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

/**
 * Výsledek čtení věkové brány pro UI.
 *
 * [state] je poslední úspěšně přečtený stav (`null`, dokud se ho nepodařilo přečíst ani jednou), [unreadable] říká,
 * že poslední čtení selhalo a brána se čte znovu. Chyba čtení (zamčená nebo nedostupná databáze) není „věk nezadán“:
 * dřív se mapovala na [OnboardingState.UNKNOWN], UI pak ukázalo úvodní volbu věku a tok skončil, takže se brána
 * nevzpamatovala ani po zotavení databáze.
 */
internal data class OnboardingRead(val state: OnboardingState?, val unreadable: Boolean)

internal object OnboardingReads {
    private const val FIRST_RETRY_MS = 1_000L
    private const val MAX_RETRY_MS = 30_000L
    private const val MAX_SHIFT = 5

    /** 1 s, 2 s, 4 s … nejvýš 30 s mezi pokusy. */
    fun retryDelayMs(attempt: Long): Long =
        (FIRST_RETRY_MS shl attempt.coerceIn(0L, MAX_SHIFT.toLong()).toInt()).coerceAtMost(MAX_RETRY_MS)

    /**
     * Čte [source] a po chybě ji čte znovu (s rostoucí prodlevou), místo aby skončila. Po chybě vydá poslední známý
     * stav s příznakem [OnboardingRead.unreadable]; dřív známý stav se chybou nikdy nezmění na jiný.
     */
    fun of(source: Flow<OnboardingState>, retryDelayMs: (Long) -> Long = ::retryDelayMs): Flow<OnboardingRead> = flow {
        var last: OnboardingState? = null
        // Chyby po sobě. Úspěšné čtení počítání vynuluje: počitadlo retryWhen roste po celou dobu sběru, takže by
        // se chyba po týdnu bezchybného běhu zkoušela znovu rovnou s nejdelší prodlevou.
        var failuresInARow = 0L
        val reads = source
            .map { state ->
                last = state
                failuresInARow = 0L
                OnboardingRead(state, unreadable = false)
            }
            .retryWhen { cause, _ ->
                PLog.w("AgeGate", cause) { "Age state unreadable (attempt ${failuresInARow + 1}); gate stays as last known, retrying" }
                emit(OnboardingRead(last, unreadable = true))
                delay(retryDelayMs(failuresInARow++))
                true
            }
        emitAll(reads)
    }
}

/**
 * Věkovou bránu se ještě ani jednou nepodařilo přečíst. Aplikace se nepustí dál ani se neptá na věk znovu; čtení
 * se samo opakuje a obrazovka zmizí, jakmile se stav přečte.
 */
@Composable
internal fun AgeStateUnreadableScreen() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.misc_age_state_unreadable_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        CircularProgressIndicator(modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.misc_age_state_unreadable_text),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
