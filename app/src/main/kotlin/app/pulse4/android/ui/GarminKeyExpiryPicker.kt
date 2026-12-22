package app.pulse4.android.ui

import android.app.DatePickerDialog
import android.content.Context
import android.content.DialogInterface
import app.pulse4.android.R
import java.time.LocalDate

/**
 * Výběr data vypršení osobního klíče Garmin (H2-11). Datum zadává uživatel podle portálu, takže se může splést,
 * nebo ho zadá u klíče, u kterého ho portál neuvádí. U uloženého data proto dialog nabízí i jeho smazání: bez něj
 * by karta držela varování „Klíč vypršel“ do té doby, než uživatel uloží klíč znovu.
 */
internal fun showGarminKeyExpiryPicker(
    context: Context,
    initial: LocalDate,
    canClear: Boolean,
    onPicked: (LocalDate) -> Unit,
    onCleared: () -> Unit,
) {
    val dialog = DatePickerDialog(
        context,
        { _, year, month, dayOfMonth -> onPicked(LocalDate.of(year, month + 1, dayOfMonth)) },
        initial.year,
        initial.monthValue - 1,
        initial.dayOfMonth,
    )
    if (canClear) {
        dialog.setButton(DialogInterface.BUTTON_NEUTRAL, context.getString(R.string.ui2_garmin_key_expiry_clear)) { _, _ -> onCleared() }
    }
    dialog.show()
}
