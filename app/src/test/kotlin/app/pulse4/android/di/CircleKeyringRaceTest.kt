package app.pulse4.android.di

import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.sharing.Group
import app.pulse4.sync.MemberKey
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Review H2-V01: the share run and the receive path both write the list of passed-on member keys. */
class CircleKeyringRaceTest : ConsentWorld() {
    private val derive: (String) -> String = { ServiceMigrations.deriveDeliveryHashes(it).first }

    @Test
    fun `a member key that arrives while the share run tidies the keys is not lost`() {
        val alice = Party("alice", 3); val admin = Party("admin", 4); val bob = Party("bob", 5); val carol = Party("carol", 6)
        val data = RoomPulseDataAccess(alice.db)
        val real = RealShareSettingsAccess(alice.settings)
        val circle = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, alice.id, bob.id, carol.id), 1L, admins = setOf(admin.id))
        val receiving = CircleKeyring(data, real, derive)
        assertEquals(1, data.inTransaction { receiving.importKeys(alice.id, admin.id, circle, mapOf(bob.id to MemberKey(bob.pubB64, "Bob")), now) })

        // The share run reads the list; before it writes it back, an update with carol's key is received.
        var incoming: Thread? = null
        val racing = object : ShareSettingsAccess by real {
            override fun getRaw(key: String): String? {
                val read = real.getRaw(key)
                if (key == CircleMemberKeys.KEY && incoming == null) {
                    incoming = thread {
                        data.inTransaction { receiving.importKeys(alice.id, admin.id, circle, mapOf(carol.id to MemberKey(carol.pubB64, "Carol")), now + 1) }
                    }.also { it.join(WAIT_MS) }
                }
                return read
            }
        }
        // bob left the circle meanwhile, so the run has something to write: his key starts its grace period
        val later = circle.copy(members = circle.members - bob.id, version = 2L)
        CircleKeyring(data, racing, derive).maintain(alice.id, mapOf("c1" to later), now + 2) { false }
        assertNotNull(incoming).join()

        val kept = receiving.byIdentity()
        assertEquals(setOf(bob.id, carol.id), kept.keys, "carol's key was written over")
        assertEquals(now + 2, kept.getValue(bob.id).unusedSinceMs)
    }

    private companion object {
        const val WAIT_MS = 400L
    }
}
