package app.pulse4.android.ui

import androidx.compose.runtime.saveable.SaverScope
import app.pulse4.android.net.RelayDirectoryClient
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.ScannedRelay
import app.pulse4.ui.ListedRelay
import app.pulse4.ui.RelayQuestion
import java.io.IOException
import java.io.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The unfinished choice of a relay server: pages, what was picked, and that a rotation loses none of it. */
class RelayChoiceEntryTest {
    private val relay = assertNotNull(RelayAddress.of("relay.example.org", 4965))
    private val other = assertNotNull(RelayAddress.of("other.example.org", 4242))

    private fun rotated(entry: RelayChoiceEntry?): RelayChoiceEntry? {
        val saved = with(RelayChoiceEntry.Saver) { SaverScope { it is Serializable }.save(entry) }
        return saved?.let(RelayChoiceEntry.Saver::restore)
    }

    @Test fun `nothing is picked until the user picks it`() {
        for (first in RelayPage.entries) assertNull(RelayChoiceEntry(first, "Petr", relay).picked)
        val entry = RelayChoiceEntry(RelayPage.WHERE)
        entry.open(RelayPage.SOURCES)
        entry.listed = listOf(ListedRelay("A", relay), ListedRelay("B", other))
        entry.open(RelayPage.DIRECTORY)
        assertNull(entry.picked)
    }

    @Test fun `an unfinished choice survives a rotation`() {
        val entry = assertNotNull(RelayChoiceEntry.forQuestion(RelayQuestion.USE_SAME, "Petr", relay))
        entry.open(RelayPage.DIRECTORY)
        entry.listed = listOf(ListedRelay("První", relay), ListedRelay("Druhý", other))
        entry.pick(ScannedRelay(other, "ab".repeat(16)))
        entry.ownHost = "my.example"
        entry.ownPort = "1"
        entry.filter = "ex"

        val back = assertNotNull(rotated(entry))

        assertEquals(listOf(RelayPage.SAME, RelayPage.DIRECTORY), listOf(back.first, back.page))
        assertEquals("Petr", back.contactName)
        assertEquals(relay, back.offered)
        assertEquals(entry.picked, back.picked)
        assertEquals(entry.listed, back.listed)
        assertEquals(listOf("my.example", "1", "ex"), listOf(back.ownHost, back.ownPort, back.filter))
        assertNull(rotated(null))
        val asked = assertNotNull(rotated(RelayChoiceEntry.forQuestion(RelayQuestion.DIFFERENT, "Petr", relay, "id")))
        assertEquals(listOf<Any?>("id", relay, false), listOf(asked.contactId, asked.offered, asked.offering))
        assertTrue(assertNotNull(rotated(RelayChoiceEntry(RelayPage.SOURCES, "Petr", contactId = "id"))).offering)
        assertNull(assertNotNull(rotated(RelayChoiceEntry(RelayPage.WHERE))).listed)
    }

    @Test fun `back goes one page up, drops the pick and stops at the first page and after saving`() {
        val entry = RelayChoiceEntry(RelayPage.WHERE)
        assertFalse(entry.back())
        entry.open(RelayPage.SOURCES)
        entry.scanned(ScannedRelay(relay, null))
        assertEquals(RelayPage.CONFIRM, entry.page)
        assertTrue(entry.back())
        assertEquals(RelayPage.SOURCES to null, entry.page to entry.picked)
        assertTrue(entry.back())
        assertEquals(RelayPage.WHERE, entry.page)
        entry.done(reticulum = true, needsMailbox = true)
        assertEquals(RelayPage.MAILBOX, assertNotNull(rotated(entry)).page, "a saved server without a mailbox asks for one")
        assertFalse(entry.back())
        entry.done()
        assertTrue(entry.page == RelayPage.DONE && entry.confirmedReticulum)
        assertFalse(entry.back())
        val settings = RelayChoiceEntry(RelayPage.SOURCES).apply { open(RelayPage.OWN) }
        assertTrue(settings.back() && !settings.back())
    }

    @Test fun `a typed address takes the port from the text or from its own field`() {
        val entry = RelayChoiceEntry(RelayPage.OWN)
        assertNull(entry.ownAddress())
        entry.ownHost = "relay.example.org"
        entry.ownPort = "4965"
        assertEquals(relay, entry.ownAddress())
        entry.ownHost = " other.example.org:4242 "
        assertEquals(other, entry.ownAddress())
        entry.ownHost = "https://relay.example.org"
        assertNull(entry.ownAddress())
    }

    @Test fun `the reason a relay was not used belongs to that relay only`() {
        val entry = RelayChoiceEntry(RelayPage.SOURCES)
        entry.open(RelayPage.DIRECTORY)
        entry.pick(ScannedRelay(relay, null))
        entry.problem = "unreachable"
        assertEquals("unreachable", entry.problem)
        entry.pick(ScannedRelay(other, null))
        assertNull(entry.problem)
        entry.problem = "unreachable"
        assertTrue(entry.back())
        assertNull(entry.problem)
        entry.problem = "unreachable"
        entry.done(reticulum = true)
        assertNull(entry.problem)
    }

    @Test fun `the question decides the first page`() {
        assertNull(RelayChoiceEntry.forQuestion(RelayQuestion.NONE, "Petr", relay))
        val pages = RelayQuestion.entries.mapNotNull { RelayChoiceEntry.forQuestion(it, "Petr", relay)?.page }
        assertEquals(listOf(RelayPage.WHERE, RelayPage.SAME, RelayPage.DIFFERENT, RelayPage.ASK_PARENT), pages)
    }

    @Test fun `the directory is searched by name and address`() {
        val rows = listOf(ListedRelay("Praha", relay), ListedRelay("Brno", other))
        assertEquals(rows, filterRelays(rows, "  "))
        assertEquals(listOf(rows[0]), filterRelays(rows, "praha"))
        assertEquals(listOf(rows[1]), filterRelays(rows, "OTHER.ex"))
    }

    @Test fun `loading the directory asks one address and fails softly`() {
        val asked = mutableListOf<String>()
        fun client(answer: () -> HttpResponse) = RelayDirectoryClient(
            object : HttpGateway {
                override fun get(url: String, headers: Map<String, String>): HttpResponse { asked += url; return answer() }
                override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse = error("never posts")
            },
            shuffle = { it.reversed() },
        )
        val body = """{"data":[{"name":"A","type":"tcp","host":"relay.example.org","port":4965},{"name":"B","type":"tcp","host":"other.example.org","port":4242}]}"""
        assertEquals(listOf(other, relay), client { HttpResponse(200, emptyMap(), body) }.load()?.map { it.address })
        assertNull(client { HttpResponse(503, emptyMap(), body) }.load())
        assertNull(client { HttpResponse(200, emptyMap(), "<html>") }.load())
        assertNull(client { throw IOException("offline") }.load())
        assertEquals(setOf(RelayDirectoryClient.URL), asked.toSet())
    }
}
