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

    /**
     * Slova pro každé pole. Fáze spánku aplikace zatím neskládá (FieldCatalogue.withoutProducer), starší grant je
     * ale může nést. Starší „úplný záznam“ se vždy posílal jen jako trasa (soubor FIT se nepřikládá).
     */
    internal val WORDS: Map<Field, String> = mapOf(
        Field.SLEEP_DURATION to "doba spánku",
        Field.SLEEP_SCORE to "skóre spánku",
        Field.SLEEP_STAGES to "fáze spánku (zatím se neposílají)",
        Field.BB_LAST to "denní maximum energie",
        Field.BB_MIN_MAX to "denní minimum a maximum",
        Field.BB_SERIES to "denní průběh",
        Field.HR_DAILY to "klidový tep",
        Field.HR_SERIES to "průběh tepu během dne",
        Field.HRV_DAILY to "noční HRV (rMSSD)",
        Field.HRV_SERIES to "průběh HRV",
        Field.ACT_SUMMARY to "souhrn aktivit",
        Field.ACT_CHARTS to "grafy",
        Field.ACT_ROUTE to "trasa",
        Field.ACT_FULL_RECORD to "trasa",
        Field.ACT_EXACT_TIME to "přesný čas",
        Field.WEIGHT to "hmotnost",
        Field.BODY_FAT to "procento tuku",
    )

    /** Pole bez vlastních slov (nové pole, na které se tu zapomnělo) dostane aspoň obecný název; hlídá to test. */
    private fun what(field: Field): String = WORDS[field] ?: Labels.fieldShort(field)
}
