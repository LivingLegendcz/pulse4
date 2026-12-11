package app.pulse4.android.ui

import app.pulse4.android.di.HcResult
import app.pulse4.withings.HealthConnectMapper
import kotlin.test.Test
import kotlin.test.assertTrue

class HealthConnectTextsTest {
    @Test
    fun `every sync result has a user facing message`() {
        val done = HcResult.Done(2, 1, HealthConnectMapper.plan(false, tokenExpired = false))
        assertTrue(HealthConnectTexts.result(done).contains("2"))
        assertTrue(HealthConnectTexts.result(HcResult.Done(0, 0, HealthConnectMapper.plan(false, tokenExpired = false))).contains("nic nového"))
        listOf(HcResult.Unavailable, HcResult.NoPermission, HcResult.ForegroundOnly).forEach {
            assertTrue(HealthConnectTexts.result(it).isNotBlank())
        }
    }

    @Test
    fun `background line explains foreground only mode`() {
        assertTrue(HealthConnectTexts.backgroundLine(enabled = true, background = false).contains("při otevření"))
        assertTrue(HealthConnectTexts.backgroundLine(enabled = true, background = true).contains("na pozadí"))
        assertTrue(HealthConnectTexts.backgroundLine(enabled = false, background = true).contains("Vypnuto"))
    }

    @Test
    fun `rationale screen explains read only local use`() {
        val text = HealthConnectRationaleTexts.PARAGRAPHS.joinToString(" ")
        assertTrue(text.contains("jen čte"))
        assertTrue(text.contains("šifrované databáze"))
    }
}
