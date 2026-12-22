package app.pulse4.android.ui

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * H2-12 follow-up: the "new circle" dialog now survives a screen rotation (and the app being killed in the background),
 * so a creation that was running at that moment is started again by the restored dialog. Both attempts carry the same
 * draft mark (it is part of the saved dialog state) and must end in exactly one circle. The id of the circle is chosen
 * by whoever creates it, so the phone keeps a small record of which circle belongs to which draft.
 */
class CircleDraftsTest {
    private data class Circle(val id: String, val name: String)

    private val circles = HashMap<String, Circle>()
    private val created = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<String>()
    private val ids = AtomicInteger()

    /** The phone's settings entry; it outlives the process, unlike the [CircleDrafts] object itself. */
    @Volatile private var stored: String? = null

    /** What a dialog gets: a fresh object over the stored record, as after a rotation or a restart of the app. */
    private fun drafts() = CircleDrafts({ stored }, { stored = it })

    private fun attempt(draft: String, name: String, during: () -> Unit = {}): Circle =
        drafts().once(
            draft,
            find = { circles[it] },
            create = {
                during()
                // The creator picks the id (in the app it may be bound to the founder's key), not the dialog.
                Circle("circle-${ids.incrementAndGet()}", name).also {
                    created += it.id
                    circles[it.id] = it
                }
            },
            idOf = { it.id },
        ) { asked += it.name }

    @Test fun `the attempt repeated after a rotation finds the circle of the first one`() {
        val first = attempt("draft-1", "Rodina")

        assertEquals(first, attempt("draft-1", "Rodina"))

        assertEquals(listOf(first.id), created.toList(), "one circle, not two with the same name")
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
        var second: Circle? = null
        val restored = thread { second = attempt("draft-2", "Běžci") }
        // The restored dialog must not create its own copy while the first attempt is still writing.
        restored.join(300)
        assertTrue(restored.isAlive, "the second attempt ran next to the first one")
        assertEquals(emptyList<String>(), created.toList())

        letFirstFinish.countDown()
        first.join(10_000)
        restored.join(10_000)

        assertEquals("Běžci", second?.name)
        assertEquals(1, created.size)
        assertEquals(created.single(), second?.id)
    }

    @Test fun `a new dialog creates its own circle and a failed attempt can be repeated`() {
        val one = attempt("draft-3", "Rodina")
        val two = attempt("draft-4", "Rodina")
        assertNotEquals(one.id, two.id, "another dialog is another circle, even with the same name")

        assertFailsWith<IllegalStateException> { attempt("draft-5", "Kolo") { error("transport is not running") } }
        val retried = attempt("draft-5", "Kolo")
        assertEquals("Kolo", retried.name)
        assertEquals(listOf(one.id, two.id, retried.id), created.toList())
    }

    @Test fun `the dialog restored after the app was killed in the background finds the circle it had created`() {
        // The creation finished in the background, the saved dialog state still says "creating", the process died.
        val first = attempt("draft-6", "Rodina")

        // The new process has a new object and knows only what the settings kept.
        assertEquals(first, attempt("draft-6", "Rodina"))

        assertEquals(listOf(first.id), created.toList(), "the restored dialog created the circle a second time")
        assertTrue("draft-6" in stored.orEmpty() && first.id in stored.orEmpty(), "the record is not in the settings: $stored")
    }

    @Test fun `a circle that no longer exists is created again and only the latest dialogs are remembered`() {
        val first = attempt("draft-7", "Rodina")
        circles.remove(first.id)

        val again = attempt("draft-7", "Rodina")
        assertNotEquals(first.id, again.id)
        assertEquals(again, attempt("draft-7", "Rodina"), "the draft now points at the new circle")

        // The record stays small; a forgotten draft simply creates its circle anew.
        repeat(20) { attempt("draft-${100 + it}", "Kruh $it") }
        assertFalse("draft-7" in stored.orEmpty(), "an old draft is still on record: $stored")
        assertEquals(8, Regex("draft-1\\d\\d").findAll(stored.orEmpty()).count(), "the record keeps the last eight dialogs: $stored")
        val before = created.size
        attempt("draft-7", "Rodina")
        assertEquals(before + 1, created.size)
    }

    @Test fun `a record that cannot be read does not stand in the way of a new circle`() {
        stored = "{not json"

        val circle = attempt("draft-8", "Rodina")

        assertEquals(listOf(circle.id), created.toList())
        assertEquals(circle, attempt("draft-8", "Rodina"), "the record was not written anew: $stored")
        assertEquals(1, created.size)
    }
}
