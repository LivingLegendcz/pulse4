package app.pulse4.ui

import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant

/**
 * Popisek kategorie v editorech sdílení (kruh, globální sdílení). Říká přesně, co se v kategorii sdílí, nebo co její
 * zapnutí nasdílí ([GrantEditor.defaultFieldsFor]). Dřívější pevné texty slibovaly víc, než přepínač dělá: u spánku
 * „skóre a fáze“, u Body Battery „denní průběh“ nebo „křivku“, u těla „procento tuku“. V kruhu navíc u Body Battery
 * neříkaly, že sdílená hodnota je denní maximum, ne aktuální nabití.
 */
object SharingCategoryText {
    /** Pole kategorie [category] z už sdílených polí [granted]; když žádné není, pole, která zapnutí nasdílí. */
    fun fields(granted: Set<Field>, category: Category): Set<Field> =
        granted.filterTo(LinkedHashSet()) { it.category == category }.ifEmpty { GrantEditor.defaultFieldsFor(category) }

    /** „Denní maximum energie, denní průběh“: pole v pořadí katalogu, každé jednou, první s velkým písmenem. */
    fun describe(fields: Set<Field>): String =
        fields.sortedBy { it.ordinal }.map(::what).distinct().joinToString(", ").replaceFirstChar { it.uppercaseChar() }

    /** Kategorie v kruhu [groupId]: pole jejího zapnutého grantu, jinak výchozí pole. */
    fun forCircle(activeGrants: List<ShareGrant>, groupId: String?, category: Category): String =
        describe(fields(GrantEditor.findGroupCategoryGrant(activeGrants, groupId, category)?.fields.orEmpty(), category))

    /**
     * Kategorie v globálním sdílení. Uložení ponechá pole, která přímé granty v kategorii už mají, a nové kategorii dá
     * výchozí pole ([GrantEditor.buildGlobalGrant]). U aktivit rozhodují zaškrtnuté podrobnosti [activityExtras]:
     * uložení nastaví souhrn a právě je.
     */
    fun forDirect(directGrants: List<ShareGrant>, category: Category, activityExtras: Set<Field>): String {
        if (category == Category.ACTIVITY) return describe(setOf(Field.ACT_SUMMARY) + GrantEditor.activityExtrasOf(activityExtras))
        return describe(fields(directGrants.filter { it.active }.flatMapTo(LinkedHashSet()) { it.fields }, category))
    }

    private fun what(field: Field): String = when (field) {
        Field.SLEEP_DURATION -> "doba spánku"
        Field.SLEEP_SCORE -> "skóre spánku"
        // Fáze spánku aplikace zatím neskládá (FieldCatalogue.withoutProducer); starší grant je může nést.
        Field.SLEEP_STAGES -> "fáze spánku (zatím se neposílají)"
        Field.BB_LAST -> "denní maximum energie"
        Field.BB_MIN_MAX -> "denní minimum a maximum"
        Field.BB_SERIES -> "denní průběh"
        Field.HR_DAILY -> "klidový tep"
        Field.HR_SERIES -> "průběh tepu během dne"
        Field.HRV_DAILY -> "noční HRV (rMSSD)"
        Field.HRV_SERIES -> "průběh HRV"
        Field.ACT_SUMMARY -> "souhrn aktivit"
        Field.ACT_CHARTS -> "grafy"
        // Starší „úplný záznam“ se vždy posílal jen jako trasa (soubor FIT se nepřikládá).
        Field.ACT_ROUTE, Field.ACT_FULL_RECORD -> "trasa"
        Field.ACT_EXACT_TIME -> "přesný čas"
        Field.WEIGHT -> "hmotnost"
        Field.BODY_FAT -> "procento tuku"
    }
}
