package app.pulse4.android.di

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Sport
import app.pulse4.domain.czechName
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.fit.FitSessionIndex
import app.pulse4.fit.ParsedFit
import app.pulse4.fit.wholeOf

/**
 * Aktivity načtené přímo ze souboru dřív neměly uložený přesný druh, takže dechové cvičení nebo jóga byly jen „Ostatní
 * aktivita“ a víc úseků téhož druhu „Multisport“. Druh se doplní z uložené kopie souboru; vlastní názvy a úpravy zůstanou.
 */
internal object ActivityKindRepair {
    const val FLAG = "migration.activity_kinds_v1"
    private const val FILE_PREFIX = "fit-"
    private const val OLD_WHOLE = "Multisport ("

    fun run(store: ActivityImportStore, ids: List<String>, sessionsOf: (String) -> List<FitSessionIndex>): Int {
        var named = 0
        for (id in ids.filter { it.startsWith(FILE_PREFIX) && !ImportService.isMultisportLegId(it) }) {
            val sessions = runCatchingCancellable { sessionsOf(id.removePrefix(FILE_PREFIX)) }.getOrDefault(emptyList())
            if (sessions.isEmpty()) continue
            store.inTransaction {
                change(store, id) { if (sessions.size > 1) nameWhole(it, sessions) else name(it, sessions.first()) }
                if (sessions.size > 1) sessions.forEachIndexed { i, s -> change(store, "$id-s${i + 1}") { name(it, s) } }
            }
            named++
        }
        return named
    }

    /** Účet Garmin uvedl jen „jiná aktivita“; přesnější druh řekne soubor z hodinek, který k ní přišel. */
    fun fill(store: ActivityImportStore, id: String, session: ParsedFit) = change(store, id) { a ->
        if (a.garminType != null || session.kind == null) a else name(a, FitSessionIndex(session.sport, session.startMs, session.kind, session.profileName))
    }

    /** U oříznuté aktivity se mění celý originál, ořez i ostatní úpravy se na něj znovu použijí. */
    private fun change(store: ActivityImportStore, id: String, fix: (Activity) -> Activity) {
        val stored = store.edit(id)?.let(ActivityEditing::original) ?: store.get(id)?.json?.let(ActivityEditing::activity) ?: return
        val fixed = fix(stored)
        if (fixed != stored) ActivityEditing.put(store, fixed)
    }

    private fun name(a: Activity, s: FitSessionIndex): Activity {
        val kind = ActivityKinds.of(s.kind)
        val generic = a.sport.czechName()
        val title = a.title?.takeIf { it.isNotBlank() }
        return a.copy(
            garminType = s.kind,
            sport = kind?.sport?.takeIf { a.sport == Sport.OTHER } ?: a.sport,
            title = when {
                title == null -> s.profileName.takeIf { kind == null }
                // Úsek „2. Ostatní aktivita“ dostane jméno svého druhu.
                kind != null && ". $generic" in title -> title.removeSuffix(generic) + (ActivityKinds.specific(s.kind)?.name ?: generic)
                else -> title
            },
        )
    }

    private fun nameWhole(a: Activity, sessions: List<FitSessionIndex>): Activity {
        val (sport, kind) = wholeOf(sessions.map { it.sport to it.kind })
        if (kind == ActivityKinds.MULTISPORT) return a.copy(garminType = kind)
        return a.copy(
            garminType = kind,
            sport = sport,
            title = a.title?.takeUnless { it.startsWith(OLD_WHOLE) },
            tags = a.tags + ActivityKinds.PARTS_TAG,
        )
    }
}
