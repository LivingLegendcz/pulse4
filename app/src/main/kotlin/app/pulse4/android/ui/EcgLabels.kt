package app.pulse4.android.ui

import androidx.annotation.StringRes
import app.pulse4.android.R
import app.pulse4.domain.EcgAfibClassification

/**
 * Jediný převod uložené klasifikace EKG (`ECG_AFIB`) na text. Hodnota je kód, ne práh: neprůkazný záznam se nesmí
 * ukázat jako nález fibrilace síní a neznámá klasifikace jako „v normě“.
 */
@StringRes
internal fun ecgAfibLabelRes(value: Double): Int = when (EcgAfibClassification.fromValue(value)) {
    EcgAfibClassification.NONE_DETECTED -> R.string.ecg_afib_none
    EcgAfibClassification.AFIB -> R.string.ecg_afib_detected
    EcgAfibClassification.INCONCLUSIVE -> R.string.ecg_afib_inconclusive
    EcgAfibClassification.UNKNOWN -> R.string.ecg_afib_unknown
}
