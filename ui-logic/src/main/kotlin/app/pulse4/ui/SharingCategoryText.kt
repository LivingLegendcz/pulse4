package app.pulse4.ui

import app.pulse4.domain.tr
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
    internal val WORDS: Map<Field, String> get() = mapOf(
        Field.SLEEP_DURATION to tr("doba spánku", "sleep duration"),
        Field.SLEEP_SCORE to tr("skóre spánku", "sleep score"),
        Field.SLEEP_STAGES to tr("fáze spánku (zatím se neposílají)", "sleep stages (not sent yet)"),
        Field.BB_LAST to tr("denní maximum energie", "daily energy maximum"),
        Field.BB_MIN_MAX to tr("denní minimum a maximum", "daily minimum and maximum"),
        Field.BB_SERIES to tr("denní průběh", "course of the day"),
        Field.HR_DAILY to tr("klidový tep", "resting heart rate"),
        Field.HR_SERIES to tr("průběh tepu během dne", "heart rate during the day"),
        Field.HRV_DAILY to tr("noční HRV (rMSSD)", "nightly HRV (rMSSD)"),
        Field.HRV_SERIES to tr("průběh HRV", "course of HRV"),
        Field.ACT_SUMMARY to tr("souhrn aktivit", "activity summary"),
        Field.ACT_CHARTS to "grafy",
        Field.ACT_ROUTE to "trasa",
        Field.ACT_FULL_RECORD to "trasa",
        Field.ACT_EXACT_TIME to tr("přesný čas", "exact time"),
        Field.WEIGHT to "hmotnost",
        Field.BODY_FAT to tr("procento tuku", "fat percentage"),
    )

    /** Pole bez vlastních slov (nové pole, na které se tu zapomnělo) dostane aspoň obecný název; hlídá to test. */
    private fun what(field: Field): String = WORDS[field] ?: Labels.fieldShort(field)
}
