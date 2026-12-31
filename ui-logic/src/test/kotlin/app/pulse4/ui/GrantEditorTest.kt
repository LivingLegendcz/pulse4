package app.pulse4.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.provider.ProviderError
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GrantEditorTest {
    private val today = LocalDate.of(2026, 11, 18)

    private fun grant(
        id: String,
        recipients: Set<String> = setOf("bob"),
        fields: Set<Field> = setOf(Field.SLEEP_DURATION),
        groupId: String? = null,
        sources: Set<Provider>? = null,
    ) = ShareGrant(
        id = id,
        ownerId = "alice",
        recipients = recipients,
        fields = fields,
        scope = TimeScope.continuousFrom(today),
        groupId = groupId,
        createdAtMs = 1000L,
        sources = sources,
    )

    @Test
    fun `S1 group toggle matches only own groupId and narrows instead of revoking foreign grant`() {
        val directBob = grant("direct-bob", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION, Field.HR_DAILY), groupId = null)
        val otherGroup = grant("other-grp", recipients = setOf("bob", "eva"), fields = setOf(Field.SLEEP_DURATION), groupId = "grp-2")
        val ownGroup = grant("own-grp", recipients = setOf("bob", "eva"), fields = setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE, Field.HR_DAILY), groupId = "grp-1")

        // Direct / other-group grants must never match grp-1
        assertTrue(CircleSharingEditor.grantsOf(listOf(directBob, otherGroup), "grp-1", "alice").isEmpty())
        assertEquals(setOf("bob"), GrantEditor.otherCoverageRecipients(listOf(directBob), "grp-1", setOf("bob", "eva"), Category.SLEEP))

        // Turning off SLEEP on ownGroup narrows fields (keeps HR_DAILY), does not revoke
        fun off(grant: ShareGrant, left: Set<Category>) = circlePlan(listOf(directBob, grant), SharingChoice(left))
        val narrowed = ownGroup.copy(fields = setOf(Field.HR_DAILY))
        assertEquals(listOf(narrowed), off(ownGroup, setOf(Category.HEART_RATE)).narrow)
        assertTrue(off(ownGroup, setOf(Category.HEART_RATE)).let { it.revoke.isEmpty() && it.widen.isEmpty() })
        // Turning off the last remaining category revokes ownGroup only
        assertEquals(listOf("own-grp"), off(narrowed, emptySet()).revoke)
    }

    private fun circlePlan(grants: List<ShareGrant>, choice: SharingChoice, targets: Set<String> = setOf("bob", "eva")): CircleSharingPlan {
        var n = 0
        return CircleSharingEditor.plan(CircleSharingEditor.grantsOf(grants, "grp-1", "alice"), choice, "grp-1", targets, "alice", today, 2000L) { "new-${++n}" }
    }

    @Test
    fun `turning all on in a circle names the route and the history before it is confirmed`() {
        val plan = circlePlan(emptyList(), SharingChoice.ALL)
        assertEquals(Category.entries.toSet(), plan.widen.map { it.fields.first().category }.toSet())
        assertEquals(Category.entries.size, plan.widen.size, "one sharing for each kind of data, a parent decides about each")
        assertEquals(mapOf("bob" to Category.entries.toSet(), "eva" to Category.entries.toSet()), plan.gained)
        assertEquals(GrantEditor.ACTIVITY_EXTRAS, plan.newExtras)
        assertEquals(today.minusDays(60), plan.historyFrom)
        assertEquals(SharingChoice.ALL, CircleSharingEditor.choiceOf(plan.widen))
        assertTrue(circlePlan(plan.widen, SharingChoice.ALL).isEmpty, "saving the same again changes nothing")
        val off = circlePlan(plan.widen, SharingChoice())
        assertEquals(plan.widen.map { it.id }, off.revoke)
        assertEquals(plan.gained, off.lost)
    }

    @Test
    fun `a change in a circle takes away first and asks for the rest separately`() {
        val both = grant("own", recipients = setOf("bob"), fields = setOf(Field.SLEEP_SCORE, Field.ACT_SUMMARY, Field.ACT_ROUTE), groupId = "grp-1")
        val plan = circlePlan(listOf(both), SharingChoice(setOf(Category.ACTIVITY, Category.HRV), setOf(Field.ACT_CHARTS)))
        assertEquals(listOf(both.copy(fields = setOf(Field.ACT_SUMMARY))), plan.narrow)
        assertEquals(both.copy(fields = setOf(Field.ACT_SUMMARY, Field.ACT_CHARTS), recipients = setOf("bob", "eva")), plan.widen.first())
        assertEquals(setOf(Field.HRV_DAILY), plan.widen.last().fields)
        assertEquals(mapOf("bob" to setOf(Category.HRV), "eva" to setOf(Category.ACTIVITY, Category.HRV)), plan.gained)
        assertEquals(mapOf("bob" to setOf(Category.SLEEP)), plan.lost)
        // Alone in the circle nothing new starts, but what is on can be turned off.
        assertTrue(circlePlan(emptyList(), SharingChoice.ALL, targets = emptySet()).isEmpty)
        assertEquals(listOf("own"), circlePlan(listOf(both), SharingChoice(), targets = emptySet()).revoke)
        // A sharing that also carries a training plan loses the data only.
        val withPlan = both.copy(planRights = mapOf("p" to PlanRight.VIEW))
        assertEquals(listOf(withPlan.copy(fields = emptySet())), circlePlan(listOf(withPlan), SharingChoice()).narrow)
    }

    @Test
    fun `S2 global profile touches only direct grants and defaults to empty recipients`() {
        val groupGrant = grant("grp-1", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION), groupId = "grp-1")
        // When only group grants exist, directGrants is empty and default recipients = emptySet()
        assertTrue(GrantEditor.directGrants(listOf(groupGrant)).isEmpty())
        val form = GrantEditor.initialGlobalForm(listOf(groupGrant))
        assertTrue(form.selectedRecipients.isEmpty())
        assertTrue(form.enabledCategories.isEmpty())

        // buildGlobalGrant refuses empty recipients
        assertNull(
            GrantEditor.buildGlobalGrant(
                id = "g-new",
                ownerId = "alice",
                existingDirectGrants = emptyList(),
                selectedCategories = setOf(Category.SLEEP),
                selectedRecipients = emptySet(),
                today = today,
                nowMs = 2000L,
            )
        )

        // Diff calculation
        val existingDirect = grant("d1", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION), groupId = null)
        val diff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(existingDirect),
            targetCategories = setOf(Category.SLEEP, Category.HRV),
            targetRecipients = setOf("eva"),
        )
        assertEquals(setOf("eva"), diff.newlySharedRecipients)
        assertEquals(setOf("bob"), diff.removedRecipients)
        assertEquals(setOf(Category.HRV), diff.newlyAddedCategories)
        assertTrue(diff.removedCategories.isEmpty())
        assertEquals(setOf(Category.SLEEP, Category.HRV), diff.addedByRecipient["eva"])
        assertEquals(setOf(Category.SLEEP), diff.removedByRecipient["bob"])
        assertTrue(diff.hasChanges)
    }

    @Test
    fun `NEW-3 global profile preserves sources, refuses incompatible direct grants, and detects no-op saves`() {
        val withingsOnly = grant(
            id = "d1",
            recipients = setOf("bob"),
            fields = setOf(Field.WEIGHT),
            sources = setOf(Provider.WITHINGS_API),
        )
        val form = GrantEditor.initialGlobalForm(listOf(withingsOnly))
        assertFalse(form.incompatibleDirectGrants)

        // No-op diff has hasChanges == false
        val noopDiff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(withingsOnly),
            targetCategories = setOf(Category.BODY_COMPOSITION),
            targetRecipients = setOf("bob"),
        )
        assertFalse(noopDiff.hasChanges)
        assertTrue(noopDiff.addedByRecipient.isEmpty())
        assertTrue(noopDiff.removedByRecipient.isEmpty())

        // An old source limit is not widened by an edit; only ShareService lifts it
        val rebuilt = assertNotNull(
            GrantEditor.buildGlobalGrant(
                id = "d2",
                ownerId = "alice",
                existingDirectGrants = listOf(withingsOnly),
                selectedCategories = setOf(Category.BODY_COMPOSITION),
                selectedRecipients = setOf("bob"),
                today = today,
                nowMs = 2000L,
            )
        )
        assertEquals(setOf(Provider.WITHINGS_API), rebuilt.sources)

        // Incompatible direct grants (sleep->{A}, weight->{A,B}) must NOT be silently merged
        val gSleepA = grant("d-sleep", recipients = setOf("A"), fields = setOf(Field.SLEEP_DURATION))
        val gWeightAB = grant("d-weight", recipients = setOf("A", "B"), fields = setOf(Field.WEIGHT))
        assertTrue(GrantEditor.hasIncompatibleDirectGrants(listOf(gSleepA, gWeightAB)))
        assertTrue(GrantEditor.initialGlobalForm(listOf(gSleepA, gWeightAB)).incompatibleDirectGrants)
        assertNull(
            GrantEditor.buildGlobalGrant(
                id = "d-merged",
                ownerId = "alice",
                existingDirectGrants = listOf(gSleepA, gWeightAB),
                selectedCategories = setOf(Category.SLEEP, Category.BODY_COMPOSITION),
                selectedRecipients = setOf("A", "B"),
                today = today,
                nowMs = 3000L,
            )
        )
    }

    @Test
    fun `S3 editGrant preserves kept fields, never auto-adds sensitive activity fields, and preserves Withings+Garmin`() {
        val original = grant(
            id = "g1",
            fields = setOf(Field.SLEEP_DURATION),
            sources = setOf(Provider.WITHINGS_API, Provider.GARMIN_PERSONAL, Provider.GARMIN_EXTENDED),
        )

        // Saving without changes returns identical grant
        val unchanged = GrantEditor.editGrant(
            existing = original,
            selectedCategories = setOf(Category.SLEEP),
        )
        assertEquals(original, unchanged)

        // Checking ACTIVITY adds ONLY ACT_SUMMARY, never ACT_EXACT_TIME/ACT_ROUTE/ACT_FULL_RECORD,
        // and keeps SLEEP_DURATION only (does not expand to SLEEP_SCORE/SLEEP_STAGES).
        val withActivity = GrantEditor.editGrant(
            existing = original,
            selectedCategories = setOf(Category.SLEEP, Category.ACTIVITY),
        )
        assertEquals(setOf(Field.SLEEP_DURATION, Field.ACT_SUMMARY), withActivity.fields)
        GrantEditor.SENSITIVE_ACTIVITY_FIELDS.forEach { assertFalse(it in withActivity.fields) }
    }

    @Test
    fun `one contact sees only what is sent to it and can be dropped from a shared grant alone`() {
        val shared = grant("d1", recipients = setOf("bob", "eva"))
        val circle = grant("c1", recipients = setOf("bob", "tom"), groupId = "grp-1")
        val group = Group("grp-1", "G", "alice", "alice", setOf("alice", "tom"), 1)
        fun sentTo(id: String) = ContactSharing.grantsTo(listOf(shared, circle), mapOf(group.id to group), id).map { it.id }
        assertEquals(listOf("d1"), sentTo("bob"), "bob left the circle, so it sends him nothing")
        assertEquals(listOf("c1"), sentTo("tom"))
        assertEquals(emptyList(), sentTo("kim"))

        assertEquals(setOf("eva"), ContactSharing.without(shared, "bob")?.recipients)
        assertNull(ContactSharing.without(circle, "tom"), "a circle sharing is revoked as a whole")
        assertNull(ContactSharing.without(grant("d2"), "bob"))

        val fresh = ContactSharing.newGrant("n1", "alice", "kim", today, 5L)
        assertEquals(setOf(Field.SLEEP_DURATION), GrantEditor.editGrant(fresh, setOf(Category.SLEEP)).fields)
        assertEquals(setOf("kim"), fresh.recipients)
    }

    @Test
    fun `UX6 defaultFieldsFor ACTIVITY is summary only`() {
        assertEquals(setOf(Field.ACT_SUMMARY), GrantEditor.defaultFieldsFor(Category.ACTIVITY))
    }

    @Test
    fun `UX5 loginError maps errors to human sentences without class simpleName`() {
        val rateMsg = Labels.loginError(ProviderError.RateLimited(null))
        assertFalse(rateMsg.contains("RateLimited"))
        assertFalse(rateMsg.contains("429"))
        val netMsg = Labels.loginError(ProviderError.Network("ConnectException"))
        assertFalse(netMsg.contains("Network"))
        assertFalse(netMsg.contains("ConnectException"))
        val genericMsg = Labels.loginError(IllegalStateException("secret token xyz"))
        assertFalse(genericMsg.contains("IllegalStateException"))
        assertFalse(genericMsg.contains("secret token xyz"))
    }

    @Test
    fun `D6 Aggregation deduplicates STEPS and SLEEP_DURATION across providers per day`() {
        val garmin1 = MetricObservation("g1", Provider.GARMIN_PERSONAL, "a", "g1", MetricType.STEPS, 100L, null, 4000.0, "Europe/Prague", today.toString())
        val garmin2 = MetricObservation("g2", Provider.GARMIN_PERSONAL, "a", "g2", MetricType.STEPS, 200L, null, 3500.0, "Europe/Prague", today.toString())
        val withings = MetricObservation("w1", Provider.WITHINGS_API, "a", "w1", MetricType.STEPS, 150L, null, 7200.0, "Europe/Prague", today.toString())

        // Same provider sums (4000 + 3500), different provider does not double-count (+7200)
        val total = assertNotNull(Aggregation.value(MetricType.STEPS, listOf(garmin1, garmin2, withings)))
        assertEquals(7500.0, total)
    }

    @Test
    fun `Fmt pace rounds to nearest second and Chart trackRange handles empty chart`() {
        assertEquals("5:00 /km", Fmt.default.pace(299.6))
        val emptyChart = Chart(emptyList(), IntArray(0), 0.0, 0.0)
        assertEquals(IntRange.EMPTY, emptyChart.trackRange(0..10))
    }

    @Test
    fun `NEW-3 buildGlobalGrant preserves widest scope, planRights, and reports scopeChanged and empty revoke`() {
        val g1 = grant("d1", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.continuousFrom(today.minusDays(45)),
            planRights = mapOf("plan-1" to PlanRight.VIEW, "plan-2" to PlanRight.PROPOSE),
        )
        val g2 = grant("d2", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.from(today.minusDays(14)),
            planRights = mapOf("plan-1" to PlanRight.EDIT),
        )
        val rebuilt = assertNotNull(
            GrantEditor.buildGlobalGrant(
                id = "d3",
                ownerId = "alice",
                existingDirectGrants = listOf(g1, g2),
                selectedCategories = setOf(Category.SLEEP, Category.HRV),
                selectedRecipients = setOf("bob"),
                today = today,
                nowMs = 5_000L,
            )
        )
        assertEquals(today.minusDays(45).toString(), rebuilt.scope.from)
        assertEquals(mapOf("plan-1" to PlanRight.EDIT, "plan-2" to PlanRight.PROPOSE), rebuilt.planRights)

        val scopeDiff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(g1),
            targetCategories = setOf(Category.SLEEP),
            targetRecipients = setOf("bob"),
            today = today,
            targetScope = TimeScope.continuousFrom(today.minusDays(90)),
        )
        assertTrue(scopeDiff.scopeChanged)
        assertTrue(scopeDiff.hasChanges)

        val revokeAllDiff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(g1),
            targetCategories = setOf(Category.SLEEP),
            targetRecipients = emptySet(),
            today = today,
        )
        assertEquals(setOf("bob"), revokeAllDiff.removedRecipients)
        assertTrue(revokeAllDiff.hasChanges)
    }

    @Test
    fun `R3-9 computeGlobalDiff detects scope and planRights widening against all merged direct grants`() {
        val gOnce = grant("d1", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.once(today.minusDays(10), today.minusDays(5)),
            planRights = mapOf("plan-1" to PlanRight.VIEW),
        )
        val gCont = grant("d2", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.continuousFrom(today.minusDays(2)),
            planRights = mapOf("plan-1" to PlanRight.EDIT, "plan-2" to PlanRight.PROPOSE),
        )
        val mergedDiff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(gOnce, gCont),
            targetCategories = setOf(Category.SLEEP),
            targetRecipients = setOf("bob"),
            today = today,
        )
        assertTrue(mergedDiff.scopeChanged)
        assertTrue(mergedDiff.scopeWidened)
        assertEquals(TimeScope.continuousFrom(today.minusDays(10)), mergedDiff.newScope)
        assertEquals(listOf(gOnce.scope, gCont.scope), mergedDiff.widenedFromScopes)
        assertTrue(mergedDiff.planRightsWidened)
        assertEquals(setOf("plan-1", "plan-2"), mergedDiff.widenedPlanIds)
        assertTrue(mergedDiff.hasChanges)

        // FROM + CONTINUOUS with same start date widens FROM -> CONTINUOUS
        val gFrom = grant("d3", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.from(today.minusDays(5)),
        )
        val gSameStartCont = grant("d4", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.continuousFrom(today.minusDays(5)),
        )
        val fromToContDiff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(gFrom, gSameStartCont),
            targetCategories = setOf(Category.SLEEP),
            targetRecipients = setOf("bob"),
            today = today,
        )
        assertTrue(fromToContDiff.scopeWidened)
        assertTrue(fromToContDiff.scopeChanged)
        assertEquals(listOf(gFrom.scope), fromToContDiff.widenedFromScopes)
        assertFalse(fromToContDiff.planRightsWidened)
        assertTrue(fromToContDiff.hasChanges)

        // Identical scopes and planRights across merged grants report no widening
        val gIdentical1 = grant("d5", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.continuousFrom(today.minusDays(5)),
            planRights = mapOf("plan-1" to PlanRight.VIEW),
        )
        val gIdentical2 = gIdentical1.copy(id = "d6")
        val noWidenDiff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(gIdentical1, gIdentical2),
            targetCategories = setOf(Category.SLEEP),
            targetRecipients = setOf("bob"),
            today = today,
        )
        assertFalse(noWidenDiff.scopeWidened)
        assertFalse(noWidenDiff.scopeChanged)
        assertFalse(noWidenDiff.planRightsWidened)
        assertFalse(noWidenDiff.hasChanges)
    }

    @Test
    fun `audit 43 - a recipient added to the global profile is named when it would get the plan rights of the others`() {
        val existing = grant("d1", recipients = setOf("bob"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.continuousFrom(today.minusDays(5)),
            planRights = mapOf("plan-1" to PlanRight.EDIT),
        )
        val diff = GrantEditor.computeGlobalDiff(
            existingDirectGrants = listOf(existing),
            targetCategories = setOf(Category.SLEEP),
            targetRecipients = setOf("bob", "carol"),
            today = today,
        )
        // Žádný grant se sám nerozšiřuje, ale Carol by sloučením dostala právo upravovat plán.
        assertTrue(diff.planRightsWidened, "the new recipient silently gets the plan right")
        assertEquals(setOf("plan-1"), diff.widenedPlanIds)
        assertEquals(mapOf("carol" to mapOf("plan-1" to PlanRight.EDIT)), diff.planRightsGained)
        assertTrue(diff.hasChanges)
        val built = assertNotNull(
            GrantEditor.buildGlobalGrant("new", "alice", listOf(existing), setOf(Category.SLEEP), setOf("bob", "carol"), today = today, nowMs = 1L),
        )
        assertEquals(PlanRight.EDIT, built.planRights["plan-1"], "the diff must describe what the saved grant really gives")

        // Stejní příjemci a stejná práva: nic se nerozšiřuje a nic se nehlásí.
        val same = GrantEditor.computeGlobalDiff(listOf(existing), setOf(Category.SLEEP), setOf("bob"), today = today)
        assertFalse(same.planRightsWidened)
        assertEquals(emptyMap(), same.planRightsGained)
        assertFalse(same.hasChanges)

        // Dva granty s různými právy: kdo měl jen nižší právo, získá vyšší; kdo ho měl, nezíská nic.
        val viewOnly = grant("d2", recipients = setOf("dave"), fields = setOf(Field.SLEEP_DURATION)).copy(
            scope = TimeScope.continuousFrom(today.minusDays(5)),
            planRights = mapOf("plan-1" to PlanRight.VIEW),
        )
        val merged = GrantEditor.computeGlobalDiff(listOf(existing, viewOnly), setOf(Category.SLEEP), setOf("bob", "dave"), today = today)
        assertEquals(mapOf("dave" to mapOf("plan-1" to PlanRight.EDIT)), merged.planRightsGained)

        // Bez práv k plánům není co hlásit ani u nového příjemce.
        val plain = existing.copy(planRights = emptyMap())
        val noPlans = GrantEditor.computeGlobalDiff(listOf(plain), setOf(Category.SLEEP), setOf("bob", "carol"), today = today)
        assertFalse(noPlans.planRightsWidened)
        assertEquals(emptyMap(), noPlans.planRightsGained)
    }
}
