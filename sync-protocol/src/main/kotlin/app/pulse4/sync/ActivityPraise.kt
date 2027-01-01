package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Pochvala za sdílenou aktivitu, obsah zprávy [Kinds.ACTIVITY_PRAISE]. Jde jen majiteli aktivity. Nenese žádný text,
 * takže se přes ni nedá nikomu (třeba dítěti) nic napsat.
 *
 * @property rev pořadí změn téže pochvaly; vyšší vyhrává
 * @property given `false` = pochvala je vzatá zpět
 */
@Serializable
data class ActivityPraise(val activityId: String, val rev: Long, val given: Boolean) {
    fun encode(): String = Wire.json.encodeToString(this)

    /** Budoucí pořadí by znemožnilo pochvalu kdykoli změnit; hodiny telefonů se smějí lišit nejvýš o den. */
    fun isPlausible(nowMs: Long): Boolean = rev in 1..nowMs + CircleNote.MAX_AHEAD_MS

    companion object {
        /** Druh objektu ve zprávě i mezi přijatými objekty (autor = kdo chválí, id = vlastní aktivita). */
        const val OBJECT_TYPE = "praise"
        private const val MAX_ID = 128

        /** `null`, když zpráva nemá platný tvar. */
        fun parse(payload: String): ActivityPraise? =
            runCatchingCancellable { Wire.json.decodeFromString<ActivityPraise>(payload) }.getOrNull()
                ?.takeIf { it.activityId.isNotBlank() && it.activityId.length <= MAX_ID }
    }
}
