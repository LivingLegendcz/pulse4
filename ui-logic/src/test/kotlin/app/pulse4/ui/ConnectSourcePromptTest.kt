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

/** H2-12: kdo v uvítání šel rovnou připojit zdroj, krok „Sdílení s blízkými“ neztratí. */
class WelcomeSharingStepTest {
    @Test
    fun `the sharing step waits until the user comes back from the source settings to Today`() {
        var state: String? = WelcomeSharingStep.WAITING
        // The app opens on Today for a moment before it navigates to the source settings: no dialog yet.
        assertFalse(WelcomeSharingStep.show(state, "today"))
        state = WelcomeSharingStep.afterRoute(state, "settings/{tab}")
        assertFalse(WelcomeSharingStep.show(state, "settings/{tab}"))
        state = WelcomeSharingStep.afterRoute(state, "today")
        assertTrue(WelcomeSharingStep.show(state, "today"))
        assertFalse(WelcomeSharingStep.show(state, "groups"))
    }

    @Test
    fun `the step is shown once and never to someone who finished the welcome normally`() {
        assertFalse(WelcomeSharingStep.show(WelcomeSharingStep.DONE, "today"))
        assertFalse(WelcomeSharingStep.show(null, "today"))
        assertFalse(WelcomeSharingStep.show(WelcomeSharingStep.afterRoute(null, "settings/{tab}"), "today"))
        assertFalse(WelcomeSharingStep.show(WelcomeSharingStep.afterRoute(WelcomeSharingStep.DONE, "settings/{tab}"), "today"))
    }
}
