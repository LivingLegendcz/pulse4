package app.pulse4.android.ui

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * H2-12 follow-up: the "new circle" dialog now survives a screen rotation, so a creation that was running when the
 * phone was turned is started again by the restored dialog. Both attempts carry the same circle id (it is part of the
 * saved dialog state) and must end in exactly one circle.
 */
class CircleDraftsTest {
    private val circles = HashMap<String, String>()
    private val created = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<String>()

    private fun attempt(id: String, name: String, during: () -> Unit = {}): String =
        CircleDrafts.once(
            id,
            existing = { circles[it] },
            create = {
                during()
                created += it
                name.also { n -> circles[id] = n }
            },
        ) { asked += it }

    @Test fun `the attempt repeated after a rotation finds the circle of the first one`() {
        assertEquals("Rodina", attempt("draft-1", "Rodina"))

        assertEquals("Rodina", attempt("draft-1", "Rodina"))

        assertEquals(listOf("draft-1"), created.toList(), "one circle, not two with the same name")
        // The step after creation (a child asking the parent) runs again: it is the one that de-duplicates itself.
        assertEquals(listOf("Rodina", "Rodina"), asked.toList())
    }

    @Test fun `the repeated attempt waits for the one that is still running`() {
        val firstInside = CountDownLatch(1)
        val letFirstFinish = CountDownLatch(1)
        val first = thread {
            attempt("draft-2", "Běžci") {
                firstInside.countDown()
                letFirstFinish.await(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(firstInside.await(10, TimeUnit.SECONDS))
        var second: String? = null
        val restored = thread { second = attempt("draft-2", "Běžci") }
        // The restored dialog must not create its own copy while the first attempt is still writing.
        restored.join(300)
        assertTrue(restored.isAlive, "the second attempt ran next to the first one")
        assertEquals(emptyList<String>(), created.toList())

        letFirstFinish.countDown()
        first.join(10_000)
        restored.join(10_000)

        assertEquals("Běžci", second)
        assertEquals(listOf("draft-2"), created.toList())
    }

    @Test fun `a new dialog creates its own circle and a failed attempt can be repeated`() {
        attempt("draft-3", "Rodina")
        attempt("draft-4", "Rodina")
        assertEquals(listOf("draft-3", "draft-4"), created.toList(), "another dialog is another circle, even with the same name")

        assertFailsWith<IllegalStateException> { attempt("draft-5", "Kolo") { error("transport is not running") } }
        assertEquals("Kolo", attempt("draft-5", "Kolo"))
        assertEquals(listOf("draft-3", "draft-4", "draft-5"), created.toList())
    }
}
