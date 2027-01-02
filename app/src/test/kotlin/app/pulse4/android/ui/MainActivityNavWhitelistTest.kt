package app.pulse4.android.ui

import app.pulse4.android.notify.REQUEST_NOTIFICATION_ENTRY
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.w3c.dom.Element

class MainActivityNavWhitelistTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"

    /** Součásti aplikace z manifestu (aktivity, aliasy, služby, přijímače, poskytovatelé). */
    private fun manifestComponents(): List<Element> {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(File(root, "app/src/main/AndroidManifest.xml"))
        return listOf("activity", "activity-alias", "service", "receiver", "provider").flatMap { tag ->
            val nodes = doc.getElementsByTagName(tag)
            (0 until nodes.length).map { nodes.item(it) as Element }
        }
    }

    private fun Element.android(name: String): String = getAttributeNS(androidNs, name)

    @Test
    fun `only the app's own notification entry may choose the screen`() {
        assertEquals("guardian_requests", notificationRoute(REQUEST_NOTIFICATION_ENTRY, "guardian_requests"))
        // The launcher activity is exported: any app on the phone can start it with this extra.
        assertNull(notificationRoute("app.pulse4.android.ui.MainActivity", "guardian_requests"))
        assertNull(notificationRoute(null, "guardian_requests"))
        assertNull(notificationRoute(REQUEST_NOTIFICATION_ENTRY, "activity/123"), "the allow-list still applies")
        assertNull(notificationRoute(REQUEST_NOTIFICATION_ENTRY, null))
    }

    @Test
    fun `settings tab starts with the overview and leaving asks only about unsaved values`() {
        assertEquals(listOf("metrics", "activities", "training", "groups"), listOf("today", "metrics", "activities", "training", "groups", "settings").filter(::restoresTab))
        val drafts = UnsavedDrafts()
        var left = 0
        drafts.leave { left++ }
        val saved = drafts.add()
        repeat(2) { drafts.leave { left++ } }
        assertEquals(1, left.also { saved() }, "s rozepsanou hodnotou se čeká na potvrzení")
        drafts.confirm.pending!!.action()
        assertEquals(2 to false, left to drafts.any)
    }

    @Test
    fun `the notification entry cannot be started by another app`() {
        val entry = manifestComponents().single { it.tagName == "activity-alias" && it.android("name") == ".ui.RequestNotificationEntry" }
        assertEquals("false", entry.android("exported"))
        assertEquals(".ui.MainActivity", entry.android("targetActivity"))
        assertEquals(0, entry.getElementsByTagName("intent-filter").length, "an intent filter would let other apps resolve the entry")
        assertEquals("", entry.android("permission"))
        assertEquals("app.pulse4.android" + entry.android("name"), REQUEST_NOTIFICATION_ENTRY)
    }

    @Test
    fun `no component is exported besides the known entry points`() {
        val exported = manifestComponents().filter { it.android("exported") == "true" }.map { it.android("name") }.toSet()
        assertEquals(
            setOf(".ui.MainActivity", ".ui.HealthConnectRationaleActivity", "ViewPermissionUsageActivity", ".work.BootReceiver", ".work.QuietWatchService", ".work.PhoneNotificationService"),
            exported,
            "a new exported component needs a review of what its intents can do",
        )
        val listener = manifestComponents().single { it.android("name") == ".work.PhoneNotificationService" }
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", listener.android("permission"), "only the system may bind it")
        // Only the system holds this signature permission, and the service reads nothing from the intent.
        assertEquals("android.permission.BIND_COMPANION_DEVICE_SERVICE", manifestComponents().single { it.android("name") == ".work.QuietWatchService" }.android("permission"))
        val implicit = manifestComponents().filter { it.android("exported").isEmpty() }.map { it.android("name") }
        assertTrue(implicit.isEmpty(), "components without an explicit exported flag: $implicit")
    }

    @Test
    fun `allows known top-level and metric routes`() {
        assertTrue(isAllowedNavigationRoute("today"))
        assertTrue(isAllowedNavigationRoute("metrics"))
        assertTrue(isAllowedNavigationRoute("activities"))
        assertTrue(isAllowedNavigationRoute("training"))
        assertTrue(isAllowedNavigationRoute("groups"))
        assertTrue(isAllowedNavigationRoute("sharing_overview"))
        assertTrue(isAllowedNavigationRoute("settings"))
        assertTrue(isAllowedNavigationRoute("settings_sources"))
        assertTrue(isAllowedNavigationRoute("morning_hrv"))
        assertTrue(isAllowedNavigationRoute("resting_measurements"))
        assertTrue(isAllowedNavigationRoute("breathing"))
        assertTrue(isAllowedNavigationRoute("today_metric/HRV"))
        assertTrue(isAllowedNavigationRoute("metrics/SLEEP_DURATION"))
    }

    @Test
    fun `rejects unknown or injection routes`() {
        assertFalse(isAllowedNavigationRoute(""))
        assertFalse(isAllowedNavigationRoute("unknown"))
        assertFalse(isAllowedNavigationRoute("today_metric/NOT_A_METRIC"))
        assertFalse(isAllowedNavigationRoute("activity/123"))
        assertFalse(isAllowedNavigationRoute("today/../settings"))
    }

    @Test
    fun `every notification about a waiting request opens a screen the activity accepts`() {
        assertTrue(isAllowedNavigationRoute("guardian_requests"))
        app.pulse4.ui.RequestKind.entries.forEach { kind ->
            assertTrue(isAllowedNavigationRoute(kind.route), "route of $kind (${kind.route}) is not in the allow-list")
        }
    }
}
