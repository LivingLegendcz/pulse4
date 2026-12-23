package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Tenth audit, follow-up to finding 4: after a completed succession the replaced guardian's phone ends its link, and
 * the child is gone from the list of the children it supervises. The notice of the succession is where the phone says
 * why. What ends the link, and how long the notice stays, is tested with real phones in
 * `ReplacedGuardianLinkAudit10Test`; this test holds the screen to it.
 */
class ReplacedGuardianNoticeTextsTest {
    private fun file(rel: String): String =
        (listOf(File(rel), File("app/$rel")).firstOrNull { it.exists() } ?: error("cannot find $rel from ${File(".").absolutePath}")).readText()

    private fun text(dir: String): String {
        val xml = file("src/main/res/$dir/strings_identity.xml")
        val found = Regex("<string name=\"succession_notice_link_ended\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).find(xml)
        return checkNotNull(found) { "$dir/strings_identity.xml has no text succession_notice_link_ended" }.groupValues[1]
    }

    @Test
    fun `the notice of a completed succession says that the supervision from this phone is over`() {
        val row = file("src/main/kotlin/app/pulse4/android/ui/FamilyContinuityUi.kt")
            .substringAfter("private fun SuccessionNoticeRow(", "").substringBefore("private fun MajorityNoticesCard(")
        assertTrue(row.isNotEmpty(), "the row of a succession notice is where this test looks for it")
        // Said exactly when the link ended with the completion, and about the child the notice came from.
        val line = row.substringAfter("private fun LinkEndedLine(n: SuccessionNotice, child: String) {", "")
        assertTrue(
            Regex("""^\s+if \(n\.linkEndedAtMs != null\) \{\s+Text\(stringResource\(R\.string\.succession_notice_link_ended, child\)""").containsMatchIn(line),
            "the line does not say that the link ended, or says it at another time",
        )
        assertTrue("\n    LinkEndedLine(n, child)\n" in row.substringBefore("private fun LinkEndedLine("), "the row of a notice does not show the line")
        // The notices are on the screen whether or not this phone still supervises anybody.
        val sections = file("src/main/kotlin/app/pulse4/android/ui/FamilyContinuityUi.kt")
            .substringAfter("internal fun FamilyContinuitySections(", "").substringBefore("private fun ")
        assertTrue(Regex("""\n    SuccessionNoticesCard\(sl, current, now, refresh\)""").containsMatchIn(sections), "the notices are shown under a condition")
    }

    @Test
    fun `the text names the child and says in plain words that this phone no longer supervises it`() {
        val cs = text("values")
        assertTrue("%1\$s" in cs && "Dohled" in cs && "z tohoto telefonu" in cs && "skončil" in cs, cs)
        val en = text("values-en")
        assertTrue("%1\$s" in en && "This phone no longer supervises" in en, en)
    }
}
