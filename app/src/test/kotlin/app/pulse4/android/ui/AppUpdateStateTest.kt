package app.pulse4.android.ui

import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlin.test.Test
import kotlin.test.assertEquals

/** Převod odpovědi Google Play na to, co ukáže pruh s novou verzí. */
class AppUpdateStateTest {
    private fun state(availability: Int, install: Int = InstallStatus.UNKNOWN, done: Long = 0, total: Long = 0) =
        appUpdateState(availability, install, 2027, done, total)

    @Test
    fun `a waiting version is offered, also after an unfinished attempt`() {
        val offer = AppUpdateState.Available(2027)
        assertEquals(offer, state(UpdateAvailability.UPDATE_AVAILABLE))
        assertEquals(offer, state(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.CANCELED))
        assertEquals(offer, state(UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS, InstallStatus.FAILED))
    }

    @Test
    fun `a download wins over the offer`() {
        val going = UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        assertEquals(AppUpdateState.Downloading(null), state(going, InstallStatus.PENDING))
        assertEquals(AppUpdateState.Downloading(45), state(going, InstallStatus.DOWNLOADING, 45, 100))
        assertEquals(AppUpdateState.Downloaded, state(UpdateAvailability.UPDATE_AVAILABLE, InstallStatus.DOWNLOADED))
    }

    @Test
    fun `no newer version is not the same as no answer`() {
        assertEquals(AppUpdateState.UpToDate, state(UpdateAvailability.UPDATE_NOT_AVAILABLE))
        assertEquals(AppUpdateState.Unknown, state(UpdateAvailability.UNKNOWN))
    }
}
