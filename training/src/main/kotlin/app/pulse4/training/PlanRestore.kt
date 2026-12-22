package app.pulse4.training

/**
 * Vlastnictví plánu po změně identity (H2-05). Plán v tabulce vlastníka patří uživateli tohoto zařízení; po obnově
 * zálohy na novém telefonu nebo po založení nové identity ale jeho poslední revize nese původní `ownerId`, takže by
 * ho [PlanService] vlastníkovi nedovolil měnit a příjemci by sdílené revize odmítli. Převzetí nic nepřepisuje:
 * přidá novou revizi s novým vlastníkem, historie zůstává.
 */
object PlanOwnership {
    /** Revize, kterou plán přejde na [selfId]; `null`, když mu už patří. */
    fun adoption(head: PlanRevision, selfId: String, nowMs: Long): PlanRevision? {
        if (head.ownerId == selfId) return null
        return PlanRevision(
            planId = head.planId,
            ownerId = selfId,
            revision = head.revision + 1,
            parent = head.revision,
            authorId = selfId,
            createdAtMs = nowMs,
            workouts = head.workouts.map { it.rehomed(head.ownerId, selfId) },
            // Struktura jednotek se nemění, takže převzetí nekoliduje s žádným čekajícím návrhem.
            touchedIds = emptySet(),
        )
    }

    /** Převezme plán [planId] pro [selfId]; vrací novou revizi, nebo `null`, když plán neexistuje či už uživateli patří. */
    fun adopt(store: PlanStore, planId: String, selfId: String, nowMs: Long): PlanRevision? =
        store.head(planId)?.let { adoption(it, selfId, nowMs) }?.also(store::saveRevision)

    /** Jednotka patřící dřívějšímu vlastníkovi [from] přejde na [to]; jednotky jiných lidí se nemění. */
    internal fun ScheduledWorkout.rehomed(from: String, to: String): ScheduledWorkout = copy(
        athleteId = if (athleteId == from) to else athleteId,
        workout = if (workout.ownerId == from) workout.copy(ownerId = to) else workout,
    )
}

/**
 * Sloučení plánu ze zálohy s místním plánem, který se od zálohy změnil. Obnova místní revize nikdy nepřepisuje;
 * když se obě strany rozešly, doplní se do místního plánu jen to, co v záloze přibylo.
 */
object PlanMerge {
    /**
     * Táž revize na obou stranách: shodné číslo, předek, čas vzniku i obsah. Identitu vlastníka uvnitř revize mohla
     * mezitím přepsat migrace adres, proto se neporovnává text JSON.
     */
    fun sameRevision(a: PlanRevision, b: PlanRevision): Boolean =
        a.revision == b.revision && a.parent == b.parent && a.createdAtMs == b.createdAtMs && a.contentHash == b.contentHash

    /**
     * Revize, která do místního plánu doplní jednotky přidané v záloze po společném předkovi [ancestor]. Jednotky,
     * které místní plán od předka odstranil nebo změnil, zůstávají podle místního stavu (smazané se nevracejí).
     * `null` = není co doplnit.
     */
    fun merge(localHead: PlanRevision, backupHead: PlanRevision, ancestor: PlanRevision?, nowMs: Long): PlanRevision? {
        val known = localHead.workouts.mapTo(HashSet()) { it.id }
        ancestor?.workouts?.mapTo(known) { it.id }
        val added = with(PlanOwnership) {
            backupHead.workouts.filter { it.id !in known }.map { it.rehomed(backupHead.ownerId, localHead.ownerId) }
        }
        if (added.isEmpty()) return null
        return PlanRevision(
            planId = localHead.planId,
            ownerId = localHead.ownerId,
            revision = localHead.revision + 1,
            parent = localHead.revision,
            authorId = localHead.ownerId,
            createdAtMs = nowMs,
            workouts = localHead.workouts + added,
            touchedIds = added.mapTo(LinkedHashSet()) { it.id },
        )
    }
}
