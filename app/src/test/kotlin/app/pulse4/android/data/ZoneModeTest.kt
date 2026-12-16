package app.pulse4.android.data

import app.pulse4.android.withJdbcRoomDb
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

/** G-04: režim časového pásma. Pásmo telefonu se v testu mění přes [TimeZone.setDefault]. */
class ZoneModeTest {
    private fun withPhoneZone(id: String, block: () -> Unit) {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(id))
            block()
        } finally {
            TimeZone.setDefault(original)
        }
    }

    private fun travelTo(id: String) = TimeZone.setDefault(TimeZone.getTimeZone(id))

    @Test
    fun saving_the_profile_keeps_following_the_phone_zone_after_travel() = withJdbcRoomDb { db ->
        withPhoneZone("Europe/Prague") {
            val s = Settings(db)
            val shown = s.zoneId
            s.displayName = "Jana"
            s.zoneId = shown
            travelTo("America/New_York")
            assertEquals(ZoneMode.FOLLOW_PHONE, s.zoneMode)
            assertEquals(ZoneId.systemDefault().id, s.zoneId)
            assertEquals("America/New_York", s.zoneIdFlow.value)
        }
    }

    @Test
    fun an_explicitly_picked_zone_stays_fixed_even_when_it_equals_the_phone_zone() = withJdbcRoomDb { db ->
        withPhoneZone("Europe/Prague") {
            val s = Settings(db)
            s.fixZone("Europe/Prague")
            travelTo("America/New_York")
            assertEquals(ZoneMode.FIXED, s.zoneMode)
            assertEquals("Europe/Prague", s.zoneId)
        }
    }

    @Test
    fun choosing_follow_phone_again_releases_a_fixed_zone() = withJdbcRoomDb { db ->
        withPhoneZone("Europe/Prague") {
            val s = Settings(db)
            s.zoneId = "Asia/Tokyo"
            assertEquals("Asia/Tokyo", s.zoneId)
            s.zoneMode = ZoneMode.FOLLOW_PHONE
            assertEquals("Europe/Prague", s.zoneId)
            assertEquals("Europe/Prague", s.zoneIdFlow.value)
            travelTo("America/New_York")
            assertEquals("America/New_York", s.refreshZone())
        }
    }

    @Test
    fun an_older_install_with_the_phone_zone_stored_follows_the_phone_and_keeps_that_after_travel() = withJdbcRoomDb { db ->
        withPhoneZone("Europe/Prague") {
            db.settings().put(SettingRow("zoneId", "Europe/Prague"))
            val s = Settings(db)
            assertEquals(ZoneMode.FOLLOW_PHONE, s.zoneMode)
            travelTo("America/New_York")
            // Režim odvozený při prvním čtení je uložený: nový objekt (restart aplikace) ho po cestě nezmění.
            val restarted = Settings(db)
            assertEquals(ZoneMode.FOLLOW_PHONE, restarted.zoneMode)
            assertEquals("America/New_York", restarted.zoneId)
        }
    }

    @Test
    fun an_older_install_with_a_different_zone_stored_keeps_it_as_fixed() = withJdbcRoomDb { db ->
        withPhoneZone("Europe/Prague") {
            db.settings().put(SettingRow("zoneId", "Asia/Tokyo"))
            val s = Settings(db)
            assertEquals(ZoneMode.FIXED, s.zoneMode)
            assertEquals("Asia/Tokyo", s.zoneId)
        }
    }

    @Test
    fun an_unreadable_stored_zone_falls_back_to_the_phone_zone() {
        assertEquals("Europe/Prague", ZoneModes.effective(ZoneMode.FIXED, "Nowhere/Nothing", "Europe/Prague"))
        assertEquals("Europe/Prague", ZoneModes.effective(ZoneMode.FIXED, null, "Europe/Prague"))
    }
}
