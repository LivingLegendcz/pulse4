package app.pulse4.android.ui

import androidx.compose.runtime.saveable.SaverScope
import app.pulse4.sharing.Field
import app.pulse4.ui.Axis
import app.pulse4.ui.Channel
import java.io.File
import java.io.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Výběry, které uživatel na obrazovce udělá, přežijí otočení displeje, návrat z detailu i obnovu procesu (H1-V10):
 * jsou v `rememberSaveable` a uložitelné do Bundle (výčty, čísla, množina přes [StringSetSaver]).
 */
class RotationStateTest {
    private fun source(name: String): String {
        val rel = "src/main/kotlin/app/pulse4/android/ui/$name"
        return listOf(File(rel), File("app/$rel")).first { it.isFile }.readText()
    }

    private val saveable = mapOf(
        "PersonalScreens.kt" to listOf(
            "selectedForCompare", "daysCount", "bodyUnitMode", "manualWeightInput", "channel", "axis", "movingOnly",
            "showAllChartsStacked", "detailSectionTab", "internalUnitMode", "selectedSegmentPos", "isExpanded",
            // The message under the weight field belongs to the text in it: both survive, or the field keeps a
            // refused value with nothing saying why.
            "weightInputError",
        ),
        "GroupsScreen.kt" to listOf(
            "activeTab", "activeField", "windowDays", "filterMode", "selectedActsForCompare",
            // Circle sharing editor: the chosen sources decide what is shared, so a rotation must not quietly put
            // them back to "all sources"; the open confirmation keeps its ticked options.
            "selectedSourceMode", "pendingGroupEnableCat", "pendingGroupDisableCat", "includeActRoute", "includeActExactTime",
            "includeActCharts",
        ),
        "SettingsHubScreen.kt" to listOf(
            "enabledCategoryNames", "selectedRecipients", "extraActFieldNames", "selectedSourceChoiceName", "sourceModified", "isDirty",
            // Direct sharing editor: the open confirmations and the ticked consent survive too.
            "showConfirmSaveDialog", "pendingRevokeGrantId", "confirmedWidening",
        ),
        "Common.kt" to listOf("hiddenIds", "absoluteZeroScale"),
        "SharingOverviewScreen.kt" to listOf("selectedTab"),
        "MorningHrvScreen.kt" to listOf("anyDevice", "message", "confirmLeave", "showPicker", "showTips"),
        "BackupCard.kt" to listOf("pass", "passRepeat"),
    )

    @Test
    fun selectionsAreRememberedAcrossRecreation() {
        val problems = saveable.flatMap { (file, names) ->
            val src = source(file)
            names.flatMap { name ->
                val plain = Regex("""var $name by remember[ (]""").findAll(src).count()
                val saved = Regex("""var $name by rememberSaveable[ (]""").findAll(src).count()
                buildList {
                    if (saved == 0) add("$file: `$name` is not rememberSaveable")
                    if (plain > 0) add("$file: `$name` still uses plain remember ($plain×)")
                }
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
        // Both compare selections go through the set saver (a Set itself is not a Bundle type).
        assertTrue("var selectedForCompare by rememberSaveable(stateSaver = StringSetSaver)" in source("PersonalScreens.kt"))
        assertTrue("var selectedActsForCompare by rememberSaveable(stateSaver = StringSetSaver)" in source("GroupsScreen.kt"))
        assertTrue("var hiddenIds by rememberSaveable(stateSaver = StringSetSaver)" in source("Common.kt"))
    }

    @Test
    fun savedValuesFitIntoABundle() {
        val scope = SaverScope { it is Serializable }
        val saved = with(StringSetSaver) { scope.save(setOf("a1", "shared:coach:run")) }
        assertTrue(saved is ArrayList<*> && scope.canBeSaved(saved))
        assertEquals(setOf("a1", "shared:coach:run"), StringSetSaver.restore(assertNotNullList(saved)))
        for (type in listOf(Channel::class.java, Axis::class.java, BodyUnitMode::class.java, Field::class.java)) {
            assertTrue(Serializable::class.java.isAssignableFrom(type), "${type.simpleName} must be Bundle-saveable")
        }
        // The open circle-sharing confirmation is a category with its title.
        val pending: Any = app.pulse4.sharing.Category.BODY_BATTERY to "Body Battery"
        assertTrue(scope.canBeSaved(pending) && Serializable::class.java.isAssignableFrom(app.pulse4.sharing.Category::class.java))
    }

    /**
     * A confirmation restored after a rotation or after the process was recreated is on screen before the database
     * has answered. It must wait: against an empty list every permission looks new, no widening needs a tick, and a
     * save would add a second direct grant instead of replacing the old ones. The tick itself is kept only for the
     * very changes the dialog shows (the rule itself is tested in `ShareEditorDisclosureTest` of ui-logic).
     */
    @Test
    fun restoredSharingConfirmationWaitsForTheGrantsAndKeepsTheTickOnlyForTheSameChanges() {
        val editor = source("SettingsHubScreen.kt").substringAfter("private fun GlobalSharingSection(").substringBefore("\nprivate fun ")
        assertTrue("val grantRows by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(null)" in editor)
        assertTrue("val grants = grantRows.orEmpty()" in editor)
        assertTrue("if (showConfirmSaveDialog && grantRows != null) {" in editor)
        assertTrue("val wideningConfirmed = app.pulse4.ui.WideningConsent.holds(confirmedWidening, diff)" in editor)
        assertTrue("confirmedWidening = if (it) app.pulse4.ui.WideningConsent.keyOf(diff) else null" in editor)
        // The grant to revoke is remembered by its id and looked up among the live ones, never as a stale object.
        assertTrue("pendingRevokeGrantId?.let { id -> activeGrants.firstOrNull { it.id == id } }?.let { g ->" in editor)
        assertTrue("mutableStateOf<ShareGrant?>" !in editor)
    }

    private fun assertNotNullList(v: ArrayList<String>?): ArrayList<String> = v ?: error("saver returned null")
}
