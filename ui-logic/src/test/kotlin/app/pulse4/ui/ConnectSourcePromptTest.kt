package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** H2-12: výzva „Připojit zdroj“ se neukazuje tomu, kdo data má, jen ne ze synchronizovaného zdroje. */
class ConnectSourcePromptTest {
    @Test
    fun `a fresh install without any data is invited to connect a source`() {
        assertTrue(ConnectSourcePrompt.show(onToday = true, hidden = false, anySourceSynced = false, anyOwnData = false))
    }

    @Test
    fun `data from the watch over Bluetooth, a backup, a file import or manual entries silence the prompt`() {
        assertFalse(ConnectSourcePrompt.show(onToday = true, hidden = false, anySourceSynced = false, anyOwnData = true))
    }

    @Test
    fun `a synced source silences the prompt even before its first data arrive`() {
        assertFalse(ConnectSourcePrompt.show(onToday = true, hidden = false, anySourceSynced = true, anyOwnData = false))
    }

    @Test
    fun `nothing flashes while the state is loading, outside Today or after the user hid it`() {
        assertFalse(ConnectSourcePrompt.show(onToday = true, hidden = false, anySourceSynced = null, anyOwnData = false))
        assertFalse(ConnectSourcePrompt.show(onToday = true, hidden = false, anySourceSynced = false, anyOwnData = null))
        assertFalse(ConnectSourcePrompt.show(onToday = false, hidden = false, anySourceSynced = false, anyOwnData = false))
        assertFalse(ConnectSourcePrompt.show(onToday = true, hidden = true, anySourceSynced = false, anyOwnData = false))
    }
}
