package app.pulse4.android.ble

import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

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
        assertEquals(0, now(discovery))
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
        assertTrue(value.contentEquals(now(read) as ByteArray))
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
        assertFailsWith<BleException> { now(write) }
    }

    @Test
    fun theCallbackOfAnOperationTheCallerStoppedWaitingForDoesNotCompleteTheNextOne() {
        val slot = GattOpSlot()
        val abandoned = slot.begin(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut)
        slot.end(abandoned, callbackOwed = true)
        assertTrue(slot.owed() === abandoned, "its callback is still to come")
        val next = slot.begin(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut)

        assertFalse(slot.complete(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 0), "the late callback belongs to the abandoned write")
        assertFalse(next.isCompleted, "the next write to the same characteristic still waits for its own callback")
        assertTrue(abandoned.isCompleted)
        assertEquals(null, slot.owed())

        assertTrue(slot.complete(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 133))
        assertEquals(133, now(next))
    }

    @Test
    fun anOperationThatGotItsCallbackOwesNothingAndADisconnectSettlesWhatIsOwed() {
        val slot = GattOpSlot()
        val done = slot.begin(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut)
        assertTrue(slot.complete(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 0))
        slot.end(done, callbackOwed = true)
        assertEquals(null, slot.owed())

        val abandoned = slot.begin(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut)
        slot.end(abandoned, callbackOwed = true)
        slot.fail(BleException("Spojení ukončeno"))
        assertEquals(null, slot.owed())
        // Bounded: if the disconnect did not settle the abandoned operation, the test must fail, not hang.
        assertFailsWith<BleException> { now(abandoned) }
    }

    /** A result that should already be there; a missing one fails the test instead of hanging it. */
    private fun <T> now(result: Deferred<T>): T = runBlocking { withTimeout(PATIENT_MS) { result.await() } }

    private class Client(timeoutMs: Long) {
        @Volatile var closed = false
        val stuck = CopyOnWriteArrayList<BleException>()
        val runner = GattOpRunner(timeoutMs, isClosed = { closed }, onStuck = { stuck += it; closed = true })

        /** Delivers a callback once the operation it answers is waiting (the runner starts it on another thread). */
        fun callback(kind: GattOpKind, target: UUID?, value: Any?) {
            val deadline = System.currentTimeMillis() + PATIENT_MS
            while (!runner.slot.complete(kind, target, value)) {
                assertTrue(System.currentTimeMillis() < deadline, "no $kind operation is waiting")
                Thread.sleep(5)
            }
        }
    }

    private fun waitUntil(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + PATIENT_MS
        while (!cond()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting for: $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun anOperationWithoutACallbackEndsTheConnectionSoALateCallbackCannotAnswerTheNextOne() = runBlocking {
        val client = Client(SHORT_MS)
        val first = runCatching { client.runner.run(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut) { true } }
        assertTrue(first.exceptionOrNull() is BleException)
        assertEquals(1, client.stuck.size, "the client is told to end the connection")

        var started = false
        assertFailsWith<BleException> { client.runner.run(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut) { started = true; true } }
        assertFalse(started, "nothing more is sent on a connection that stopped answering")
        assertFalse(client.runner.slot.complete(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 0), "the late callback finds nobody")
    }

    @Test
    fun aSilentMtuRequestIsNotAnErrorAndDoesNotHoldTheNextOperation() = runBlocking {
        val client = Client(SHORT_MS)
        assertTrue(runCatching { client.runner.run(GattOpKind.REQUEST_MTU) { true } }.isFailure)
        assertTrue(client.stuck.isEmpty(), "the connection goes on with the default MTU")

        val discovery = async(Dispatchers.Default) { client.runner.run(GattOpKind.DISCOVER_SERVICES) { true } }
        assertFalse(client.runner.slot.complete(GattOpKind.REQUEST_MTU, null, 0), "a late MTU answer completes nothing")
        client.callback(GattOpKind.DISCOVER_SERVICES, null, 0)
        assertEquals(0, discovery.await())
    }

    @Test
    fun aCancelledWriteKeepsItsCallbackAndTheNextWriteWaitsForIt() = runBlocking {
        val client = Client(PATIENT_MS)
        // A write whose caller is cancelled before the callback (a timeout one level up, a stopped worker).
        val firstStarted = AtomicBoolean(false)
        val cancelled = launch(Dispatchers.Default) { client.runner.run(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut) { firstStarted.set(true); true } }
        waitUntil("the first write is in flight") { firstStarted.get() }
        cancelled.cancelAndJoin()

        val started = AtomicBoolean(false)
        val next = async(Dispatchers.Default) { client.runner.run(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut) { started.set(true); true } }
        delay(150)
        assertFalse(started.get(), "Android would refuse it while the first write is in flight; wait for that callback")

        assertFalse(client.runner.slot.complete(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 0), "the callback of the cancelled write")
        waitUntil("the second write starts") { started.get() }
        delay(50)
        assertFalse(next.isCompleted, "the first callback did not answer the second write")
        client.callback(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut, 7)
        assertEquals(7, next.await())
        assertTrue(client.stuck.isEmpty())
    }

    @Test
    fun whenTheCallbackOfACancelledWriteNeverComesTheConnectionEnds() = runBlocking {
        val client = Client(SHORT_MS)
        val firstStarted = AtomicBoolean(false)
        val cancelled = launch(Dispatchers.Default) { client.runner.run(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut) { firstStarted.set(true); true } }
        waitUntil("the first write is in flight") { firstStarted.get() }
        cancelled.cancelAndJoin()

        var started = false
        val next = runCatching { client.runner.run(GattOpKind.WRITE_CHARACTERISTIC, gfdiOut) { started = true; true } }
        assertTrue(next.exceptionOrNull() is BleException)
        assertFalse(started)
        assertEquals(1, client.stuck.size)
    }

    private companion object {
        const val SHORT_MS = 200L
        const val PATIENT_MS = 10_000L
    }
}
