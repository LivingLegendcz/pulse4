package app.pulse4.ui

import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Popisek kategorie v editorech sdílení říká, co se opravdu sdílí. */
class SharingCategoryTextTest {
    private val today = LocalDate.of(2026, 12, 22)

    private fun grant(id: String, fields: Set<Field>, groupId: String? = "club", revoked: Boolean = false) = ShareGrant(
        id = id, ownerId = "me", recipients = setOf("bob"), fields = fields, scope = TimeScope.continuousFrom(today),
        groupId = groupId, createdAtMs = 1L, revokedAtMs = if (revoked) 2L else null,
    )

    /** Jak popisek skládá editor sdílení do kruhu. */
    private fun forCircle(grants: List<ShareGrant>, circle: String, category: Category): String {
        val own = grants.flatMap { CircleSharingEditor.grantsOf(grants, circle, it.ownerId) }.distinct()
        return SharingCategoryText.forDirect(own, category, CircleSharingEditor.choiceOf(own).extras)
    }

    @Test
    fun `a category that is off is described by exactly what switching it on shares`() {
        val expected = mapOf(
            Category.SLEEP to "Doba spánku",
            // The shared value is the maximum of the day, not the charge right now; the old text said neither.
            Category.BODY_BATTERY to "Denní maximum energie",
            Category.HEART_RATE to "Klidový tep",
            Category.HRV to "Noční HRV (rMSSD)",
            Category.ACTIVITY to "Souhrn aktivit",
            Category.BODY_COMPOSITION to "Hmotnost",
            Category.STEPS to "Počet kroků za den",
        )
        for (category in Category.entries) {
            assertEquals(GrantEditor.defaultFieldsFor(category), SharingCategoryText.fields(emptySet(), category))
            assertEquals(expected.getValue(category), forCircle(emptyList(), "club", category))
        }
        // The fixed texts used to promise more than the switch shares.
        val off = Category.entries.joinToString(" | ") { forCircle(emptyList(), "club", it) }
        for (promise in listOf("skóre", "fáze", "průběh", "tuku", "tras")) assertFalse(promise in off.lowercase(), "\"$promise\" in: $off")
    }

    @Test
    fun `a category that is on is described by the fields of its grant`() {
        val grants = listOf(
            // A grant of an older version carries more than the switch shares today and keeps it.
            grant("bb", setOf(Field.BB_SERIES, Field.BB_LAST, Field.BB_MIN_MAX)),
            grant("sleep", setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE)),
            grant("act", setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE, Field.ACT_FULL_RECORD, Field.ACT_CHARTS)),
            grant("body", setOf(Field.WEIGHT, Field.BODY_FAT)),
        )
        assertEquals("Denní maximum energie, denní minimum a maximum, denní průběh", forCircle(grants, "club", Category.BODY_BATTERY))
        assertEquals("Doba spánku, skóre spánku", forCircle(grants, "club", Category.SLEEP))
        assertEquals("Souhrn aktivit, grafy, trasa", forCircle(grants, "club", Category.ACTIVITY))
        assertEquals("Hmotnost, procento tuku", forCircle(grants, "club", Category.BODY_COMPOSITION))
        // Nothing is on for the heart rate: the default again.
        assertEquals("Klidový tep", forCircle(grants, "club", Category.HEART_RATE))
    }

    @Test
    fun `grants of another circle, direct grants and revoked grants do not describe this circle`() {
        val grants = listOf(
            grant("other", setOf(Field.BB_LAST, Field.BB_SERIES), groupId = "family"),
            grant("direct", setOf(Field.BB_LAST, Field.BB_MIN_MAX), groupId = null),
            grant("revoked", setOf(Field.BB_LAST, Field.BB_SERIES), revoked = true),
        )
        assertEquals("Denní maximum energie", forCircle(grants, "club", Category.BODY_BATTERY))
        // One grant that carries two categories is described per category.
        val mixed = listOf(grant("mixed", setOf(Field.HR_DAILY, Field.HR_SERIES, Field.HRV_DAILY)))
        assertEquals("Klidový tep, průběh tepu během dne", forCircle(mixed, "club", Category.HEART_RATE))
        assertEquals("Noční HRV (rMSSD)", forCircle(mixed, "club", Category.HRV))
    }

    @Test
    fun `every field of the catalogue has its own words`() {
        // A field added later must get its words here too; without them the editor would fall back to a general label.
        assertEquals(Field.entries.toSet(), SharingCategoryText.WORDS.keys)
        val texts = Field.entries.associateWith { SharingCategoryText.describe(setOf(it)) }
        texts.forEach { (field, text) -> assertTrue(text.isNotBlank() && text.first().isUpperCase(), "$field: \"$text\"") }
        // Only the old "full record" shares its words with another field (it was always sent as the route).
        assertEquals(Field.entries.size - 1, texts.values.toSet().size)
        assertEquals(texts.getValue(Field.ACT_ROUTE), texts.getValue(Field.ACT_FULL_RECORD))
        assertTrue("maximum" in texts.getValue(Field.BB_LAST).lowercase())
        assertEquals("", SharingCategoryText.describe(emptySet()))
    }

    @Test
    fun `global sharing describes what saving the form shares`() {
        fun direct(id: String, fields: Set<Field>, revoked: Boolean = false) = grant(id, fields, groupId = null, revoked = revoked)
        // Nothing shared yet: ticking a category shares its default field only.
        assertEquals("Doba spánku", SharingCategoryText.forDirect(emptyList(), Category.SLEEP, emptySet()))
        assertEquals("Denní maximum energie", SharingCategoryText.forDirect(emptyList(), Category.BODY_BATTERY, emptySet()))
        assertEquals("Hmotnost", SharingCategoryText.forDirect(emptyList(), Category.BODY_COMPOSITION, emptySet()))
        // Saving keeps the fields a category already has (GrantEditor.buildGlobalGrant), across all direct grants.
        val grants = listOf(
            direct("a", setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE, Field.BB_LAST)),
            direct("b", setOf(Field.BB_MIN_MAX, Field.WEIGHT, Field.BODY_FAT)),
            direct("old", setOf(Field.HR_DAILY, Field.HR_SERIES), revoked = true),
        )
        assertEquals("Doba spánku, skóre spánku", SharingCategoryText.forDirect(grants, Category.SLEEP, emptySet()))
        assertEquals("Denní maximum energie, denní minimum a maximum", SharingCategoryText.forDirect(grants, Category.BODY_BATTERY, emptySet()))
        assertEquals("Hmotnost, procento tuku", SharingCategoryText.forDirect(grants, Category.BODY_COMPOSITION, emptySet()))
        assertEquals("Klidový tep", SharingCategoryText.forDirect(grants, Category.HEART_RATE, emptySet()), "a revoked grant shares nothing")
        // Activities follow the ticked details of the form, not the stored grant: saving sets the summary and them.
        val withRoute = listOf(direct("act", setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE, Field.ACT_EXACT_TIME)))
        assertEquals("Souhrn aktivit", SharingCategoryText.forDirect(withRoute, Category.ACTIVITY, emptySet()))
        assertEquals("Souhrn aktivit, grafy, trasa", SharingCategoryText.forDirect(emptyList(), Category.ACTIVITY, setOf(Field.ACT_ROUTE, Field.ACT_CHARTS)))
        assertEquals("Souhrn aktivit, trasa", SharingCategoryText.forDirect(emptyList(), Category.ACTIVITY, setOf(Field.ACT_FULL_RECORD)))

        // What the text says is what the saved grant carries, for a kept category and for a newly ticked one.
        val stored = listOf(direct("one", setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE, Field.BB_LAST, Field.BB_MIN_MAX, Field.WEIGHT)))
        for (category in Category.entries - Category.ACTIVITY) {
            val saved = GrantEditor.buildGlobalGrant("new", "me", stored, setOf(category), setOf("bob"), today = today, nowMs = 5L)
            val fields = assertNotNull(saved, "$category").fields
            assertEquals(SharingCategoryText.describe(fields), SharingCategoryText.forDirect(stored, category, emptySet()), "$category")
        }
        val activity = assertNotNull(
            GrantEditor.buildGlobalGrant("new", "me", withRoute, setOf(Category.ACTIVITY), setOf("bob"), setOf(Field.ACT_CHARTS), today = today, nowMs = 5L),
        )
        assertEquals(SharingCategoryText.describe(activity.fields), SharingCategoryText.forDirect(withRoute, Category.ACTIVITY, setOf(Field.ACT_CHARTS)))
    }
}
