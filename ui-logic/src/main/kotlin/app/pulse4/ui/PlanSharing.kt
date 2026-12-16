package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sharing.isPlanOnly
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.ScheduledWorkout
import java.time.LocalDate

/**
 * Sdílení vlastního tréninkového plánu (H2-04). Plán se sdílí samostatným grantem ([isPlanOnly]) běžnou cestou
 * grantů: platí pro něj věk a souhlas zákonného zástupce, odvolání zruší čekající zprávy a odebere kopii plánu
 * u příjemce. Editory sdílení dat takové granty nevidí ([GrantEditor.directGrants]).
 */
object PlanShareEditor {
    /** Aktivní sdílení plánu [planId] vlastníkem [ownerId] (nejstarší první). */
    fun sharesOf(planId: String, grants: List<ShareGrant>, ownerId: String): List<ShareGrant> =
        grants.filter { it.active && it.ownerId == ownerId && it.isPlanOnly && planId in it.planRights }
            .sortedWith(compareBy<ShareGrant>({ it.createdAtMs }, { it.id }))

    /** Sdílení s vybranými kontakty jedním grantem; `null`, když není komu. */
    @Suppress("LongParameterList") // grant potřebuje ID, vlastníka, plán, příjemce, právo a čas vzniku
    fun direct(id: String, ownerId: String, planId: String, recipients: Set<String>, right: PlanRight, today: LocalDate, nowMs: Long): ShareGrant? {
        val targets = recipients - ownerId
        if (targets.isEmpty()) return null
        return ShareGrant(
            id = id, ownerId = ownerId, recipients = targets, fields = emptySet(), planRights = mapOf(planId to right),
            scope = TimeScope.continuousFrom(today), groupId = null, createdAtMs = nowMs,
        )
    }

    /**
     * Sdílení s kruhem: příjemci jsou jeho dnešní potvrzení členové. Kdo do kruhu přibude, dostane plán, až ho
     * vlastník potvrdí (stejně jako u sdílení dat v kruhu); `null`, když v kruhu není komu sdílet.
     */
    @Suppress("LongParameterList") // grant potřebuje ID, vlastníka, plán, kruh, právo a čas vzniku
    fun circle(id: String, ownerId: String, planId: String, group: Group, right: PlanRight, today: LocalDate, nowMs: Long): ShareGrant? {
        val targets = if (group.dissolved || ownerId !in group.members) emptySet() else group.activeMembers - ownerId
        if (targets.isEmpty()) return null
        return ShareGrant(
            id = id, ownerId = ownerId, recipients = targets, fields = emptySet(), planRights = mapOf(planId to right),
            scope = TimeScope.continuousFrom(today), groupId = group.id, createdAtMs = nowMs,
        )
    }

    /** Stejné sdílení s jiným právem k plánu. */
    fun withRight(grant: ShareGrant, planId: String, right: PlanRight): ShareGrant = grant.copy(planRights = grant.planRights + (planId to right))

    /** Kdo plán dostává a s jakým právem (nejvyšší ze všech sdílení), seřazeno podle identity. */
    fun audience(planId: String, shares: List<ShareGrant>, groups: Map<String, Group>): Map<String, PlanRight> {
        val out = sortedMapOf<String, PlanRight>()
        for (g in shares) {
            val right = g.planRight(planId) ?: continue
            for (r in MembershipPolicy.effectiveRecipients(g, g.groupId?.let(groups::get))) {
                out.merge(r, right) { a, b -> if (b.ordinal > a.ordinal) b else a }
            }
        }
        return out
    }
}

/** Co smí spolupracovník s cizím plánem dělat podle práva, které mu vlastník dal. */
object PlanRightActions {
    /** Zkopírovat trénink do vlastního plánu. */
    fun canCopy(right: PlanRight?): Boolean = right != null && right.ordinal >= PlanRight.COPY.ordinal

    /** Navrhnout změnu (přesun, smazání, nový trénink). */
    fun canPropose(right: PlanRight?): Boolean = right == PlanRight.PROPOSE || right == PlanRight.EDIT

    /** Změna z aktuální verze plánu se u vlastníka použije hned, bez schvalování. */
    fun appliesDirectly(right: PlanRight?): Boolean = right == PlanRight.EDIT

    /** Práva, která obrazovka sdílení nabízí, od nejmenšího. */
    val offered: List<PlanRight> = PlanRight.entries
}

/** Pohled na plán pro seznamy: nadcházející tréninky od nejbližšího, minulé od nejnovějšího. */
object PlanAgenda {
    data class Split(val upcoming: List<ScheduledWorkout>, val past: List<ScheduledWorkout>)

    fun split(plan: PlanRevision?, today: LocalDate): Split {
        val dated = plan?.workouts.orEmpty().map { it to runCatchingCancellable { LocalDate.parse(it.date) }.getOrNull() }
        val upcoming = dated.filter { (_, d) -> d == null || !d.isBefore(today) }.sortedWith(compareBy({ it.second ?: LocalDate.MAX }, { it.first.id }))
        val past = dated.filter { (_, d) -> d != null && d.isBefore(today) }.sortedWith(compareByDescending<Pair<ScheduledWorkout, LocalDate?>> { it.second }.thenBy { it.first.id })
        return Split(upcoming.map { it.first }, past.map { it.first })
    }
}

/**
 * Změny v návrhu tak, jak je ukazuje obrazovka (H2-04): co se přidá, přesune, upraví nebo smaže, s tréninkem, jak
 * vypadal v plánu, který máme před sebou. Trénink, který v plánu už není, má `before == null`.
 */
object PlanChanges {
    sealed interface Change {
        val workoutId: String
    }

    data class Added(val workout: ScheduledWorkout) : Change {
        override val workoutId: String get() = workout.id
    }

    /** Stejný trénink v jiný den. */
    data class Moved(val before: ScheduledWorkout?, val after: ScheduledWorkout) : Change {
        override val workoutId: String get() = after.id
    }

    /** Jiný obsah tréninku (kroky, název), případně i v jiný den. */
    data class Edited(val before: ScheduledWorkout?, val after: ScheduledWorkout) : Change {
        override val workoutId: String get() = after.id
    }

    data class Removed(override val workoutId: String, val before: ScheduledWorkout?) : Change

    fun describe(ops: List<PlanOp>, plan: PlanRevision?): List<Change> {
        val current = plan?.workouts.orEmpty().associateBy { it.id }
        return ops.map { op ->
            when (op) {
                is PlanOp.Add -> Added(op.workout)
                is PlanOp.Remove -> Removed(op.targetId, current[op.targetId])
                is PlanOp.Replace -> {
                    val before = current[op.workout.id]
                    if (before != null && before.workout == op.workout.workout) Moved(before, op.workout) else Edited(before, op.workout)
                }
            }
        }
    }

    /** Přesun tréninku na jiný den; `null`, když je den stejný nebo neplatný. */
    fun reschedule(workout: ScheduledWorkout, date: LocalDate): PlanOp? =
        date.toString().takeIf { it != workout.date }?.let { PlanOp.Replace(workout.copy(date = it)) }
}
