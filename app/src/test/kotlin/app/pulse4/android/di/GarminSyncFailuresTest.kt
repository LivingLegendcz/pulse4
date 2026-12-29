package app.pulse4.android.di

import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.garmin.ble.GarminChannelBusyException
import app.pulse4.garmin.ble.GarminProtocolException
import java.io.IOException
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Každé selhání přímé synchronizace hodinek má skončit hlášením; mlčet smí jen skutečné zrušení. */
class GarminSyncFailuresTest {
    @Test
    fun `timeout is reported to the user although it is a cancellation exception`() = runBlocking {
        val timeout = runCatching { withTimeout(10) { delay(1_000) } }.exceptionOrNull() as Exception
        assertTrue(timeout is CancellationException)
        val text = assertNotNull(GarminSyncFailures.message(timeout, "Synchronizace"))
        assertTrue(text.contains("neodpověděly"), text)
    }

    @Test
    fun `watch held by garmin connect points to the account import and usb instead of a protocol error`() {
        val text = assertNotNull(GarminSyncFailures.message(GarminChannelBusyException(1), "Synchronizace"))
        assertTrue(text.contains("Synchronizovat Garmin nyní") && text.contains("USB-C"), text)
        assertTrue(!text.startsWith("Chyba protokolu"), text)
    }

    @Test
    fun `real cancellation is not turned into a message`() {
        assertNull(GarminSyncFailures.message(CancellationException("uživatel odešel"), "Synchronizace"))
    }

    @Test
    fun `connection, protocol, storage and keystore failures all give a message`() {
        assertEquals("Spojení s hodinkami selhalo: mimo dosah", GarminSyncFailures.message(BleException("mimo dosah"), "Synchronizace"))
        assertTrue("mimo dosah telefonu (stav 147)" in BleGattClient.disconnectText(147))
        assertEquals("Spojení ukončeno (stav 19)", BleGattClient.disconnectText(19))
        assertEquals("Chyba protokolu: bez odpovědi", GarminSyncFailures.message(GarminProtocolException("bez odpovědi"), "Synchronizace"))
        assertEquals("Synchronizace selhala: disk je plný", GarminSyncFailures.message(IOException("disk je plný"), "Synchronizace"))
        assertEquals("USB synchronizace selhala: GeneralSecurityException", GarminSyncFailures.message(GeneralSecurityException(), "USB synchronizace"))
    }
}
