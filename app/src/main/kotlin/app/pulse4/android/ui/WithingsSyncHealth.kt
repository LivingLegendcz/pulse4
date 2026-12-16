package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.di.RoomWithingsSubAreaStore
import app.pulse4.withings.WithingsSubArea

@StringRes
internal fun withingsSubAreaNameRes(area: WithingsSubArea): Int = when (area) {
    WithingsSubArea.ECG -> R.string.withings_sub_ecg
    WithingsSubArea.DAILY_ACTIVITY -> R.string.withings_sub_daily_activity
    WithingsSubArea.SLEEP -> R.string.withings_sub_sleep
    WithingsSubArea.WORKOUTS -> R.string.withings_sub_workouts
}

/**
 * Když se při poslední synchronizaci Withings nenačetla některá dílčí oblast (EKG, denní aktivita, spánek,
 * tréninky), ukáže u každé, kdy se naposledy načíst podařila. Bez toho uživatel vidí čerstvou synchronizaci
 * a neví, že mu už týden nepřibývá spánek.
 */
@Composable
internal fun WithingsPartialSyncDetails(lastError: String?, states: List<AreaStateRow>, formatTime: (Long) -> String) {
    val failed = remember(lastError) { WithingsSubArea.failedIn(lastError) }
    failed.forEach { area ->
        val lastGoodMs = states.firstOrNull { it.area == RoomWithingsSubAreaStore.key(area) }?.lastSuccessMs
        val name = stringResource(withingsSubAreaNameRes(area))
        Text(
            if (lastGoodMs != null) stringResource(R.string.withings_sub_last_good, name, formatTime(lastGoodMs))
            else stringResource(R.string.withings_sub_never_good, name),
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFFFBBF24),
        )
    }
}
