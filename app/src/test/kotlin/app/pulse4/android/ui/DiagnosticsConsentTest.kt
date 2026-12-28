package app.pulse4.android.ui

import app.pulse4.android.R
import app.pulse4.android.di.DiagnosticsSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** I-06: diagnostický balíček nesmí bez výslovné volby nést surové soubory FIT a souhlas musí vyjmenovat, co v něm je. */
class DiagnosticsConsentTest {
    @Test
    fun `raw fit files are not part of the diagnostics package unless the user selects them`() {
        assertFalse(DiagnosticsSelection().rawFit)
        assertFalse(R.string.play_diag_consent_fit in diagnosticsContentLines(DiagnosticsSelection()))
        // Zaškrtnutá volba se ukládá a po návratu na obrazovku platí dál; bez uložené volby zůstává výchozí.
        val picked = DiagnosticsSelection(bleTraffic = false, rawFit = true)
        assertEquals(picked, DiagnosticsSelection.decode(picked.encode()))
        assertEquals(DiagnosticsSelection(), DiagnosticsSelection.decode(null))
    }

    @Test
    fun `consent lists exactly the selected parts`() {
        val all = DiagnosticsSelection(bleTraffic = true, rawFit = true, appLog = true, deviceInfo = true)
        assertEquals(
            listOf(R.string.play_diag_consent_ble, R.string.play_diag_consent_fit, R.string.play_diag_consent_log, R.string.play_diag_consent_device),
            diagnosticsContentLines(all),
        )
        val onlyFit = DiagnosticsSelection(bleTraffic = false, rawFit = true, appLog = false, deviceInfo = false)
        assertEquals(listOf(R.string.play_diag_consent_fit), diagnosticsContentLines(onlyFit))
        assertTrue(diagnosticsContentLines(DiagnosticsSelection(false, false, false, false)).isEmpty())
    }
}
