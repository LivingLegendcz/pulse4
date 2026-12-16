package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.AreaStateRow
import app.pulse4.withings.WithingsSubArea
import app.pulse4.withings.WithingsSubAreaStore

/**
 * Poslední úspěšné čtení dílčích oblastí Withings (EKG, denní aktivita, spánek, tréninky) v tabulce `area_state`
 * pod klíči `withings.sub.<OBLAST>`. Společný řádek `withings.WEIGHT` se posouvá i při selhání dílčího požadavku;
 * tyto řádky říkají, odkud se má která oblast po výpadku dočíst.
 */
internal class RoomWithingsSubAreaStore(private val db: AppDatabase) : WithingsSubAreaStore {
    override fun lastGoodMs(area: WithingsSubArea): Long? = db.areaStates().get(key(area))?.lastSuccessMs

    override fun markGood(area: WithingsSubArea, atMs: Long) =
        db.areaStates().put(AreaStateRow(key(area), null, atMs, atMs, null, null))

    companion object {
        fun key(area: WithingsSubArea): String = "withings.sub.${area.name}"
    }
}
