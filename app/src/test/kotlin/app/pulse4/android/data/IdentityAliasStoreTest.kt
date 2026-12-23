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
}
