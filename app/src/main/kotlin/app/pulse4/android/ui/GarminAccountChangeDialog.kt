package app.pulse4.android.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R

/**
 * Dotaz po přihlášení k jinému účtu Garmin Connect (H2-V03): data předchozího účtu ponechat, nebo odstranit.
 * Nejde zavřít bez volby; synchronizaci nového účtu z nastavení spustí až rozhodnutí.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun GarminAccountChangeDialog(busy: Boolean, onKeep: () -> Unit, onRemove: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.garmin_account_changed_title)) },
        text = { Text(stringResource(R.string.garmin_account_changed_text)) },
        confirmButton = {
            TextButton(onClick = onKeep, enabled = !busy) { Text(stringResource(R.string.garmin_account_changed_keep)) }
        },
        dismissButton = {
            TextButton(onClick = onRemove, enabled = !busy) {
                Text(stringResource(R.string.garmin_account_changed_remove), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
