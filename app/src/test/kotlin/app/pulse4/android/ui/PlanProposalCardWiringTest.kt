package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Eighth security audit, finding 37: the card of a collaborator's proposal showed eight characters of the author's
 * identity and the number of operations, and one tap on "Přijmout" applied all of them.
 *
 * What the card says is computed and tested in ui-logic (`PlanChanges`, `PlanPeople` in `PlanSharingTest`). This test
 * holds the screen to it: the card and the confirmation show the author and the changes, and nothing but the
 * confirmation accepts a proposal.
 */
class PlanProposalCardWiringTest {
    private fun source(name: String): String {
        val rel = "src/main/kotlin/app/pulse4/android/ui/$name"
        return (listOf(File(rel), File("app/$rel")).firstOrNull { it.exists() } ?: error("cannot find $rel from ${File(".").absolutePath}")).readText()
    }

    private val ui = source("TrainingPlanSharingUi.kt")
    private val card = ui.substringAfter("internal fun IncomingProposalsSection(").substringBefore("private fun AcceptProposalDialog(")
    private val confirmation = ui.substringAfter("private fun AcceptProposalDialog(").substringBefore("internal fun TrainingCollaboration(")

    @Test
    fun `a proposal is accepted only from the confirmation`() {
        assertTrue(card.isNotEmpty() && confirmation.isNotEmpty(), "the card and its confirmation are where this test looks for them")
        // One place on the whole screen accepts: what the confirmation calls when the owner confirms.
        assertEquals(1, Regex("""onDecide\([^)]*,\s*true\s*\)""").findAll(ui).count())
        assertTrue("onAccept = { acceptingId = null; onDecide(item.row.id, true) }" in card)
        assertTrue("confirmButton = { Button(onClick = onAccept)" in confirmation)
        // The button on the card only opens the confirmation, and only for a proposal that can be accepted.
        assertTrue(Regex("""if \(!item\.conflict\) \{\s+TextButton\(enabled = !busy, onClick = \{ acceptingId = item\.row\.id \}\)""").containsMatchIn(card))
        assertTrue("shown.firstOrNull { it.row.id == acceptingId && !it.conflict }?.let { item ->" in card)
    }

    @Test
    fun `the confirmation lists every change of the proposal with its author and note`() {
        assertTrue("items(item.changes) { change -> Column { PlanChangeBlock(change) } }" in confirmation)
        assertFalse(".take(" in confirmation, "no change is left out of the confirmation")
        assertTrue("stringResource(R.string.plans_accept_from, author)" in confirmation)
        assertTrue("item.proposal.note?.let" in confirmation)
        assertTrue("author = planPersonText(labelOf(item.proposal.authorId))" in card)
    }

    @Test
    fun `the card names the author in full and shows what the proposal changes`() {
        assertTrue("stringResource(R.string.plans_incoming_from, planPersonText(labelOf(item.proposal.authorId)))" in card)
        // The label the card gets is the tested one: a contact by its name, a member of a shared circle by the name the
        // circle's admin passed on (and said so), anybody else by the whole identity.
        assertTrue("val labelOf: (String) -> PlanPeople.Label = { id -> PlanPeople.label(id, names, circleMembers) }" in ui)
        assertEquals(1, Regex("""labelOf: \(String\) -> PlanPeople\.Label = """).findAll(ui).count(), "one place builds the label")
        assertTrue("PlanChanges.describe(it.ops, head)" in card)
        assertTrue("item.changes.take(CARD_CHANGES).forEach { PlanChangeBlock(it) }" in card)
        assertTrue("R.plurals.plans_incoming_more_changes" in card, "changes the card has no room for are announced")
        assertTrue("item.proposal.note?.let" in card)
        // Somebody who is no contact is shown by the whole identity, never by its beginning.
        val person = ui.substringAfter("internal fun planPersonText(").substringBefore("@Composable")
        assertTrue("is PlanPeople.Unknown -> stringResource(R.string.plans_incoming_unknown_author, label.id)" in person)
        val shortened = Regex("""(authorId|ownerId|identity|label\.id|\bid)\.(take|substring|dropLast)\(""")
        for (name in listOf("TrainingPlanSharingUi.kt", "SharedPlansUi.kt", "PlanUiCommon.kt", "TrainingScreen.kt")) {
            assertFalse(shortened.containsMatchIn(source(name)), "$name shortens an identity")
        }
    }

    @Test
    fun `the training screen decides about proposals only through that card`() {
        val screen = source("TrainingScreen.kt")
        assertEquals(listOf("onDecide = vm::decide"), Regex("""(onDecide = )?vm(::|\.)decide\b""").findAll(screen).map { it.value }.toList())
        assertFalse("ChangeProposal.serializer()" in screen, "the screen draws no proposal card of its own")
        assertTrue("IncomingProposalsSection(proposals, head, busy, labelOf, onDecide)" in ui)
    }
}
