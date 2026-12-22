package app.pulse4.android.ui.qr

import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Kamera čtečky QR kódů smí běžet jen při obrazovce v popředí. CameraX kameru otevírá při `ON_START` a zavírá při
 * `ON_STOP` životního cyklu, ke kterému je připojená; čtečka jí proto dává cyklus odvozený od obrazovky.
 */
class QrCameraLifecycleTest {
    private class Screen : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @BeforeTest
    fun actAsMainThread() {
        // The JVM test has no Android looper: the registry of the scanner checks for the main thread.
        ArchTaskExecutor.getInstance().setDelegate(
            object : TaskExecutor() {
                override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
                override fun postToMainThread(runnable: Runnable) = runnable.run()
                override fun isMainThread(): Boolean = true
            },
        )
    }

    @AfterTest
    fun reset() = ArchTaskExecutor.getInstance().setDelegate(null)

    private fun cameraEvents(camera: LifecycleOwner): MutableList<Lifecycle.Event> {
        val events = mutableListOf<Lifecycle.Event>()
        camera.lifecycle.addObserver(LifecycleEventObserver { _, event -> events += event })
        events.clear()
        return events
    }

    @Test
    fun `only a screen in the foreground runs the camera`() {
        assertEquals(Lifecycle.State.RESUMED, cameraLifecycleState(Lifecycle.State.RESUMED))
        // A paused screen (another window over it, the app switcher) is still STARTED for CameraX.
        assertEquals(Lifecycle.State.CREATED, cameraLifecycleState(Lifecycle.State.STARTED))
        assertEquals(Lifecycle.State.CREATED, cameraLifecycleState(Lifecycle.State.CREATED))
        assertEquals(Lifecycle.State.CREATED, cameraLifecycleState(Lifecycle.State.INITIALIZED))
        assertEquals(Lifecycle.State.DESTROYED, cameraLifecycleState(Lifecycle.State.DESTROYED))
    }

    @Test
    fun `the camera stops as soon as the screen is paused and starts again when it returns`() {
        val screen = Screen().apply { registry.currentState = Lifecycle.State.RESUMED }
        val camera = ForegroundOnlyLifecycleOwner(screen.lifecycle)
        assertEquals(Lifecycle.State.RESUMED, camera.lifecycle.currentState)
        val events = cameraEvents(camera)

        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertEquals(listOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP), events, "CameraX closes the camera on ON_STOP")

        events.clear()
        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals(emptyList(), events)
        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertEquals(emptyList(), events, "a screen that is visible but not in the foreground does not open the camera")
        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(listOf(Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME), events)
    }

    @Test
    fun `a screen that is not in the foreground yet does not start the camera`() {
        val screen = Screen().apply { registry.currentState = Lifecycle.State.STARTED }
        val camera = ForegroundOnlyLifecycleOwner(screen.lifecycle)
        assertEquals(Lifecycle.State.CREATED, camera.lifecycle.currentState)
        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(Lifecycle.State.RESUMED, camera.lifecycle.currentState)
    }

    @Test
    fun `closing the scanner ends the camera for good, whatever the screen does next`() {
        val screen = Screen().apply { registry.currentState = Lifecycle.State.RESUMED }
        val camera = ForegroundOnlyLifecycleOwner(screen.lifecycle)
        val events = cameraEvents(camera)

        camera.close()
        assertEquals(listOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY), events)
        assertEquals(Lifecycle.State.DESTROYED, camera.lifecycle.currentState)

        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        screen.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(Lifecycle.State.DESTROYED, camera.lifecycle.currentState, "a closed scanner came back to life")
        camera.close()
    }

    @Test
    fun `a destroyed screen takes the camera with it`() {
        val screen = Screen().apply { registry.currentState = Lifecycle.State.RESUMED }
        val camera = ForegroundOnlyLifecycleOwner(screen.lifecycle)

        screen.registry.currentState = Lifecycle.State.DESTROYED
        assertEquals(Lifecycle.State.DESTROYED, camera.lifecycle.currentState)
    }
}
