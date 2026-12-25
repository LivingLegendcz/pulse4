package app.pulse4.android.di

import app.pulse4.android.data.AgeProfileManager
import app.pulse4.sharing.AgeProfileRecord
import app.pulse4.sharing.AgeSource
import app.pulse4.sharing.AgeState
import app.pulse4.sync.Wire

/** Raw settings JSON for a stored age declaration (what [AgeProfileManager] writes). */
internal fun ageRecordJson(state: AgeState): String =
    Wire.json.encodeToString(AgeProfileRecord.serializer(), AgeProfileRecord(state, AgeSource.DECLARED, 1L))

internal fun seedAge(raw: MutableMap<String, String>, state: AgeState) {
    raw[AgeProfileManager.KEY_AGE_V2] = ageRecordJson(state)
}
