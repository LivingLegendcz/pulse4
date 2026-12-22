package app.pulse4.ui

import app.pulse4.ui.SensitiveClipExpiry.Seen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Šestý bezpečnostní audit, nález 14: citlivý text ve schránce má lhůtu a po ní zmizí. */
class SensitiveClipExpiryTest {
    /** Schránka, do které test „kopíruje“ a u které určuje, jestli ji aplikace právě smí číst. */
    private class FakeClipboard : SensitiveClipExpiry.Clipboard {
        var marker: String? = null
        var readable = true
        var clears = 0
        var looks = 0

        override fun look(marker: String): Seen {
            looks++
            return when {
                !readable || this.marker == null -> Seen.UNKNOWN
                this.marker == marker -> Seen.OURS
                else -> Seen.OTHER
            }
        }

        override fun clear() {
            clears++
            marker = null
        }
    }

    private class FakeTimer : SensitiveClipExpiry.Timer {
        var nowMs = 0L
        private var dueMs: Long? = null
        private var action: (() -> Unit)? = null

        override fun schedule(delayMs: Long, action: () -> Unit) {
            dueMs = nowMs + delayMs
            this.action = action
        }

        override fun cancel() {
            dueMs = null
            action = null
        }

        val armed: Boolean get() = action != null

        fun advance(ms: Long) {
            val end = nowMs + ms
            while (true) {
                val due = dueMs ?: break
                if (due > end) break
                val run = action ?: break
                nowMs = due
                cancel()
                run()
            }
            nowMs = end
        }
    }

    private val clipboard = FakeClipboard()
    private val timer = FakeTimer()
    private var settled = 0
    private val expiry = SensitiveClipExpiry(clipboard, timer, onSettled = { settled++ })
    private val life = SensitiveClipExpiry.LIFETIME_MS
    private val grace = SensitiveClipExpiry.GRACE_CHECKS * SensitiveClipExpiry.GRACE_STEP_MS

    private fun copy(marker: String, readBack: Boolean = true) {
        clipboard.marker = marker
        expiry.onCopied(marker, readBack)
    }

    @Test
    fun `a clip that is still ours is cleared when its lifetime ends and not before`() {
        copy("m1")
        timer.advance(life - 1)
        assertEquals(0, clipboard.clears, "the user must have the whole lifetime to paste the code")
        assertEquals("m1", clipboard.marker)
        timer.advance(1)
        assertEquals(1, clipboard.clears)
        assertEquals(null, clipboard.marker)
        assertFalse(expiry.isPending)
        assertFalse(timer.armed)
        assertEquals(1, settled)
        timer.advance(10 * life)
        assertEquals(1, clipboard.clears, "one copy clears the clipboard at most once")
    }

    @Test
    fun `the lifetime is short and the text shown to the user can name it in whole minutes`() {
        assertEquals(SensitiveClipExpiry.LIFETIME_MINUTES * 60_000L, life)
        assertTrue(life in 30_000L..300_000L, "long enough to paste elsewhere, short enough to matter")
    }

    @Test
    fun `something the user copied afterwards is left alone`() {
        copy("m1")
        clipboard.marker = "from another app"
        timer.advance(life)
        assertEquals(0, clipboard.clears)
        assertEquals("from another app", clipboard.marker)
        assertFalse(expiry.isPending)
        assertEquals(1, settled)
    }

    @Test
    fun `in the background the clipboard is cleared blind but only after the grace period`() {
        copy("m1")
        clipboard.readable = false
        timer.advance(life)
        assertEquals(0, clipboard.clears, "the app may be on its way back to the foreground")
        assertTrue(expiry.isPending)
        timer.advance(grace - 1)
        assertEquals(0, clipboard.clears)
        timer.advance(1)
        assertEquals(1, clipboard.clears, "the secret must not outlive the deadline because the app cannot look")
        assertFalse(expiry.isPending)
        assertEquals(1, settled)
    }

    @Test
    fun `coming back with a code copied elsewhere keeps that code`() {
        // The pairing flow: copy my code, send it in a chat, copy the friend's code there, return and paste it.
        // The process slept in the meantime, so the timer fires on return, before the window has focus.
        copy("m1")
        clipboard.readable = false
        clipboard.marker = "friend's code"
        timer.advance(life)
        timer.advance(2 * SensitiveClipExpiry.GRACE_STEP_MS)
        assertEquals(0, clipboard.clears)
        clipboard.readable = true
        timer.advance(grace)
        assertEquals(0, clipboard.clears)
        assertEquals("friend's code", clipboard.marker)
        assertFalse(expiry.isPending)
        assertFalse(timer.armed)
    }

    @Test
    fun `coming back with our own code still in the clipboard clears it`() {
        copy("m1")
        clipboard.readable = false
        timer.advance(life + SensitiveClipExpiry.GRACE_STEP_MS)
        clipboard.readable = true
        timer.advance(SensitiveClipExpiry.GRACE_STEP_MS)
        assertEquals(1, clipboard.clears)
        assertEquals(null, clipboard.marker)
        timer.advance(grace)
        assertEquals(1, clipboard.clears)
    }

    @Test
    fun `a second copy starts a new lifetime and the first deadline no longer applies`() {
        copy("m1")
        timer.advance(life - 1_000)
        copy("m2")
        timer.advance(1_000)
        assertEquals(0, clipboard.clears, "the second code was copied a second ago")
        assertEquals("m2", clipboard.marker)
        timer.advance(life - 1_000)
        assertEquals(1, clipboard.clears)
        assertEquals(1, settled)
    }

    @Test
    fun `a change seen while the app can read ends the watch without clearing`() {
        // Copy the pairing code, then copy something harmless in the app, then leave: nothing may be wiped later.
        copy("m1")
        expiry.onClipboardChanged()
        assertTrue(expiry.isPending, "our own copy also reports a change")
        clipboard.marker = "app version"
        expiry.onClipboardChanged()
        assertFalse(expiry.isPending)
        assertFalse(timer.armed)
        clipboard.readable = false
        timer.advance(life + grace)
        assertEquals(0, clipboard.clears)
        assertEquals(1, settled)
    }

    @Test
    fun `a change the app cannot read keeps the deadline`() {
        copy("m1")
        clipboard.readable = false
        expiry.onClipboardChanged()
        assertTrue(expiry.isPending)
        timer.advance(life + grace)
        assertEquals(1, clipboard.clears)
    }

    @Test
    fun `a marker that could not be read back is never trusted to say the clip is foreign`() {
        // A system that drops the marker would otherwise report every clip, ours included, as someone else's.
        copy("m1", readBack = false)
        clipboard.marker = "looks foreign"
        timer.advance(life)
        assertEquals(0, clipboard.clears)
        timer.advance(grace)
        assertEquals(1, clipboard.clears)

        copy("m2", readBack = false)
        timer.advance(life)
        assertEquals(2, clipboard.clears, "a marker that does show up is still enough to clear at once")
    }

    @Test
    fun `the backup job finishes a deadline the sleeping process missed`() {
        copy("m1")
        clipboard.readable = false
        // The in-process timer has not fired (process frozen); the job arrives at the deadline.
        expiry.expireFromBackup("m1", markerReadable = true, knownToThisProcess = true)
        assertEquals(0, clipboard.clears)
        timer.advance(grace)
        assertEquals(1, clipboard.clears)
        assertFalse(expiry.isPending)
    }

    @Test
    fun `the backup job does nothing once the deadline was handled in this process`() {
        copy("m1")
        clipboard.marker = "copied later"
        timer.advance(life)
        assertFalse(expiry.isPending)
        clipboard.readable = false
        expiry.expireFromBackup("m1", markerReadable = true, knownToThisProcess = true)
        timer.advance(grace)
        assertEquals(0, clipboard.clears, "a handled copy must not wipe what the user copied afterwards")
        assertEquals(1, settled)
    }

    @Test
    fun `the backup job of an older copy does not cut the newer copy short`() {
        copy("m1")
        timer.advance(life / 2)
        copy("m2")
        expiry.expireFromBackup("m1", markerReadable = true, knownToThisProcess = true)
        expiry.expireFromBackup("m1", markerReadable = true, knownToThisProcess = false)
        assertEquals(0, clipboard.clears)
        assertEquals("m2", clipboard.marker)
        timer.advance(life / 2)
        assertEquals(0, clipboard.clears)
        timer.advance(life / 2)
        assertEquals(1, clipboard.clears)
    }

    @Test
    fun `after the process died the backup job takes the copy over`() {
        // New process: nothing pending in memory, the job carries the marker.
        clipboard.marker = "m1"
        clipboard.readable = false
        expiry.expireFromBackup("m1", markerReadable = true, knownToThisProcess = false)
        assertTrue(expiry.isPending)
        timer.advance(grace)
        assertEquals(1, clipboard.clears)
        assertEquals(1, settled)

        // The same on Android 9, where the clipboard can be read in the background: decided at once and exactly.
        clipboard.readable = true
        clipboard.marker = "copied later"
        expiry.expireFromBackup("m1", markerReadable = true, knownToThisProcess = false)
        assertEquals(1, clipboard.clears)
        assertFalse(expiry.isPending)
        assertEquals(2, settled)
    }

    @Test
    fun `nothing is looked at or cleared without a sensitive copy`() {
        expiry.expire()
        expiry.onClipboardChanged()
        timer.advance(life + grace)
        assertEquals(0, clipboard.looks)
        assertEquals(0, clipboard.clears)
        assertEquals(0, settled)
    }
}
