package app.pulse4.android.notify

import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** H2-03: ústřední oznamovač žádostí nad skutečným nastavením (Room), s náhradou systémových oznámení. */
class IncomingRequestNotifierTest {
    private val link = IncomingRequest(RequestKind.FAMILY_LINK, "link-1", from = "Dítě")
    private val consent = IncomingRequest(RequestKind.GUARDIAN_CONSENT, "req-1", from = "Dítě")

    @Test
    fun `a waiting request is notified once, also after the app is started again`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        val poster = RecordingPoster()
        val waiting = mutableListOf(link)
        IncomingRequestNotifier(settings, poster).apply { registerSource(setOf(RequestKind.FAMILY_LINK)) { waiting } }.reconcile()
        assertEquals(listOf(link.tag), poster.posted)

        // A new process: the same settings, a new notifier.
        val again = IncomingRequestNotifier(Settings(db), poster).apply { registerSource(setOf(RequestKind.FAMILY_LINK)) { waiting } }
        again.reconcile()
        assertEquals(listOf(link.tag), poster.posted, "the request was announced again after a restart")
    }

    @Test
    fun `a handled request loses its notification and a new one is announced`() = withJdbcRoomDb { db ->
        val poster = RecordingPoster()
        val waiting = mutableListOf(link)
        val notifier = IncomingRequestNotifier(Settings(db), poster).apply {
            registerSource(setOf(RequestKind.FAMILY_LINK, RequestKind.GUARDIAN_CONSENT)) { waiting }
        }
        notifier.reconcile()
        waiting.clear()
        waiting += consent
        notifier.reconcile()
        assertEquals(setOf(consent.tag), poster.visible.keys)
        assertEquals(listOf(link.tag, consent.tag), poster.posted)
    }

    @Test
    fun `a source that fails keeps the notifications of its requests`() = withJdbcRoomDb { db ->
        val poster = RecordingPoster()
        var broken = false
        val notifier = IncomingRequestNotifier(Settings(db), poster).apply {
            registerSource(setOf(RequestKind.FAMILY_LINK)) { check(!broken) { "database busy" }; listOf(link) }
            registerSource(setOf(RequestKind.GUARDIAN_CONSENT)) { listOf(consent) }
        }
        notifier.reconcile()
        broken = true
        notifier.reconcile()
        assertEquals(setOf(link.tag, consent.tag), poster.visible.keys)
        assertEquals(listOf(consent), notifier.waiting(), "the requests that could be read are still counted")
    }

    @Test
    fun `a request that could not be shown is announced once notifications are allowed`() = withJdbcRoomDb { db ->
        val poster = RecordingPoster().apply { allowed = false }
        val notifier = IncomingRequestNotifier(Settings(db), poster).apply { registerSource(setOf(RequestKind.FAMILY_LINK)) { listOf(link) } }
        notifier.reconcile()
        assertTrue(poster.visible.isEmpty())

        poster.allowed = true
        notifier.reconcile()
        assertEquals(setOf(link.tag), poster.visible.keys)
    }

    @Test
    fun `several requests that arrive together alert once, and a flood is announced once up to the limit`() = withJdbcRoomDb { db ->
        val poster = RecordingPoster()
        val cap = app.pulse4.ui.IncomingRequestPlanner.MAX_ANNOUNCED_PER_KIND
        val flood = (1..cap * 3).map { IncomingRequest(RequestKind.GUARDIAN_CONSENT, "req-$it", from = "Dítě") }
        val waiting = (listOf(link) + flood).toMutableList()
        val notifier = IncomingRequestNotifier(Settings(db), poster).apply {
            registerSource(setOf(RequestKind.FAMILY_LINK, RequestKind.GUARDIAN_CONSENT)) { waiting }
        }
        notifier.reconcile()
        assertEquals(cap + 1, poster.posted.size)
        assertEquals(listOf(link.tag), poster.alerted, "one batch makes one sound")

        repeat(3) { notifier.reconcile() }
        assertEquals(cap + 1, poster.posted.size, "the waiting requests were announced again")

        // One announced request is handled: the next waiting one takes its place and alerts.
        waiting.remove(flood.first())
        notifier.reconcile()
        assertEquals(flood[cap].tag, poster.posted.last())
        assertEquals(listOf(link.tag, flood[cap].tag), poster.alerted)
        assertTrue(flood.first().tag !in poster.visible)
    }

    @Test
    fun `a part of the app without a source announces and withdraws its own request`() = withJdbcRoomDb { db ->
        val poster = RecordingPoster()
        val notifier = IncomingRequestNotifier(Settings(db), poster).apply { registerSource(setOf(RequestKind.FAMILY_LINK)) { emptyList() } }
        val proposal = IncomingRequest(RequestKind.PLAN_PROPOSAL, "proposal-1", from = "Trenér", subject = "Jarní plán")
        notifier.notify(proposal)
        notifier.notify(proposal)
        assertEquals(listOf(proposal.tag), poster.posted)
        // Sources of other kinds do not touch it.
        notifier.reconcile()
        assertEquals(setOf(proposal.tag), poster.visible.keys)

        notifier.cancel(RequestKind.PLAN_PROPOSAL, "proposal-1")
        assertTrue(poster.visible.isEmpty())
        notifier.notify(proposal)
        assertEquals(2, poster.posted.size, "a withdrawn request that comes back is a new request")
    }
}
