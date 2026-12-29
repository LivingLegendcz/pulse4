package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.Provider
import app.pulse4.domain.Tr
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sharing.isPlanOnly
import java.time.LocalDate

/**
 * Čistá JVM logika pro vytváření a úpravy [ShareGrant] na všech 3 místech aplikace
 * (GroupsScreen, SettingsHubScreen, SharingOverviewScreen).
 *
 * Zaručuje princip nejmenšího oprávnění: nikdy tiše nerozšíří pole ani neodvolá cizí grant.
 */
object GrantEditor {
    val SENSITIVE_ACTIVITY_FIELDS: Set<Field> = setOf(
        Field.ACT_ROUTE,
        Field.ACT_FULL_RECORD,
        Field.ACT_EXACT_TIME,
    )

    enum class SourceChoice(private val labelText: Tr, val providers: Set<Provider>?) {
        ALL(Tr("Všechny zdroje", "All sources"), null),
        WITHINGS_ONLY(Tr("Pouze Withings", "Withings only"), setOf(Provider.WITHINGS_API)),
        GARMIN_ONLY(Tr("Pouze Garmin", "Garmin only"), setOf(Provider.GARMIN_PERSONAL, Provider.GARMIN_EXTENDED, Provider.GARMIN_DIRECT)),
        WITHINGS_AND_GARMIN(
            Tr("Withings + Garmin"),
            setOf(Provider.WITHINGS_API, Provider.GARMIN_PERSONAL, Provider.GARMIN_EXTENDED, Provider.GARMIN_DIRECT),
        ),
        ;

        val label: String get() = labelText()
    }

    fun fieldsOf(category: Category): Set<Field> =
        Field.entries.filter { it.category == category }.toSet()

    /**
     * Co zapnutí kategorie sdílí: jen denní hodnotu, kterou obrazovky příjemce umějí zobrazit. Podrobné řady, skóre
     * a tělesný tuk by u příjemce jen ležely, proto se samy nepřidávají (granty, které je už obsahují, si je nechají).
     * UX-6: Nové sdílení aktivit začíná pouze souhrnem; citlivá pole vyžadují výslovnou volbu.
     */
    fun defaultFieldsFor(category: Category): Set<Field> = when (category) {
        Category.SLEEP -> setOf(Field.SLEEP_DURATION)
        Category.BODY_BATTERY -> setOf(Field.BB_LAST)
        Category.HEART_RATE -> setOf(Field.HR_DAILY)
        Category.HRV -> setOf(Field.HRV_DAILY)
        Category.ACTIVITY -> setOf(Field.ACT_SUMMARY)
        Category.BODY_COMPOSITION -> setOf(Field.WEIGHT)
    }

    /** Podrobnosti aktivit, které editory nabízejí jako zaškrtávací volby (nad rámec souhrnu). */
    val ACTIVITY_EXTRAS: Set<Field> = setOf(Field.ACT_CHARTS, Field.ACT_ROUTE, Field.ACT_EXACT_TIME)

    /**
     * Zaškrtnuté volby odpovídající polím grantu. Starší „úplný záznam“ se vždy posílal jen jako trasa (soubor FIT se
     * nepřikládá), proto se v editoru ukáže a uloží jako trasa, aby ho šlo odškrtnout.
     */
    fun activityExtrasOf(fields: Set<Field>): Set<Field> = buildSet {
        addAll(fields.intersect(ACTIVITY_EXTRAS))
        if (Field.ACT_FULL_RECORD in fields) add(Field.ACT_ROUTE)
    }

    fun sourceChoiceFrom(sources: Set<Provider>?): SourceChoice? {
        if (sources == null) return SourceChoice.ALL
        val hasWithings = Provider.WITHINGS_API in sources
        val hasGarmin = Provider.GARMIN_PERSONAL in sources || Provider.GARMIN_EXTENDED in sources || Provider.GARMIN_DIRECT in sources
        return when {
            hasWithings && hasGarmin -> SourceChoice.WITHINGS_AND_GARMIN
            hasWithings && !hasGarmin -> SourceChoice.WITHINGS_ONLY
            !hasWithings && hasGarmin -> SourceChoice.GARMIN_ONLY
            else -> null
        }
    }

    fun resolveSources(
        choice: SourceChoice?,
        originalSources: Set<Provider>?,
        sourceModified: Boolean,
    ): Set<Provider>? = if (!sourceModified) originalSources else choice?.providers

    // --- S1: Přepínač kategorie v kruhu (GroupsScreen) ---

    sealed interface GroupToggleResult {
        data class Save(val grant: ShareGrant) : GroupToggleResult
        data class Revoke(val grantId: String) : GroupToggleResult
        data object Noop : GroupToggleResult
    }

    /** S1: Páruje výhradně granty patřící tomuto kruhu (`g.groupId == groupId`). */
    fun findGroupCategoryGrant(
        activeGrants: List<ShareGrant>,
        groupId: String?,
        category: Category,
    ): ShareGrant? {
        if (groupId == null) return null
        val catFields = fieldsOf(category)
        return activeGrants.firstOrNull { g ->
            g.active && g.groupId == groupId && g.fields.intersect(catFields).isNotEmpty()
        }
    }

    /** S1: Informativní počet členů kruhu, kteří danou kategorii už dostávají jinou cestou. */
    fun otherCoverageRecipients(
        activeGrants: List<ShareGrant>,
        groupId: String?,
        targetRecipients: Set<String>,
        category: Category,
    ): Set<String> {
        val catFields = fieldsOf(category)
        return activeGrants
            .filter { g -> g.active && g.groupId != groupId && g.fields.intersect(catFields).isNotEmpty() }
            .flatMap { it.recipients }
            .toSet()
            .intersect(targetRecipients)
    }

    fun toggleGroupCategory(
        activeGrants: List<ShareGrant>,
        groupId: String?,
        category: Category,
        enable: Boolean,
        targetRecipients: Set<String>,
        ownerId: String,
        today: LocalDate,
        nowMs: Long,
        sources: Set<Provider>?,
        newGrantId: String,
        extraActivityFields: Set<Field> = emptySet(),
    ): GroupToggleResult {
        if (groupId == null) return GroupToggleResult.Noop
        if (!enable) {
            val existing = findGroupCategoryGrant(activeGrants, groupId, category) ?: return GroupToggleResult.Noop
            val remaining = existing.fields - fieldsOf(category)
            return if (remaining.isEmpty()) {
                GroupToggleResult.Revoke(existing.id)
            } else {
                GroupToggleResult.Save(existing.copy(fields = remaining))
            }
        }
        if (targetRecipients.isEmpty()) return GroupToggleResult.Noop
        val fields = if (category == Category.ACTIVITY) {
            defaultFieldsFor(category) + activityExtrasOf(extraActivityFields)
        } else {
            defaultFieldsFor(category)
        }
        return GroupToggleResult.Save(
            ShareGrant(
                id = newGrantId,
                ownerId = ownerId,
                recipients = targetRecipients,
                fields = fields,
                scope = TimeScope.continuousFrom(today.minusDays(60)),
                groupId = groupId,
                createdAtMs = nowMs,
                sources = sources,
            )
        )
    }

    // --- S2: Globální profil přímého sdílení (SettingsHubScreen) ---

    data class GlobalFormState(
        val enabledCategories: Set<Category>,
        val selectedRecipients: Set<String>,
        val extraActivityFields: Set<Field> = emptySet(),
        val sources: Set<Provider>? = null,
        val sourceChoice: SourceChoice? = SourceChoice.ALL,
        val incompatibleDirectGrants: Boolean = false,
    )

    data class GlobalSaveDiff(
        val newlySharedRecipients: Set<String>,
        val removedRecipients: Set<String>,
        val newlyAddedCategories: Set<Category>,
        val removedCategories: Set<Category>,
        val addedByRecipient: Map<String, Set<Category>> = emptyMap(),
        val removedByRecipient: Map<String, Set<Category>> = emptyMap(),
        val sourcesChanged: Boolean = false,
        val activityFieldsChanged: Boolean = false,
        val hasChanges: Boolean = false,
        val oldScope: TimeScope? = null,
        val newScope: TimeScope? = null,
        val scopeChanged: Boolean = false,
        val scopeWidened: Boolean = false,
        val widenedFromScopes: List<TimeScope> = emptyList(),
        val planRightsWidened: Boolean = false,
        val widenedPlanIds: Set<String> = emptySet(),
        /**
         * Komu uložení dá vyšší právo k tréninkovému plánu, než měl dosud (příjemce → plán → nové právo). Sloučený
         * grant nese jedna práva pro všechny příjemce, takže nově přidaný příjemce by práva těch dosavadních dostal
         * také; potvrzení to musí říct jmenovitě (šestý audit, nález 43).
         */
        val planRightsGained: Map<String, Map<String, PlanRight>> = emptyMap(),
        /** Starší dny, které uložení zpřístupní příjemcům, kteří nově něco uvidí (prázdné bez dnešního data). */
        val revealedHistory: List<RevealedHistory> = emptyList(),
    )

    fun isScopeWider(resulting: TimeScope, baseline: TimeScope): Boolean {
        val rFrom = resulting.from?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
        val bFrom = baseline.from?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
        if (rFrom != null && bFrom != null && rFrom.isBefore(bFrom)) return true
        return when (baseline.kind) {
            TimeScope.Kind.ONCE -> {
                if (resulting.kind != TimeScope.Kind.ONCE) {
                    true
                } else {
                    val rTo = resulting.to?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
                    val bTo = baseline.to?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
                    rTo != null && bTo != null && rTo.isAfter(bTo)
                }
            }
            TimeScope.Kind.FROM -> resulting.kind == TimeScope.Kind.CONTINUOUS
            TimeScope.Kind.CONTINUOUS -> false
        }
    }

    fun widenedPlanIdsAgainst(resulting: Map<String, PlanRight>, baseline: Map<String, PlanRight>): Set<String> {
        if (resulting.isEmpty()) return emptySet()
        val widened = LinkedHashSet<String>()
        for ((planId, right) in resulting) {
            val prev = baseline[planId]
            if (prev == null || right.ordinal > prev.ordinal) {
                widened += planId
            }
        }
        return widened
    }

    fun preservedGlobalScope(existingDirectGrants: List<ShareGrant>, today: LocalDate): TimeScope {
        if (existingDirectGrants.isEmpty()) return TimeScope.continuousFrom(today.minusDays(7))
        if (existingDirectGrants.size == 1) return existingDirectGrants.first().scope
        val earliestFrom = existingDirectGrants
            .mapNotNull { it.scope.from?.let { f -> runCatchingCancellable { LocalDate.parse(f) }.getOrNull() } }
            .minOrNull()
            ?: today.minusDays(7)
        if (existingDirectGrants.all { it.scope.kind == TimeScope.Kind.ONCE }) {
            val latestTo = existingDirectGrants
                .mapNotNull { it.scope.to?.let { t -> runCatchingCancellable { LocalDate.parse(t) }.getOrNull() } }
                .maxOrNull()
                ?: today
            return TimeScope.once(earliestFrom, latestTo)
        }
        val kind = if (existingDirectGrants.all { it.scope.kind == TimeScope.Kind.FROM }) {
            TimeScope.Kind.FROM
        } else {
            TimeScope.Kind.CONTINUOUS
        }
        return TimeScope(kind, earliestFrom.toString())
    }

    fun mergedPlanRights(existingDirectGrants: List<ShareGrant>): Map<String, PlanRight> {
        if (existingDirectGrants.isEmpty()) return emptyMap()
        val merged = LinkedHashMap<String, PlanRight>()
        for (grant in existingDirectGrants) {
            for ((planId, right) in grant.planRights) {
                val prev = merged[planId]
                if (prev == null || right.ordinal > prev.ordinal) {
                    merged[planId] = right
                }
            }
        }
        return merged
    }

    /**
     * S2: Pracuje výhradně s přímými granty (`groupId == null`). Sdílení tréninkového plánu ([isPlanOnly]) sem nepatří:
     * globální profil by ho jinak sloučil se sdílením dat a při uložení odvolal.
     */
    fun directGrants(activeGrants: List<ShareGrant>, ownerId: String? = null): List<ShareGrant> =
        activeGrants.filter { g ->
            g.active && g.groupId == null && !g.isPlanOnly && (ownerId == null || g.ownerId == ownerId)
        }

    /**
     * NEW-3: Vrací `true`, pokud existuje více přímých grantů s různými příjemci, poli nebo zdroji.
     * Takové granty nelze tiše sloučit do jednoho globálního profilu bez rizika rozšíření sdílení (kartézský součin).
     */
    fun hasIncompatibleDirectGrants(directGrants: List<ShareGrant>): Boolean {
        if (directGrants.size <= 1) return false
        val first = directGrants.first()
        return directGrants.any { g ->
            g.recipients != first.recipients ||
                g.fields != first.fields ||
                g.sources != first.sources
        }
    }

    /** S2: Výchozí příjemci jsou prázdná množina (nikdy ne všechny kontakty). */
    fun initialGlobalForm(activeGrants: List<ShareGrant>, ownerId: String? = null): GlobalFormState {
        val direct = directGrants(activeGrants, ownerId)
        val incompatible = hasIncompatibleDirectGrants(direct)
        val allFields = direct.flatMap { it.fields }.toSet()
        val cats = allFields.map { it.category }.toSet()
        val recipients = if (direct.isEmpty()) emptySet() else direct.flatMap { it.recipients }.toSet()
        val extraAct = activityExtrasOf(allFields)
        val sources = if (incompatible) null else direct.firstOrNull()?.sources
        return GlobalFormState(
            enabledCategories = cats,
            selectedRecipients = recipients,
            extraActivityFields = extraAct,
            sources = sources,
            sourceChoice = sourceChoiceFrom(sources),
            incompatibleDirectGrants = incompatible,
        )
    }

    fun computeGlobalDiff(
        existingDirectGrants: List<ShareGrant>,
        targetCategories: Set<Category>,
        targetRecipients: Set<String>,
        targetExtraActivityFields: Set<Field> = emptySet(),
        targetSources: Set<Provider>? = existingDirectGrants.firstOrNull()?.sources,
        today: LocalDate? = null,
        targetScope: TimeScope? = null,
    ): GlobalSaveDiff {
        val oldRecipients = existingDirectGrants.flatMap { it.recipients }.toSet()
        val oldCategories = existingDirectGrants.flatMap { it.fields }.map { it.category }.toSet()
        val effectiveNewRecipients = if (targetCategories.isEmpty()) emptySet() else targetRecipients
        val effectiveNewCategories = if (targetRecipients.isEmpty()) emptySet() else targetCategories

        val addedByRecipient = LinkedHashMap<String, Set<Category>>()
        val removedByRecipient = LinkedHashMap<String, Set<Category>>()
        for (r in (oldRecipients + effectiveNewRecipients).sorted()) {
            val oldCatsForR = existingDirectGrants
                .filter { r in it.recipients }
                .flatMap { it.fields }
                .map { it.category }
                .toSet()
            val newCatsForR = if (r in effectiveNewRecipients) effectiveNewCategories else emptySet()
            val added = newCatsForR - oldCatsForR
            val removed = oldCatsForR - newCatsForR
            if (added.isNotEmpty()) addedByRecipient[r] = added
            if (removed.isNotEmpty()) removedByRecipient[r] = removed
        }

        val incompatible = hasIncompatibleDirectGrants(existingDirectGrants)
        val oldSources = if (existingDirectGrants.isEmpty()) null else existingDirectGrants.first().sources
        val sourcesChanged = existingDirectGrants.isNotEmpty() && !incompatible && targetSources != oldSources

        val oldExtraAct = activityExtrasOf(existingDirectGrants.flatMap { it.fields }.toSet())
        val newExtraAct = if (Category.ACTIVITY in effectiveNewCategories) {
            activityExtrasOf(targetExtraActivityFields)
        } else {
            emptySet()
        }
        val activityFieldsChanged = existingDirectGrants.isNotEmpty() &&
            (Category.ACTIVITY in effectiveNewCategories) &&
            newExtraAct != oldExtraAct

        val fallbackToday = today ?: LocalDate.of(1970, 1, 1)
        val oldScope = existingDirectGrants.takeIf { it.isNotEmpty() }?.let { preservedGlobalScope(it, fallbackToday) }
        val newScope = if (effectiveNewRecipients.isNotEmpty() && effectiveNewCategories.isNotEmpty()) {
            targetScope ?: today?.let { preservedGlobalScope(existingDirectGrants, it) } ?: oldScope
        } else {
            null
        }
        val widenedFromScopes = if (newScope != null) {
            existingDirectGrants.map { it.scope }.filter { isScopeWider(newScope, it) }.distinct()
        } else {
            emptyList()
        }
        val scopeWidened = widenedFromScopes.isNotEmpty()
        val scopeChanged = (oldScope != null && newScope != null && oldScope != newScope) || scopeWidened

        val resultingPlanRights = mergedPlanRights(existingDirectGrants)
        val saving = effectiveNewRecipients.isNotEmpty() && effectiveNewCategories.isNotEmpty()
        // Práva se porovnávají i po příjemcích: kdo v žádném z dosavadních grantů nebyl (nebo v něm měl míň), by
        // sloučením získal práva ostatních, i když se žádný grant sám o sobě nerozšiřuje.
        val planRightsGained = if (saving) planRightsGainedBy(existingDirectGrants, effectiveNewRecipients, resultingPlanRights) else emptyMap()
        val widenedPlanIds = if (saving) {
            existingDirectGrants.flatMapTo(LinkedHashSet()) { g ->
                widenedPlanIdsAgainst(resultingPlanRights, g.planRights)
            } + planRightsGained.values.flatMap { it.keys }
        } else {
            emptySet()
        }
        val planRightsWidened = widenedPlanIds.isNotEmpty()

        val hasChanges = if (existingDirectGrants.isEmpty()) {
            effectiveNewRecipients.isNotEmpty() && effectiveNewCategories.isNotEmpty()
        } else {
            addedByRecipient.isNotEmpty() || removedByRecipient.isNotEmpty() || sourcesChanged || activityFieldsChanged || scopeChanged || scopeWidened || planRightsWidened
        }

        return GlobalSaveDiff(
            newlySharedRecipients = effectiveNewRecipients - oldRecipients,
            removedRecipients = oldRecipients - effectiveNewRecipients,
            newlyAddedCategories = effectiveNewCategories - oldCategories,
            removedCategories = oldCategories - effectiveNewCategories,
            addedByRecipient = addedByRecipient,
            removedByRecipient = removedByRecipient,
            sourcesChanged = sourcesChanged,
            activityFieldsChanged = activityFieldsChanged,
            hasChanges = hasChanges,
            revealedHistory = today?.let { HistoryDisclosure.revealed(newScope, addedByRecipient.keys, it) }.orEmpty(),
            oldScope = oldScope,
            newScope = newScope,
            scopeChanged = scopeChanged,
            scopeWidened = scopeWidened,
            widenedFromScopes = widenedFromScopes,
            planRightsWidened = planRightsWidened,
            widenedPlanIds = widenedPlanIds,
            planRightsGained = planRightsGained,
        )
    }

    /** Příjemci z [recipients], kterým by práva [resulting] dala k některému plánu víc, než mají v [existing] teď. */
    private fun planRightsGainedBy(
        existing: List<ShareGrant>,
        recipients: Set<String>,
        resulting: Map<String, PlanRight>,
    ): Map<String, Map<String, PlanRight>> {
        if (resulting.isEmpty()) return emptyMap()
        val out = sortedMapOf<String, Map<String, PlanRight>>()
        for (r in recipients) {
            val had = mergedPlanRights(existing.filter { r in it.recipients })
            val gained = resulting.filter { (planId, right) -> had[planId].let { it == null || right.ordinal > it.ordinal } }
            if (gained.isNotEmpty()) out[r] = gained.toSortedMap()
        }
        return out
    }

    fun buildGlobalGrant(
        id: String,
        ownerId: String,
        existingDirectGrants: List<ShareGrant>,
        selectedCategories: Set<Category>,
        selectedRecipients: Set<String>,
        extraActivityFields: Set<Field> = emptySet(),
        today: LocalDate,
        nowMs: Long,
        sources: Set<Provider>? = existingDirectGrants.firstOrNull()?.sources,
        scope: TimeScope = preservedGlobalScope(existingDirectGrants, today),
    ): ShareGrant? {
        if (hasIncompatibleDirectGrants(existingDirectGrants)) return null
        if (selectedRecipients.isEmpty() || selectedCategories.isEmpty()) return null
        val existingFields = existingDirectGrants.flatMap { it.fields }.toSet()
        val existingCategories = existingFields.map { it.category }.toSet()
        val keptCategories = existingCategories.intersect(selectedCategories)
        val newlyChecked = selectedCategories - existingCategories

        val keptFields = existingFields.filter { it.category in keptCategories }.toSet()
        val addedFields = newlyChecked.flatMap { defaultFieldsFor(it) }.toSet()
        var chosenFields = keptFields + addedFields
        if (Category.ACTIVITY in selectedCategories) {
            chosenFields = (chosenFields - (fieldsOf(Category.ACTIVITY) - Field.ACT_SUMMARY)) +
                Field.ACT_SUMMARY +
                activityExtrasOf(extraActivityFields)
        }
        if (chosenFields.isEmpty()) return null

        return ShareGrant(
            id = id,
            ownerId = ownerId,
            recipients = selectedRecipients,
            fields = chosenFields,
            planRights = mergedPlanRights(existingDirectGrants),
            scope = scope,
            groupId = null,
            createdAtMs = nowMs,
            sources = sources,
        )
    }

    // --- S3: Úprava existujícího grantu (SharingOverviewScreen) ---

    /**
     * S3: Zachová existující pole v ponechaných kategoriích a přidá jen výchozí pole nově zaškrtnutých kategorií.
     * Uložení beze změny vrátí grant rovný původnímu.
     */
    fun editGrant(
        existing: ShareGrant,
        selectedCategories: Set<Category>,
        selectedSourceChoice: SourceChoice?,
        sourceModified: Boolean,
        explicitActivityFields: Set<Field>? = null,
    ): ShareGrant {
        val existingCategories = existing.fields.map { it.category }.toSet()
        val keptCategories = existingCategories.intersect(selectedCategories)
        val newlyChecked = selectedCategories - existingCategories

        val keptFields = existing.fields.filter { it.category in keptCategories }.toSet()
        val addedFields = newlyChecked.flatMap { defaultFieldsFor(it) }.toSet()
        var newFields = keptFields + addedFields
        if (explicitActivityFields != null && Category.ACTIVITY in selectedCategories) {
            newFields = (newFields - fieldsOf(Category.ACTIVITY)) +
                Field.ACT_SUMMARY +
                activityExtrasOf(explicitActivityFields)
        }

        val newSources = resolveSources(selectedSourceChoice, existing.sources, sourceModified)
        if (newFields == existing.fields && newSources == existing.sources) {
            return existing
        }
        return existing.copy(
            fields = newFields,
            sources = newSources,
        )
    }
}
