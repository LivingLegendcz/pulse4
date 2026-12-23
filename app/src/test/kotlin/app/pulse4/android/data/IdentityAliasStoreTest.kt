package app.pulse4.android.data

import app.pulse4.sharing.IdentityAlias
import app.pulse4.sharing.IdentityChangeKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review I-01 / B-05: the bounded list of retired identities ([IdentityAliasStore]). */
class IdentityAliasStoreTest {
    private val settings = HashMap<String, String>()

    private fun add(oldId: String, newId: String, atMs: Long, kind: IdentityChangeKind = IdentityChangeKind.SIGNED_ROTATION) =
        IdentityAliasStore.add(settings::get, settings::put, IdentityAlias(oldId, newId, "key-$oldId", kind, atMs))

    private fun aliases() = IdentityAliasStore.load(settings::get)

    @Test
    fun `a contact that keeps changing its key cannot push out the retired key of a guardian`() {
        // The child's phone keeps the old key of its guardian: it is what still verifies the approval of a second
        // guardian. The list is bounded and used to drop its oldest entries whoever they belonged to.
        add("guardian-old", "guardian-new", atMs = 1)
        var current = "friend-0"
        repeat(IdentityAliasStore.MAX_ENTRIES + 200) { i ->
            val next = "friend-${i + 1}"
            add(current, next, atMs = 10L + i)
            current = next
        }

        assertEquals("key-guardian-old", aliases().retiredKey("guardian-old"))
        assertEquals("guardian-new", aliases().current("guardian-old"))
        // The friend's own chain keeps its nearest former identities only.
        val friend = aliases().entries.filter { it.oldId.startsWith("friend-") }
        assertEquals(IdentityAliasStore.MAX_CHAIN_ENTRIES, friend.size)
        assertEquals(current, friend.maxBy { it.atMs }.newId)
        assertNotNull(aliases().aliasOf("friend-${IdentityAliasStore.MAX_ENTRIES + 199}"))
        assertNull(aliases().aliasOf("friend-0"))
    }

    @Test
    fun `identities merged into one contact count as one chain and a loop does not hang`() {
        // Two old phones of one person confirmed in person, then a signed rotation, then (by mistake) a change back.
        add("a1", "b", atMs = 1, kind = IdentityChangeKind.IN_PERSON)
        add("a2", "b", atMs = 2, kind = IdentityChangeKind.IN_PERSON)
        add("b", "c", atMs = 3)
        add("c", "b", atMs = 4)

        assertEquals(setOf("a1", "a2", "b", "c"), aliases().entries.map { it.oldId }.toSet())
        assertTrue(aliases().formerIds("b").containsAll(listOf("c", "a1", "a2")))
    }

    @Test
    fun `a newer change of the same identity replaces the older one`() {
        add("a", "b", atMs = 1)
        add("a", "c", atMs = 2)

        assertEquals(listOf("c"), aliases().entries.map { it.newId })
    }

    @Test
    fun `many contacts with one change each cannot push out the retired key of a family link`() {
        // Audit 2026-12-23 (10, finding 22): each contact stays within its chain bound, but together they fill the list.
        val linked = setOf("guardian-new")
        IdentityAliasStore.add(settings::get, settings::put, IdentityAlias("guardian-old", "guardian-new", "key-guardian-old", IdentityChangeKind.SIGNED_ROTATION, 1), linked)
        repeat(IdentityAliasStore.MAX_ENTRIES + 50) { i ->
            IdentityAliasStore.add(settings::get, settings::put, IdentityAlias("c$i-old", "c$i-new", "key-c$i", IdentityChangeKind.SIGNED_ROTATION, 10L + i), linked)
        }
        assertEquals("key-guardian-old", aliases().retiredKey("guardian-old"))
        assertEquals(IdentityAliasStore.MAX_ENTRIES, aliases().entries.size)
        assertNull(aliases().aliasOf("c0-old"), "the oldest unlinked entry goes first")
    }

    /** [count] contacts change their key once each, from [firstAt] on; [linked] is what the phone's guardian records rest on. */
    private fun flood(count: Int, firstAt: Long, linked: Set<String> = emptySet()) = repeat(count) { i ->
        IdentityAliasStore.add(settings::get, settings::put, IdentityAlias("c$i-old", "c$i-new", "key-c$i", IdentityChangeKind.SIGNED_ROTATION, firstAt + i), linked)
    }

    @Test
    fun `what the user of this phone confirmed is not pushed out by other people's key changes`() {
        // Audit 10, findings 22 and 24 together: the entry of an in-person confirmation is what says that the old key
        // vouches for nothing any more. It names nobody the guardian records rest on, and it is the oldest entry.
        add("dad-lost", "dad-new", atMs = 1, kind = IdentityChangeKind.IN_PERSON)
        add("guardian-before", "guardian-after", atMs = 2, kind = IdentityChangeKind.GUARDIAN_SUCCESSION)
        add("me-before", "me", atMs = 3, kind = IdentityChangeKind.OWN_ROTATION)
        flood(IdentityAliasStore.MAX_ENTRIES + 50, firstAt = 10)

        assertEquals(IdentityAliasStore.MAX_ENTRIES, aliases().entries.size, "precondition: the list is full and lost entries")
        assertEquals(IdentityChangeKind.IN_PERSON, aliases().aliasOf("dad-lost")?.kind)
        assertNull(aliases().standingKey("dad-lost"), "the lost key still vouches for nothing")
        assertEquals("key-guardian-before", aliases().standingKey("guardian-before"))
        assertEquals("me", aliases().current("me-before"))
        assertNull(aliases().aliasOf("c0-old"), "the oldest change of somebody else goes first")
    }

    @Test
    fun `the retired key of somebody the guardian records name stays, also under the id the records know`() {
        // A guardian's phone: the consent rows keep the id another guardian had when it signed them ("dad-old"), and
        // that guardian is no family link of this phone. The entry does not lead to a linked id; it replaced one.
        val linked = setOf("dad-old")
        IdentityAliasStore.add(settings::get, settings::put, IdentityAlias("dad-old", "dad-new", "key-dad-old", IdentityChangeKind.SIGNED_ROTATION, 1), linked)
        flood(IdentityAliasStore.MAX_ENTRIES + 50, firstAt = 10, linked = linked)

        assertEquals("key-dad-old", aliases().standingKey("dad-old"))
        assertEquals("dad-new", aliases().standing("dad-old"))
        assertEquals(IdentityAliasStore.MAX_ENTRIES, aliases().entries.size)
    }

    @Test
    fun `when the user's own entries and the linked ones do not all fit, the user's stay`() {
        add("lost", "replacement", atMs = 1, kind = IdentityChangeKind.IN_PERSON)
        // More signed changes than fit, each of them of somebody the guardian records name.
        val named = (0 until IdentityAliasStore.MAX_ENTRIES + 10).map { "g$it-old" }.toSet()
        named.forEachIndexed { i, old ->
            IdentityAliasStore.add(settings::get, settings::put, IdentityAlias(old, "$old-new", "key-$old", IdentityChangeKind.SIGNED_ROTATION, 10L + i), named)
        }

        assertEquals(IdentityAliasStore.MAX_ENTRIES, aliases().entries.size)
        assertEquals(IdentityChangeKind.IN_PERSON, aliases().aliasOf("lost")?.kind, "nothing from outside pushes it out")
        assertNull(aliases().aliasOf("g0-old"), "the oldest of the linked entries goes instead")
    }
}
