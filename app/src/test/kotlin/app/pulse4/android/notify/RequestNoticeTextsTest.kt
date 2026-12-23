package app.pulse4.android.notify

import app.pulse4.android.R
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind
import app.pulse4.ui.RequestSender
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * H2-03 × B-05 × I-01 × B-13: the words of every notification about a waiting request or a notice. Each kind has its
 * own title and text in both languages, the text gets exactly the arguments its sentence takes, and the version shown
 * on a locked screen never names anybody.
 */
class RequestNoticeTextsTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    private fun strings(dir: String): Map<String, String> =
        File(root, "app/src/main/res/$dir").listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }.orEmpty()
            .flatMap { file ->
                val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
                (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent }
            }.toMap()

    private val names: Map<Int, String> = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    private val placeholder = Regex("%(\\d+)\\\$s")

    private fun request(kind: RequestKind) = IncomingRequest(kind, "key", from = "Anna", subject = "Rodina")

    /** The words the poster reads from the resources, here in a form a test can recognise. */
    private val sender = SenderWords(someone = "Kontakt", circleMember = "Člen kruhu", circleMemberNamed = { "$it (člen kruhu, jméno předal správce)" })

    @Test
    fun `every kind has its own title and text and the text gets the arguments its sentence takes`() {
        val cs = strings("values")
        val en = strings("values-en")
        val texts = RequestKind.entries.associateWith { RequestNoticeTexts.of(request(it), sender) }
        assertEquals(RequestKind.entries.size, texts.values.map { it.title }.toSet().size, "two kinds share a title")
        assertEquals(RequestKind.entries.size, texts.values.map { it.text }.toSet().size, "two kinds share a text")
        texts.forEach { (kind, words) ->
            val title = names.getValue(words.title)
            val text = names.getValue(words.text)
            listOf("cs" to cs, "en" to en).forEach { (lang, res) ->
                assertTrue(res[title].orEmpty().isNotBlank(), "$kind: no $lang title $title")
                assertTrue(placeholder.findAll(res.getValue(title)).none(), "$kind: the $lang title takes arguments nobody gives it")
                val used = placeholder.findAll(res[text].orEmpty()).map { it.groupValues[1].toInt() }.toSortedSet()
                assertEquals((1..words.args.size).toSortedSet(), used, "$kind: arguments of the $lang text $text")
                assertFalse("%d" in res.getValue(text) || "%s" in res.getValue(text), "$kind: an unnumbered argument in $text")
            }
            assertNotEquals(cs[text], en[text], "$kind: the English text is a copy of the Czech one")
        }
    }

    @Test
    fun `the sender and the circle are named where the kind knows them, and a missing name has a stand-in`() {
        RequestKind.entries.forEach { kind ->
            val words = RequestNoticeTexts.of(request(kind), sender)
            assertTrue(words.args.all { it == "Anna" || it == "Rodina" }, "$kind: ${words.args}")
            val nameless = RequestNoticeTexts.of(IncomingRequest(kind, "key", from = " ", subject = "Rodina"), sender)
            assertFalse(nameless.args.any { it.isBlank() }, "$kind: a blank name in the sentence")
        }
        // A circle invitation names the circle, a plan proposal its author: a plan has no name.
        assertEquals(listOf("Rodina"), RequestNoticeTexts.of(request(RequestKind.CIRCLE_INVITATION), sender).args)
        assertEquals(listOf("Anna"), RequestNoticeTexts.of(request(RequestKind.PLAN_PROPOSAL), sender).args)
        assertEquals(listOf("Anna", "Rodina"), RequestNoticeTexts.of(request(RequestKind.ADMIN_CLAIM), sender).args)
        assertEquals(listOf("Kontakt"), RequestNoticeTexts.of(IncomingRequest(RequestKind.MAJORITY_CLAIM, "k"), sender).args)
    }

    @Test
    fun `a name somebody else wrote cannot break the notification into lines or turn its text around`() {
        val hostile = IncomingRequest(RequestKind.ADMIN_CLAIM, "c@1", from = "Eva\u202E\nPulse4", subject = "Běh\n\nVaše data byla smazána")
        val args = RequestNoticeTexts.of(hostile, sender).args
        assertEquals(listOf("Eva Pulse4", "Běh Vaše data byla smazána"), args)
        assertTrue(args.none { a -> a.any { it == '\n' || it == '\u202E' } })
    }

    @Test
    fun `family notices speak the words written for them and each has its kind`() {
        val family = RequestKind.entries.filter { it.familyNotice != null }
        assertEquals(
            setOf(
                RequestKind.GUARDIAN_SUCCESSION, RequestKind.GUARDIAN_SUCCESSION_REFUSED, RequestKind.GUARDIAN_SUCCESSION_UNEXPECTED,
                RequestKind.MAJORITY_CLAIM,
                RequestKind.MAJORITY_RELEASED, RequestKind.MAJORITY_OBJECTED,
            ),
            family.toSet(),
        )
        family.forEach { kind ->
            val notice = checkNotNull(kind.familyNotice)
            assertEquals(kind, notice.requestKind)
            val words = RequestNoticeTexts.of(request(kind), sender)
            assertEquals(app.pulse4.android.ui.FamilyNoticeTexts.title(notice), words.title)
            assertEquals(app.pulse4.android.ui.FamilyNoticeTexts.text(notice), words.text)
        }
        val rotated = RequestNoticeTexts.of(request(RequestKind.CONTACT_KEY_CHANGED), sender)
        assertEquals(R.string.identity_notice_contact_rotated_title to R.string.identity_notice_contact_rotated_text, rotated.title to rotated.text)
    }

    @Test
    fun `a circle member the phone never paired with is named with a note where the name is from, and never called a contact`() {
        // Review H2-V01: such a member has only the name the circle's admin passed on. The member chose it, and may
        // have chosen the name of one of the user's own contacts.
        val note = "(člen kruhu, jméno předal správce)"
        RequestKind.entries.forEach { kind ->
            val named = RequestNoticeTexts.of(IncomingRequest(kind, "k", from = "Máma", subject = "Rodina", fromCircleMember = true), sender)
            assertFalse("Máma" in named.args, "$kind: the passed-on name stands alone")
            val nameless = RequestNoticeTexts.of(IncomingRequest(kind, "k", subject = "Rodina", fromCircleMember = true), sender)
            assertFalse("Kontakt" in nameless.args, "$kind: a member nobody paired with is called a contact")
        }
        val proposal = IncomingRequest(RequestKind.PLAN_PROPOSAL, "c1", from = "Máma", fromCircleMember = true)
        assertEquals(listOf("Máma $note"), RequestNoticeTexts.of(proposal, sender).args)
        assertEquals(listOf("Člen kruhu"), RequestNoticeTexts.of(proposal.copy(from = " "), sender).args)
        assertEquals(listOf("Máma"), RequestNoticeTexts.of(proposal.copy(fromCircleMember = false), sender).args, "a contact keeps the plain name")

        // A long or broken name is cut to one line first: it cannot push the note out of the notification.
        val long = RequestNoticeTexts.of(proposal.copy(from = "M".repeat(500) + "\n\u202Etext"), sender).args.single()
        assertTrue(long.endsWith(" $note") && long.none { it == '\n' || it == '\u202E' }, long.takeLast(60))

        // The key change of such a member has its own words in both languages; they do not speak of a contact.
        val rotated = RequestNoticeTexts.of(IncomingRequest(RequestKind.CONTACT_KEY_CHANGED, "id@1", from = "Máma", fromCircleMember = true), sender)
        assertEquals(R.string.identity_notice_member_rotated_title to R.string.identity_notice_member_rotated_text, rotated.title to rotated.text)
        assertEquals(listOf("Máma $note"), rotated.args)
        val contact = RequestNoticeTexts.of(request(RequestKind.CONTACT_KEY_CHANGED), sender)
        assertNotEquals(contact.title to contact.text, rotated.title to rotated.text)
        val cs = strings("values")
        val en = strings("values-en")
        listOf(cs, en).forEach { res ->
            assertTrue(placeholder.findAll(res.getValue("identity_notice_member_rotated_title")).none())
            assertEquals(listOf(1), placeholder.findAll(res.getValue("identity_notice_member_rotated_text")).map { it.groupValues[1].toInt() }.toList())
            assertEquals(listOf(1), placeholder.findAll(res.getValue("plans_person_circle_member")).map { it.groupValues[1].toInt() }.toList())
            assertTrue(res.getValue("plans_person_circle_member").length > "%1\$s".length + 10, "the note says where the name is from")
            assertTrue(res.getValue("notify_request_circle_member").isNotBlank() && placeholder.findAll(res.getValue("notify_request_circle_member")).none())
        }
        listOf("identity_notice_member_rotated_title", "identity_notice_member_rotated_text", "notify_request_circle_member").forEach { name ->
            assertFalse("ontakt" in cs.getValue(name), "$name calls the member a contact")
            assertFalse("ontact" in en.getValue(name), "$name calls the member a contact")
            assertNotEquals(cs.getValue(name), en.getValue(name), "$name: the English text is a copy of the Czech one")
        }
    }

    @Test
    fun `on a locked screen no notification names anybody, and a notice does not claim to wait for a decision`() {
        val cs = strings("values")
        val en = strings("values-en")
        RequestKind.entries.forEach { kind ->
            val public = names.getValue(RequestNoticeTexts.publicText(kind))
            assertEquals(if (kind.asksForDecision) "notify_request_public_text" else "notify_notice_public_text", public, "$kind")
            listOf(cs, en).forEach { res -> assertTrue(placeholder.findAll(res.getValue(public)).none(), "the public text takes a name") }
        }
        // The kinds that name a child or a guardian are all behind the family channel and all hide their content.
        assertTrue(cs.getValue("notify_notice_public_text") != cs.getValue("notify_request_public_text"))
        assertFalse("rozhodnutí" in cs.getValue("notify_notice_public_text"))
        assertFalse("decision" in en.getValue("notify_notice_public_text"))
    }

    @Test
    fun `the notification is built private with a public version and never from the raw request`() {
        // The poster is the only place that turns a request into an Android notification: it has to hide the content
        // on a locked screen (review B-05: these notices name a child) and take its words from the checked mapping.
        val src = File(root, "app/src/main/kotlin/app/pulse4/android/notify/IncomingRequestNotifier.kt").readText()
        assertTrue(".setVisibility(NotificationCompat.VISIBILITY_PRIVATE)" in src)
        assertTrue(".setPublicVersion(publicVersion)" in src)
        assertTrue("RequestNoticeTexts.publicText(request.kind)" in src)
        assertTrue("lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE" in src)
        assertFalse(Regex("""setContent(Title|Text)\([^)]*request\.(from|subject)""").containsMatchIn(src), "a raw name goes into a notification")
        // The words around a circle member's name are the ones the screens use (review H2-V01).
        assertTrue("circleMemberNamed = { name -> context.getString(R.string.plans_person_circle_member, name) }" in src)
        assertTrue("circleMember = context.getString(R.string.notify_request_circle_member)" in src)
    }

    @Test
    fun `several people behind one request are named one by one, each with its own note (ninth audit, 11)`() {
        val mixed = IncomingRequest(
            RequestKind.CIRCLE_MEMBER, "g:1", subject = "Běh",
            senders = listOf(RequestSender("Anna", circleMember = false), RequestSender("Máma\nKontakt", circleMember = true), RequestSender(null, circleMember = true)),
        )
        assertEquals(
            listOf("Anna, Máma Kontakt (člen kruhu, jméno předal správce), Člen kruhu", "Běh"),
            RequestNoticeTexts.of(mixed, sender).args,
        )
        // A claim on the circle's administration from a member known only through the admin carries the note too.
        val claim = IncomingRequest(RequestKind.ADMIN_CLAIM, "c@1", from = "Máma", subject = "Rodina", fromCircleMember = true)
        assertEquals(listOf("Máma (člen kruhu, jméno předal správce)", "Rodina"), RequestNoticeTexts.of(claim, sender).args)
    }
}
