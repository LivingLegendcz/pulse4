package app.pulse4.android.ble

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * GATT callback dokončí jen operaci, na kterou odpovídá. Dřív jeden společný slot dokončil jakýkoli callback:
 * nevyžádané `onMtuChanged` (Android 14+ po připojení) ukončilo průzkum služeb s prázdným seznamem a pozdní
 * callback vypršené operace podstrčil výsledek další operaci.
 */
class GattOpSlotTest {
    private val gfdiIn = UUID.fromString("6a4e2810-667b-11e3-949a-0800200c9a66")
    private val gfdiOut = UUID.fromString("6a4e2820-667b-11e3-949a-0800200c9a66")

    @Test
    fun anUnrequestedMtuChangeDoesNotEndServiceDiscovery() {
        val slot = GattOpSlot()
        val discovery = slot.begin(GattOpKind.DISCOVER_SERVICES)

        assertFalse(slot.complete(GattOpKind.REQUEST_MTU, null, 0))
        assertFalse(discovery.isCompleted, "discovery still waits for onServicesDiscovered")

        assertTrue(slot.complete(GattOpKind.DISCOVER_SERVICES, null, 0))
        assertEquals(0, runBlocking { discovery.await() })
    }

    @Test
    fun aLateCallbackOfAnotherCharacteristicIsNotTakenAsTheResult() {
        val slot = GattOpSlot()
        val timedOut = slot.begin(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut)
        slot.end(timedOut)
        val read = slot.begin(GattOpKind.READ_CHARACTERISTIC, gfdiIn)

        assertFalse(slot.complete(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 0), "late write callback")
        assertFalse(slot.complete(GattOpKind.READ_CHARACTERISTIC, gfdiOut, byteArrayOf(9)), "read of another characteristic")
        assertFalse(read.isCompleted)

        val value = byteArrayOf(1, 2, 3)
        assertTrue(slot.complete(GattOpKind.READ_CHARACTERISTIC, gfdiIn, value))
        assertTrue(value.contentEquals(runBlocking { read.await() } as ByteArray))
    }

    @Test
    fun aDescriptorWriteIsMatchedByItsCharacteristic() {
        val slot = GattOpSlot()
        val cccd = slot.begin(GattOpKind.WRITE_DESCRIPTOR, gfdiIn)

        assertFalse(slot.complete(GattOpKind.WRITE_DESCRIPTOR, gfdiOut, 0))
        assertTrue(slot.complete(GattOpKind.WRITE_DESCRIPTOR, gfdiIn, 0))
        assertTrue(cccd.isCompleted)
    }

    @Test
    fun nothingIsCompletedAfterTheOperationEndedAndADisconnectFailsTheWaitingOne() {
        val slot = GattOpSlot()
        val done = slot.begin(GattOpKind.REQUEST_MTU)
        assertTrue(slot.complete(GattOpKind.REQUEST_MTU, null, 0))
        slot.end(done)
        assertFalse(slot.complete(GattOpKind.REQUEST_MTU, null, 0), "no operation is waiting")

        val write = slot.begin(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut)
        slot.fail(BleException("Spojení ukončeno"))
        assertFailsWith<BleException> { runBlocking { write.await() } }
    }
}
