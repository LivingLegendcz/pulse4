package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tenth audit, follow-up to findings 6 and 7: what the screens say about a request to take a circle over is what the
 * phones do. A request rests on the admins' silence: it ends when an admin keeps the role and also when an admin is
 * simply heard from, and an admin whose phone is on and connected stays admin without tapping anything. The texts
 * used to promise the opposite: the role passes unless an admin confirms.
 */
class CircleSuccessionTextsTest {
    private fun text(dir: String, file: String, name: String): String {
        val xml = File("src/main/res/$dir/$file").readText()
        val found = Regex("<string name=\"$name\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).find(xml)
        return checkNotNull(found) { "$dir/$file has no text $name" }.groupValues[1]
    }

    private fun circles(dir: String, name: String) = text(dir, "strings_circles.xml", name)

    @Test
    fun `the claimant and the members are told that an admin who is heard from ends the request`() {
        val names = listOf("silent_text", "confirm_text", "claimed_mine", "claimed_other").map { "circles_succession_$it" }
        for (name in names) {
            assertTrue("ozve" in circles("values", name), "$name does not say that the admins' silence is what counts")
            assertTrue("heard from" in circles("values-en", name), "$name (en) does not say that the admins' silence is what counts")
        }
    }

    @Test
    fun `an admin whose phone is there is told that the role stays without confirming anything`() {
        val present = circles("values", "circles_succession_claimed_admin_present_text")
        assertTrue("zůstáváte" in present && "sama skončí" in present, present)
        val presentEn = circles("values-en", "circles_succession_claimed_admin_present_text")
        assertTrue("you stay admin" in presentEn && "ends by itself" in presentEn, presentEn)
        // The text with a date is for the phone that a takeover found away, and says so.
        assertTrue("nebyl delší dobu připojený" in circles("values", "circles_succession_claimed_admin_text"))
        assertTrue("was not connected" in circles("values-en", "circles_succession_claimed_admin_text"))
        // The system notification does not ask for a confirmation the admin does not owe.
        assertFalse("potvr" in text("values", "strings_pairing.xml", "notify_admin_claim_text"))
        assertFalse("confirm" in text("values-en", "strings_pairing.xml", "notify_admin_claim_text"))
    }
}
