package app.pulse4.android.notify

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Integration of batch 2: the notifier of review H2-03 is fed by every area that makes requests or notices, and the
 * hooks that run inside a receive transaction only ask it to compare. Posting a notification there would wait for the
 * notifier's lock while its holder waits for the database the transaction holds.
 */
class RequestNotifierWiringTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
    private val services = File(root, "app/src/main/kotlin/app/pulse4/android/di/Services.kt").readText()

    private fun appSources(): List<File> =
        File(root, "app/src/main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun `the service locator registers the sources of every area and wires the hooks to a comparison`() {
        val notifier = services.substringAfter("val requestNotifier: IncomingRequestNotifier by lazy {").substringBefore("\n    }")
        listOf(".withBuiltInSources(contactPairing, contactServers, introductions, db, shareService, selfId)", ".withCircleSharing(db, circleSharing, selfId)", ".withPlanProposals(db, settings)", ".withFamilyNotices(").forEach {
            assertTrue(it in notifier, "the notifier is built without $it")
        }
        // Identity: a contact's change of key; family continuity: replacement of a guardian and the end of supervision.
        assertTrue("onContactRotated = { requestNotifier.reconcileSoon() }" in services)
        assertTrue("onIncoming = { _, _ -> requestNotifier.reconcileSoon() }" in services)
        // Plans: after the plan messages were flushed (exchange loop, share worker, the owner's decision).
        assertTrue("onPlanRequestsChanged = { sl.requestNotifier.reconcileSoon() }" in services)
        val flush = services.substringAfter("fun flushPlanNotifications(nowMs: Long): Int {").substringBefore("\n    }")
        assertTrue("onPlanRequestsChanged()" in flush)
        assertTrue(flush.indexOf("onPlanRequestsChanged()") > flush.indexOf("synchronized(planLock)"), "the hook runs after the plan lock is released")
    }

    @Test
    fun `plan messages are flushed where a proposal can arrive or be decided`() {
        fun text(path: String) = File(root, "app/src/main/kotlin/app/pulse4/android/$path").readText()
        assertTrue("sl.shareService.flushPlanNotifications(nowMs)" in text("work/ExchangeLoop.kt"))
        assertTrue("sl.shareService.flushPlanNotifications(System.currentTimeMillis())" in text("work/Workers.kt"))
        val decide = text("ui/TrainingViewModel.kt").substringAfter("fun decide(proposalId: String, accept: Boolean) = act {").substringBefore("\n    }\n")
        assertTrue("sl.shareService.flushPlanNotifications(now)" in decide, "the owner's decision does not flush: its notification would stay")
    }

    @Test
    fun `nothing posts or withdraws a notification directly, every area goes through its source`() {
        // `notify`/`cancel` post under the notifier's lock and write the settings: called from a receive transaction
        // they can deadlock with a comparison that runs on the notifier's thread. Sources and `reconcileSoon` cannot.
        val direct = Regex("""requestNotifier\s*\.\s*(notify|cancel|reconcile)\s*\(""")
        val offenders = appSources().flatMap { f -> direct.findAll(f.readText()).map { f.name + ": " + it.value } }
        assertEquals(emptyList(), offenders)
        val soon = appSources().sumOf { f -> Regex("""requestNotifier\s*\.\s*reconcileSoon\(\)""").findAll(f.readText()).count() }
        assertTrue(soon >= 6, "expected the transport, pairing, identity, family and plan hooks and the visible app to ask for a comparison, found $soon")
    }

    @Test
    fun `while the app is visible the notifications follow the family notices and the contacts' key changes too`() {
        val ui = File(root, "app/src/main/kotlin/app/pulse4/android/ui/RequestNotificationsUi.kt").readText()
        assertTrue("sl.db.settings().observe(FAMILY_NOTICE_SETTING_KEYS).distinctUntilChanged()" in ui)
        assertTrue(FAMILY_NOTICE_SETTING_KEYS.containsAll(listOf("guardian.successions", "guardian.successionNotices", "age.majority", "guardian.majorityNotices", "identity.aliases")))
        assertFalse(FAMILY_NOTICE_SETTING_KEYS.any { it.isBlank() })
    }
}
