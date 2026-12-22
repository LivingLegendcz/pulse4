package app.pulse4.ui

import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.FieldCatalogue
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Co editory sdílení nabízejí a co před uložením řeknou: jen pole, která aplikace umí naplnit a příjemce zobrazit,
 * a u každého příjemce, který nově něco uvidí, i rozsah starších dat, která hned dostane.
 */
class ShareEditorDisclosureTest {
    private val today = LocalDate.of(2026, 11, 18)
    private val nowMs = 1_800_000_000_000L

    private fun directGrant(recipients: Set<String>, scope: TimeScope, fields: Set<Field> = setOf(Field.SLEEP_DURATION)) =
        ShareGrant("direct-1", "alice", recipients, fields, scope = scope, groupId = null, createdAtMs = 1000L)

    // --- Rozsah historie ---

    @Test
    fun `the first save tells that the recipient gets the last week`() {
        val diff = GrantEditor.computeGlobalDiff(emptyList(), setOf(Category.SLEEP), setOf("bob"), today = today)
        val history = diff.revealedHistory.single()
        assertEquals("bob", history.recipient)
        assertEquals(today.minusDays(7), history.from)
        assertEquals(today.minusDays(1), history.to)
        assertEquals(7, history.days)
    }

    @Test
    fun `adding a recipient to an old profile tells that the new recipient gets the old history`() {
        val old = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(207)))
        val built = assertNotNull(
            GrantEditor.buildGlobalGrant("g2", "alice", listOf(old), setOf(Category.SLEEP), setOf("bob", "eva"), today = today, nowMs = nowMs),
        )
        assertTrue(built.scope.covers(today.minusDays(200)), "precondition: eva will receive about 200 days of history")

        val diff = GrantEditor.computeGlobalDiff(listOf(old), setOf(Category.SLEEP), setOf("bob", "eva"), today = today)

        assertEquals(setOf("eva"), diff.newlySharedRecipients)
        val history = diff.revealedHistory.single()
        assertEquals("eva", history.recipient, "bob already has the history; only eva is new")
        assertEquals(today.minusDays(207), history.from)
        assertEquals(207, history.days)
    }

    @Test
    fun `a new category for existing recipients is disclosed with the history too`() {
        val old = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(30)))
        val diff = GrantEditor.computeGlobalDiff(listOf(old), setOf(Category.SLEEP, Category.HRV), setOf("bob"), today = today)
        assertEquals(listOf("bob"), diff.revealedHistory.map { it.recipient })
    }

    @Test
    fun `nothing is disclosed when nothing past is revealed`() {
        assertTrue(HistoryDisclosure.revealed(TimeScope.continuousFrom(today), listOf("bob"), today).isEmpty())
        assertTrue(HistoryDisclosure.revealed(null, listOf("bob"), today).isEmpty())
        assertTrue(HistoryDisclosure.revealed(TimeScope.continuousFrom(today.minusDays(5)), emptyList(), today).isEmpty())
        val old = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(30)))
        val narrowing = GrantEditor.computeGlobalDiff(listOf(old), setOf(Category.SLEEP), emptySet(), today = today)
        assertTrue(narrowing.revealedHistory.isEmpty())
    }

    @Test
    fun `a one-off share discloses its own closed range`() {
        val scope = TimeScope.once(today.minusDays(40), today.minusDays(31))
        val history = HistoryDisclosure.revealed(scope, listOf("eva", "bob"), today)
        assertEquals(listOf("bob", "eva"), history.map { it.recipient })
        assertEquals(today.minusDays(31), history.first().to)
        assertEquals(10, history.first().days)
        assertFalse(history.first().untilYesterday, "the sentence names the last day of a closed range")
    }

    @Test
    fun `the range says itself whether it runs until yesterday`() {
        // The text of the confirmation used to ask the phone's clock again, in the phone's zone, while the range
        // was computed for "today" of the Settings zone. Around midnight the two disagreed about "yesterday".
        val open = HistoryDisclosure.revealed(TimeScope.continuousFrom(today.minusDays(5)), listOf("bob"), today).single()
        assertEquals(today.minusDays(1), open.to)
        assertTrue(open.untilYesterday)
        // A one-off share that ended yesterday or runs on is cut at yesterday as well.
        assertTrue(HistoryDisclosure.revealed(TimeScope.once(today.minusDays(3), today.minusDays(1)), listOf("bob"), today).single().untilYesterday)
        assertTrue(HistoryDisclosure.revealed(TimeScope.once(today.minusDays(3), today.plusDays(4)), listOf("bob"), today).single().untilYesterday)
        assertFalse(HistoryDisclosure.revealed(TimeScope.once(today.minusDays(3), today.minusDays(2)), listOf("bob"), today).single().untilYesterday)
        // The same range seen a day later no longer ends "yesterday".
        val later = HistoryDisclosure.revealed(TimeScope.once(today.minusDays(3), today.minusDays(1)), listOf("bob"), today.plusDays(1)).single()
        assertFalse(later.untilYesterday)
    }

    // --- Nabízená pole ---

    @Test
    fun `switching a category on shares the daily value only`() {
        assertEquals(setOf(Field.SLEEP_DURATION), GrantEditor.defaultFieldsFor(Category.SLEEP))
        assertEquals(setOf(Field.BB_LAST), GrantEditor.defaultFieldsFor(Category.BODY_BATTERY))
        assertEquals(setOf(Field.HR_DAILY), GrantEditor.defaultFieldsFor(Category.HEART_RATE))
        assertEquals(setOf(Field.HRV_DAILY), GrantEditor.defaultFieldsFor(Category.HRV))
        assertEquals(setOf(Field.WEIGHT), GrantEditor.defaultFieldsFor(Category.BODY_COMPOSITION))
        assertEquals(setOf(Field.ACT_SUMMARY), GrantEditor.defaultFieldsFor(Category.ACTIVITY))
        for (category in Category.entries) {
            assertTrue(GrantEditor.defaultFieldsFor(category).none { it in FieldCatalogue.series }, "$category sends an intraday series by default")
        }
    }

    @Test
    fun `no editor offers a field that nothing can fill and every field has a label`() {
        val offered = Category.entries.flatMap { GrantEditor.defaultFieldsFor(it) } + GrantEditor.ACTIVITY_EXTRAS
        assertTrue(offered.none { it in FieldCatalogue.withoutProducer }, "offered without a producer: ${offered.filter { it in FieldCatalogue.withoutProducer }}")
        for (field in Field.entries) assertTrue(field in Labels.field, "$field has no label")
    }

    @Test
    fun `activity charts can be granted and are kept by every editor path`() {
        assertTrue(Field.ACT_CHARTS in GrantEditor.ACTIVITY_EXTRAS)
        val built = assertNotNull(
            GrantEditor.buildGlobalGrant(
                "g1", "alice", emptyList(), setOf(Category.ACTIVITY), setOf("bob"),
                extraActivityFields = setOf(Field.ACT_CHARTS), today = today, nowMs = nowMs,
            ),
        )
        assertEquals(setOf(Field.ACT_SUMMARY, Field.ACT_CHARTS), built.fields)
        // Starší grant se všemi poli aktivit: formulář ukáže grafy zaškrtnuté a uložení beze změny je zachová.
        val older = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(30)), GrantEditor.fieldsOf(Category.ACTIVITY))
        val form = GrantEditor.initialGlobalForm(listOf(older))
        assertTrue(Field.ACT_CHARTS in form.extraActivityFields)
        val saved = assertNotNull(
            GrantEditor.buildGlobalGrant(
                "direct-1", "alice", listOf(older), form.enabledCategories, form.selectedRecipients,
                extraActivityFields = form.extraActivityFields, today = today, nowMs = nowMs,
            ),
        )
        assertTrue(Field.ACT_CHARTS in saved.fields, "an unchanged save dropped the charts")
        val toggled = GrantEditor.toggleGroupCategory(
            emptyList(), "circle", Category.ACTIVITY, enable = true, targetRecipients = setOf("bob"), ownerId = "alice",
            today = today, nowMs = nowMs, sources = null, newGrantId = "g3", extraActivityFields = setOf(Field.ACT_CHARTS),
        )
        assertEquals(setOf(Field.ACT_SUMMARY, Field.ACT_CHARTS), (toggled as GrantEditor.GroupToggleResult.Save).grant.fields)
    }

    @Test
    fun `the old full record option shows as the route it always was and can be unticked`() {
        val older = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(30)), setOf(Field.ACT_SUMMARY, Field.ACT_FULL_RECORD))
        assertEquals(setOf(Field.ACT_ROUTE), GrantEditor.activityExtrasOf(older.fields))
        assertEquals(setOf(Field.ACT_ROUTE), GrantEditor.initialGlobalForm(listOf(older)).extraActivityFields)
        val unticked = GrantEditor.editGrant(older, setOf(Category.ACTIVITY), null, sourceModified = false, explicitActivityFields = emptySet())
        assertEquals(setOf(Field.ACT_SUMMARY), unticked.fields, "the route stayed shared through the hidden full-record field")
        assertFalse(Field.ACT_FULL_RECORD in GrantEditor.ACTIVITY_EXTRAS)
    }

    // --- Souhlas s rozšířením patří ke změnám, které dialog ukazuje ---

    @Test
    fun `the widening tick holds only for the changes the user saw`() {
        val old = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(30)))
        fun diff(recipients: Set<String>, day: LocalDate = today, grants: List<ShareGrant> = listOf(old)) =
            GrantEditor.computeGlobalDiff(grants, setOf(Category.SLEEP, Category.HRV), recipients, today = day)

        val shown = diff(setOf("bob", "eva"))
        assertFalse(WideningConsent.holds(null, shown), "nothing ticked yet")
        val ticked = WideningConsent.keyOf(shown)
        // Rotation: the screen is rebuilt and the same changes are computed again.
        assertTrue(WideningConsent.holds(ticked, diff(setOf("bob", "eva"))))
        // Restored on another day: the history the save reveals is a day longer than what the user confirmed.
        assertFalse(WideningConsent.holds(ticked, diff(setOf("bob", "eva"), day = today.plusDays(1))))
        // Another recipient, or a grant that changed under the open dialog.
        assertFalse(WideningConsent.holds(ticked, diff(setOf("bob", "eva", "dan"))))
        val wider = directGrant(setOf("bob"), TimeScope.continuousFrom(today.minusDays(90)))
        assertFalse(WideningConsent.holds(ticked, diff(setOf("bob", "eva"), grants = listOf(wider))))
    }
}
