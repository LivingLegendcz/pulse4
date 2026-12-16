package app.pulse4.android.data

import app.pulse4.android.withJdbcRoomDb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkModeStorageTest {
    @Test
    fun everyModeSurvivesSavingAndANewSettingsInstance() = withJdbcRoomDb { db ->
        for (mode in NetworkMode.entries) {
            Settings(db).networkMode = mode
            assertEquals(mode, Settings(db).networkMode, "mode $mode")
        }
    }

    @Test
    fun valueSavedByTheOldOwnNodeOptionIsReadAsOwnNode() = withJdbcRoomDb { db ->
        // Up to 0.2.15 the option "Vlastní vybraný uzel" stored MANUAL (and the network then stayed off).
        Settings(db).put("networkMode", "MANUAL")
        val reopened = Settings(db)
        assertEquals(NetworkMode.OWN_NODE, reopened.networkMode)
        assertEquals(NetworkMode.OWN_NODE, reopened.networkModeFlow.value)
    }

    @Test
    fun missingOrUnknownValueMeansAutomatic() = withJdbcRoomDb { db ->
        val s = Settings(db)
        assertEquals(NetworkMode.AUTO, s.networkMode)
        s.put("networkMode", "SOMETHING_NEWER")
        assertEquals(NetworkMode.AUTO, Settings(db).networkMode)
        assertEquals(NetworkMode.AUTO, NetworkModeStorage.parse(null))
    }

    @Test
    fun networkOffIsStoredUnderItsOwnValueSoItIsNotMistakenForTheOldOwnNodeChoice() {
        assertEquals("OFF", NetworkModeStorage.token(NetworkMode.MANUAL))
        assertEquals(NetworkMode.MANUAL, NetworkModeStorage.parse("OFF"))
        assertEquals("OWN_NODE", NetworkModeStorage.token(NetworkMode.OWN_NODE))
    }

    @Test
    fun ownNodeUsesOnlyTheNodeAndHomeWifiOnlyUsesOnlyTheLocalNetwork() {
        assertTrue(NetworkMode.OWN_NODE.usesGateway)
        assertFalse(NetworkMode.OWN_NODE.usesLocalNetwork)
        assertFalse(NetworkMode.LOCAL_ONLY.usesGateway)
        assertTrue(NetworkMode.LOCAL_ONLY.usesLocalNetwork)
        assertTrue(NetworkMode.AUTO.usesGateway && NetworkMode.AUTO.usesLocalNetwork)
        assertFalse(NetworkMode.MANUAL.usesGateway || NetworkMode.MANUAL.usesLocalNetwork)
    }
}
