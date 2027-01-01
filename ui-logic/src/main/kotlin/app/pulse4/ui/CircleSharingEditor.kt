package app.pulse4.ui

import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sharing.isPlanOnly
import java.time.LocalDate
import kotlinx.serialization.Serializable

/** Výběr dat pro kruh: druhy a u aktivit podrobnosti nad souhrn ([GrantEditor.ACTIVITY_EXTRAS]). */
@Serializable
data class SharingChoice(val categories: Set<Category> = emptySet(), val extras: Set<Field> = emptySet()) {
    val isEmpty: Boolean get() = categories.isEmpty()

    companion object {
        /** „Zapnout vše“: opravdu všechno, i trasa a přesný čas. Potvrzení je proto jmenuje zvlášť. */
        val ALL = SharingChoice(Category.entries.toSet(), GrantEditor.ACTIVITY_EXTRAS)
    }
}

/**
 * Co uložení výběru udělá. Zúžení ([narrow], [revoke]) platí hned i u dítěte, rozšíření ([widen]) u něj schvaluje
 * rodič. [gained] a [lost] říkají, kdo co nově uvidí a kdo o co přijde; potvrzení je ukáže jmenovitě.
 */
data class CircleSharingPlan(
    val narrow: List<ShareGrant>,
    val revoke: List<String>,
    val widen: List<ShareGrant>,
    val gained: Map<String, Set<Category>>,
    val lost: Map<String, Set<Category>>,
    /** Podrobnosti aktivit, které někdo nově uvidí. */
    val newExtras: Set<Field>,
    /** Od kterého dne uvidí noví příjemci starší data. */
    val historyFrom: LocalDate?,
    /** Žádosti, na které rodič ještě neodpověděl a které už výběr nechce (id sdílení), a jejich druhy. */
    val withdraw: List<String> = emptyList(),
    val withdrawn: Set<Category> = emptySet(),
) {
    val isEmpty: Boolean get() = narrow.isEmpty() && revoke.isEmpty() && widen.isEmpty() && withdraw.isEmpty()
}

/** Co uživatel posílá do jednoho kruhu, jako jeden výběr místo jednotlivých sdílení. */
object CircleSharingEditor {
    const val HISTORY_DAYS = 60L

    /** Vlastní sdílení dat do kruhu [groupId]; sdílení tréninkového plánu sem nepatří. */
    fun grantsOf(activeGrants: List<ShareGrant>, groupId: String, ownerId: String): List<ShareGrant> =
        activeGrants.filter { it.active && it.groupId == groupId && it.ownerId == ownerId && !it.isPlanOnly }

    fun choiceOf(circleGrants: List<ShareGrant>): SharingChoice {
        val fields = circleGrants.flatMapTo(HashSet()) { it.fields }
        return SharingChoice(fields.mapTo(LinkedHashSet()) { it.category }, GrantEditor.activityExtrasOf(fields))
    }

    /**
     * Uložení výběru [choice]: ponechaným druhům zůstanou jejich pole, nové začnou jen denní hodnotou, jedno sdílení
     * na druh. Všechna sdílení kruhu pak platí pro [targets], tedy i pro členy, kteří přibyli později.
     *
     * [waiting] jsou u dítěte návrhy, na které rodič ještě neodpověděl. Co v nich už je, se nežádá podruhé; co se
     * v nich mění, nahradí tutéž žádost; co výběr nechce, se stáhne.
     */
    @Suppress("LongParameterList")
    fun plan(
        circleGrants: List<ShareGrant>,
        choice: SharingChoice,
        groupId: String,
        targets: Set<String>,
        ownerId: String,
        today: LocalDate,
        nowMs: Long,
        waiting: List<ShareGrant> = emptyList(),
        newId: () -> String,
    ): CircleSharingPlan {
        val narrow = ArrayList<ShareGrant>()
        val revoke = ArrayList<String>()
        val widen = ArrayList<ShareGrant>()
        for (grant in circleGrants) {
            val fields = fieldsAfter(grant.fields, choice)
            if (fields.isEmpty() && grant.planRights.isEmpty()) {
                revoke += grant.id
                continue
            }
            val kept = grant.copy(fields = grant.fields intersect fields)
            val wanted = grant.copy(fields = fields, recipients = if (fields.isEmpty()) grant.recipients else grant.recipients + targets)
            if (kept != grant) narrow += kept
            if (wanted != kept) widen += wanted
        }
        val stored = circleGrants.mapTo(HashSet()) { it.id }
        val asked = waiting.filter { it.id !in stored }.map { it.copy(fields = fieldsAfter(it.fields, choice), recipients = targets) }.filter { it.fields.isNotEmpty() }
        val held = choiceOf(circleGrants + asked).categories
        if (targets.isNotEmpty()) {
            widen += asked
            (choice.categories - held).sorted().mapTo(widen) { category ->
                ShareGrant(
                    id = newId(), ownerId = ownerId, recipients = targets,
                    fields = fieldsAfter(GrantEditor.defaultFieldsFor(category), choice),
                    scope = TimeScope.continuousFrom(today.minusDays(HISTORY_DAYS)), groupId = groupId, createdAtMs = nowMs,
                )
            }
        }
        val wantedIds = widen.mapTo(HashSet()) { it.id }
        val withdraw = waiting.filter { it.id !in wantedIds }
        widen.removeAll(waiting.toSet())
        val replaced = (narrow + widen).mapTo(HashSet()) { it.id } + revoke
        val after = circleGrants.filter { it.id !in replaced } + narrow.filter { n -> widen.none { it.id == n.id } } + widen
        return describe(CircleSharingPlan(narrow, revoke, widen, emptyMap(), emptyMap(), emptySet(), null, withdraw.map { it.id }, choiceOf(withdraw).categories), circleGrants, after)
    }

    private fun fieldsAfter(fields: Set<Field>, choice: SharingChoice): Set<Field> {
        val kept = fields.filterTo(LinkedHashSet()) { it.category in choice.categories }
        val activity = kept.filterTo(HashSet()) { it.category == Category.ACTIVITY }
        // Beze změny podrobností zůstanou pole tak, jak jsou, i starší „úplný záznam“.
        if (activity.isEmpty() || GrantEditor.activityExtrasOf(activity) == choice.extras) return kept
        return kept - activity + Field.ACT_SUMMARY + GrantEditor.activityExtrasOf(choice.extras)
    }

    private fun describe(plan: CircleSharingPlan, before: List<ShareGrant>, after: List<ShareGrant>): CircleSharingPlan {
        val had = seen(before)
        val has = seen(after)
        fun difference(a: Map<String, Set<Field>>, b: Map<String, Set<Field>>) = a.keys.sorted()
            .associateWith { id -> categories(a[id]) - categories(b[id]) }.filterValues { it.isNotEmpty() }
        val gained = difference(has, had)
        return plan.copy(
            gained = gained,
            lost = difference(had, has),
            newExtras = has.flatMapTo(LinkedHashSet()) { (id, fields) -> GrantEditor.activityExtrasOf(fields) - GrantEditor.activityExtrasOf(had[id].orEmpty()) },
            historyFrom = after.filter { g -> g.recipients.any { id -> gained[id].orEmpty().any { it in categories(g.fields) } } }
                .mapNotNull { g -> DayWindow.parse(g.scope.from) }.minOrNull(),
        )
    }

    private fun categories(fields: Set<Field>?): Set<Category> = fields.orEmpty().mapTo(sortedSetOf()) { it.category }

    private fun seen(grants: List<ShareGrant>): Map<String, Set<Field>> =
        grants.flatMap { g -> g.recipients.map { it to g.fields } }.groupBy({ it.first }, { it.second }).mapValues { it.value.flatten().toSet() }
}
