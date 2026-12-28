package app.pulse4.android.work

import app.pulse4.garmin.ble.WatchCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** Které upozornění z telefonu patří na hodinky a jak tam vypadá. */
class PhoneNotificationsTest {
    private val mail = PhoneNotice("0|org.example.mail|1", "org.example.mail", "Pošta", 5L, "Jana", listOf("", "Ahoj"), category = "email")

    @Test fun `text, sender, application and kind reach the watch`() {
        val n = PhoneNotifications.toWatch(mail)!!
        assertEquals(listOf("Jana", "Ahoj", "Pošta"), listOf(n.title, n.text, n.app))
        assertEquals(WatchCategory.EMAIL, n.category)
        assertEquals(PhoneNotifications.id(mail.key), n.id)
        assertEquals("Pošta", PhoneNotifications.toWatch(mail.copy(title = ""))!!.title, "bez nadpisu aspoň název aplikace")
        assertEquals(WatchCategory.OTHER, PhoneNotifications.toWatch(mail.copy(category = null))!!.category)
        assertEquals(2_000, PhoneNotifications.toWatch(mail.copy(texts = listOf("x".repeat(9_000))))!!.text.length)
    }

    @Test fun `progress, players, permanent and empty notifications stay on the phone, a ringing call does not`() {
        val stay = listOf(
            mail.copy(ongoing = true), mail.copy(progress = true), mail.copy(phoneOnly = true),
            mail.copy(category = "transport"), mail.copy(title = "", texts = listOf(" ")),
        )
        for (n in stay) assertNull(PhoneNotifications.toWatch(n), "$n")
        assertEquals("Jana", PhoneNotifications.toWatch(mail.copy(category = "call", ongoing = true))!!.title)
    }

    @Test fun `the number the watch knows is stable and never negative`() {
        val ids = (1..500).map { PhoneNotifications.id("0|org.example|$it|tag") }
        assertEquals(ids, (1..500).map { PhoneNotifications.id("0|org.example|$it|tag") })
        assertEquals(true, ids.all { it in 0..Int.MAX_VALUE })
        assertNotEquals(ids[0], ids[1])
    }
}
