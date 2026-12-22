package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Sixth audit (2): the signed admin history of a circle. A phone that does not know a circle takes its first copy
 * only from somebody the history proves an admin, from the founder onwards.
 */
class CircleCharterTest {
    /**
     * Stand-in signatures for the pure rules: a key belongs to the identity it names, and a signature is a hash that
     * only the holder of that identity's secret can make. The real Ed25519 is exercised by the app's tests.
     */
    private object FakeCrypto : CharterCrypto {
        fun keyOf(identity: String) = "key:$identity"
        fun sign(identity: String, message: ByteArray): String =
            ConsentCanonical.sha256Hex("secret-of-$identity".toByteArray() + message)

        override fun identityOf(publicKeyB64: String): String? = publicKeyB64.removePrefix("key:").takeIf { publicKeyB64.startsWith("key:") }
        override fun verify(publicKeyB64: String, message: ByteArray, signatureB64: String): Boolean =
            identityOf(publicKeyB64)?.let { sign(it, message) == signatureB64 } ?: false
    }

    private fun id(c: Char) = c.toString().repeat(32)
    private val founder = id('a')
    private val bob = id('b')
    private val carol = id('c')
    private val mallory = id('e')
    private val newcomer = id('f')
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val circleId = CircleIds.derive(founder, nonce)
    private val t0 = 1_800_000_000_000L

    private fun signed(circle: String, r: CharterRecord, by: String = r.signer) = r.copy(sig = FakeCrypto.sign(by, r.canonical(circle)))
    private fun charter(vararg records: CharterRecord) =
        CircleCharter(records.map { it.signer }.distinct().associateWith { FakeCrypto.keyOf(it) }, records.toList())

    private val genesis = signed(circleId, CircleCharters.genesis(founder, nonce, t0))
    private fun role(subject: String, step: Int, signer: String, signerStep: Int = 1) =
        signed(circleId, CharterRecord(CircleCharters.ROLE, subject, step, signer, signerStep, atMs = t0))

    private fun group(admins: Set<String>, members: Set<String>, id: String = circleId) =
        Group(id, "Kruh", founder, admins.first(), members, 3, admins = admins)

    @Test
    fun `a circle id is bound to its founder and nonce`() {
        assertTrue(CircleIds.isFounderBound(circleId))
        assertFalse(CircleIds.isFounderBound("circle-runners"))
        assertFalse(CircleIds.isFounderBound("2f9f4c1e-7a51-4d0e-9d6b-1c2d3e4f5a6b"))
        assertFalse(circleId == CircleIds.derive(mallory, nonce))
        assertFalse(circleId == CircleIds.derive(founder, nonce.reversed()))
    }

    @Test
    fun `the founder's genesis record roots the history and nobody else can make one for that id`() {
        val view = CircleCharters.evaluate(circleId, charter(genesis), FakeCrypto)
        assertEquals(founder, view.founder)
        assertEquals(setOf(founder), view.admins)

        // Mallory signs a genesis for the same id: the id is not derived from her identity.
        val forged = signed(circleId, CircleCharters.genesis(mallory, nonce, t0))
        assertFalse(CircleCharters.evaluate(circleId, charter(forged), FakeCrypto).rooted)
        // Mallory copies the founder's record but cannot sign it; a record signed with her key under his name fails too.
        val unsigned = CircleCharters.genesis(founder, nonce, t0).copy(sig = "00")
        assertFalse(CircleCharters.evaluate(circleId, charter(unsigned), FakeCrypto).rooted)
        val wrongKey = CircleCharter(mapOf(founder to FakeCrypto.keyOf(mallory)), listOf(signed(circleId, CircleCharters.genesis(founder, nonce, t0), by = mallory)))
        assertFalse(CircleCharters.evaluate(circleId, wrongKey, FakeCrypto).rooted)
        // The founder's genesis of another circle proves nothing here.
        val other = CircleIds.derive(founder, nonce.reversed())
        assertFalse(CircleCharters.evaluate(other, charter(genesis), FakeCrypto).rooted)
    }

    @Test
    fun `every admin change is proven from the founder onwards`() {
        // founder -> bob -> carol; then bob gives the role up and carol demotes nobody
        val records = arrayOf(genesis, role(bob, 1, founder), role(carol, 1, bob), role(bob, 2, bob))
        val view = CircleCharters.evaluate(circleId, charter(*records), FakeCrypto)
        assertEquals(setOf(founder, carol), view.admins)
        assertEquals(2, view.step(bob))
        // the order of the records does not matter
        assertEquals(view.admins, CircleCharters.evaluate(circleId, charter(*records.reversedArray()), FakeCrypto).admins)
        // without the link through bob, carol is nobody
        assertEquals(setOf(founder), CircleCharters.evaluate(circleId, charter(genesis, role(carol, 1, bob)), FakeCrypto).admins)
    }

    @Test
    fun `nobody promotes itself and a plain member's signature proves nothing`() {
        // mallory is a member; she signs her own promotion, and one "by the founder" with her key
        val self = signed(circleId, CharterRecord(CircleCharters.ROLE, mallory, 1, mallory, 1, atMs = t0))
        val asFounder = signed(circleId, CharterRecord(CircleCharters.ROLE, mallory, 1, founder, 1, atMs = t0), by = mallory)
        val view = CircleCharters.evaluate(circleId, charter(genesis, self, asFounder), FakeCrypto)
        assertEquals(setOf(founder), view.admins)
        // an admin that was demoted cannot promote itself back
        val back = signed(circleId, CharterRecord(CircleCharters.ROLE, bob, 3, bob, 1, atMs = t0))
        val demoted = CircleCharters.evaluate(circleId, charter(genesis, role(bob, 1, founder), role(bob, 2, founder), back), FakeCrypto)
        assertEquals(setOf(founder), demoted.admins)
        assertFalse(CircleCharters.wellFormed(back))
    }

    @Test
    fun `a record cannot be moved to another circle`() {
        val otherNonce = "ffffffffffffffffffffffffffffffff"
        val other = CircleIds.derive(founder, otherNonce)
        val otherGenesis = signed(other, CircleCharters.genesis(founder, otherNonce, t0))
        // bob is an admin of this circle; his record is replayed in the founder's other circle
        val view = CircleCharters.evaluate(other, charter(otherGenesis, role(bob, 1, founder)), FakeCrypto)
        assertEquals(setOf(founder), view.admins)
    }

    @Test
    fun `the first copy of a founder-bound circle is taken as it is only from a proven admin`() {
        val real = charter(genesis, role(bob, 1, founder))
        val fromBob = group(setOf(founder, bob), setOf(founder, bob, mallory, newcomer))
        assertEquals(CircleAdmission.VERIFIED, CircleAdmissions.firstCopy(fromBob, bob, newcomer, real, FakeCrypto, authorIsContact = true))
        // a proven admin needs no pairing with the newcomer: an admin whose key was only passed on is fine
        assertEquals(CircleAdmission.VERIFIED, CircleAdmissions.firstCopy(fromBob, bob, newcomer, real, FakeCrypto, authorIsContact = false))

        // Sixth audit (2): mallory knows the id and the whole history, and names herself admin in her own copy.
        // Nothing she can send is taken as it is: at most the user is asked, and only when she is a contact.
        val squat = group(setOf(mallory), setOf(mallory, newcomer))
        val selfMade = charter(genesis, role(bob, 1, founder), signed(circleId, CharterRecord(CircleCharters.ROLE, mallory, 1, mallory, 1, atMs = t0)))
        for (shown in listOf(real, null, selfMade)) {
            assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(squat, mallory, newcomer, shown, FakeCrypto, true))
            assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(squat, mallory, newcomer, shown, FakeCrypto, false))
            assertEquals(CircleDoubt.UNPROVEN, CircleAdmissions.doubt(circleId, mallory, shown, FakeCrypto))
        }
        // a device that cannot check signatures takes nothing as proven
        assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(fromBob, bob, newcomer, real, null, true))
        assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(fromBob, bob, newcomer, real, null, false))
    }

    @Test
    fun `an admin on an older release has no history to show and is not locked out`() {
        // bob was made an admin by a co-admin whose release signs nothing, or runs such a release himself: his copy
        // of a founder-bound circle comes with no history, or with one that says nothing about him.
        val fromBob = group(setOf(founder, bob), setOf(founder, bob, newcomer))
        for (shown in listOf(null, charter(genesis), CircleCharter())) {
            assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(fromBob, bob, newcomer, shown, FakeCrypto, true))
            assertEquals(CircleDoubt.UNPROVEN, CircleAdmissions.doubt(circleId, bob, shown, FakeCrypto))
        }
        // the founder's copy of the same circle is proven, whatever bob's phone sent before
        assertEquals(CircleAdmission.VERIFIED, CircleAdmissions.firstCopy(fromBob, founder, newcomer, charter(genesis), FakeCrypto, false))
    }

    @Test
    fun `a copy must still name its sender as admin and the recipient as member`() {
        val real = charter(genesis)
        val notForMe = group(setOf(founder), setOf(founder, bob))
        assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(notForMe, founder, newcomer, real, FakeCrypto, true))
        val senderGone = group(setOf(bob), setOf(bob, newcomer))
        assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(senderGone, founder, newcomer, real, FakeCrypto, true))
        val jump = group(setOf(founder), setOf(founder, newcomer)).copy(version = CircleAdminPolicy.MAX_VERSION_STEP + 1)
        assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(jump, founder, newcomer, real, FakeCrypto, true))
    }

    @Test
    fun `a circle older than the history is never taken silently and never from a passed-on key`() {
        val legacy = group(setOf(bob), setOf(bob, newcomer), id = "circle-runners")
        assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(legacy, bob, newcomer, null, FakeCrypto, authorIsContact = true))
        assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(legacy, bob, newcomer, null, FakeCrypto, authorIsContact = false))
        // a history proves nothing for an id that is not bound to a founder
        assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(legacy, bob, newcomer, charter(genesis), FakeCrypto, true))
        assertEquals(CircleDoubt.LEGACY, CircleAdmissions.doubt("circle-runners", bob, charter(genesis), FakeCrypto))
    }

    @Test
    fun `a takeover proves nothing to a phone that did not see it`() {
        // review B-13: carol took the circle over after the founder went silent, then promoted bob
        val takeover = signed(circleId, CircleCharters.takeover(carol, 1, t0))
        val after = charter(genesis, takeover, role(bob, 1, carol), role(founder, 2, carol))
        val fromCarol = group(setOf(carol, bob), setOf(founder, carol, bob, newcomer))
        // a newly joining phone cannot judge the takeover: only on the user's word, and only from a contact
        assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(fromCarol, carol, newcomer, after, FakeCrypto, true))
        assertEquals(CircleAdmission.UNVERIFIED, CircleAdmissions.firstCopy(fromCarol, bob, newcomer, after, FakeCrypto, true))
        assertEquals(CircleAdmission.REFUSED, CircleAdmissions.firstCopy(fromCarol, carol, newcomer, after, FakeCrypto, false))
        // the invitation says why: the history gets to both only through the takeover
        assertEquals(CircleDoubt.TAKEOVER, CircleAdmissions.doubt(circleId, carol, after, FakeCrypto))
        assertEquals(CircleDoubt.TAKEOVER, CircleAdmissions.doubt(circleId, bob, after, FakeCrypto))
        // the founder itself is still proven without any takeover
        val fromFounder = group(setOf(founder), setOf(founder, newcomer))
        assertEquals(CircleAdmission.VERIFIED, CircleAdmissions.firstCopy(fromFounder, founder, newcomer, after, FakeCrypto, true))

        // a phone that saw the takeover (its own copy has carol as admin) counts it, and what carol signed since
        val seen = group(setOf(carol, bob), setOf(founder, carol, bob)).copy(demotions = mapOf(founder to 1))
        val view = CircleCharters.evaluate(circleId, after, FakeCrypto) { r -> seen.roleLength(r.subject) >= r.step }
        assertEquals(setOf(carol, bob), view.admins)
        // without that, nothing after the takeover counts
        assertEquals(setOf(founder), CircleCharters.evaluate(circleId, after, FakeCrypto).admins)
    }

    @Test
    fun `an admin signs what its copy says and the history lacks`() {
        // founder promoted bob (signed) and offers the circle to carol; mallory was promoted by a co-admin on an older release
        val g = group(setOf(founder, bob, mallory), setOf(founder, bob, carol, mallory))
            .copy(pendingAdminHandover = AdminHandover(carol, founder, t0, t0 + 1000), demotions = mapOf(newcomer to 1))
        val view = CircleCharters.evaluate(circleId, charter(genesis, role(bob, 1, founder)), FakeCrypto)
        val drafts = CircleCharters.missing(g, view, founder, t0)
        assertEquals(
            setOf(Triple(mallory, 1, founder), Triple(carol, 1, founder), Triple(newcomer, 2, founder)),
            drafts.mapTo(HashSet()) { Triple(it.subject, it.step, it.signer) },
        )
        assertTrue(drafts.all { it.type == CircleCharters.ROLE && it.signerStep == 1 && CircleCharters.wellFormed(it.copy(sig = "x")) })
        // nothing is missing once they are signed
        val full = charter(genesis, role(bob, 1, founder), *drafts.map { signed(circleId, it) }.toTypedArray())
        assertTrue(CircleCharters.missing(g, CircleCharters.evaluate(circleId, full, FakeCrypto), founder, t0).isEmpty())
        // somebody the history does not show as an admin signs nothing
        assertTrue(CircleCharters.missing(g, view, mallory, t0).isEmpty())
        assertTrue(CircleCharters.missing(g, CharterView.NONE, founder, t0).isEmpty())
    }

    @Test
    fun `an admin that leaves signs its successor and its own end`() {
        // erasure hand-over: the founder leaves and hands the circle to bob
        val before = group(setOf(founder), setOf(founder, bob, carol))
        val after = CircleAdminPolicy.leaveWithSuccessor(before, founder, bob)!!
        val view = CircleCharters.evaluate(circleId, charter(genesis), FakeCrypto)
        val drafts = CircleCharters.missing(after, view, founder, t0).map { signed(circleId, it) }
        val full = charter(genesis, *drafts.toTypedArray())
        val proven = CircleCharters.evaluate(circleId, full, FakeCrypto)
        assertEquals(setOf(bob), proven.admins)
        assertEquals(2, proven.step(founder))
        // the history still verifies with the founder gone: bob's copy is taken by a phone that never met the founder
        val fromBob = group(setOf(bob), setOf(bob, carol, newcomer))
        assertEquals(CircleAdmission.VERIFIED, CircleAdmissions.firstCopy(fromBob, bob, newcomer, full, FakeCrypto, false))
    }

    @Test
    fun `histories join in any order and keep only what is proven`() {
        val a = charter(genesis, role(bob, 1, founder))
        val b = charter(genesis, role(carol, 1, founder), role(bob, 2, founder))
        val junk = signed(circleId, CharterRecord(CircleCharters.ROLE, mallory, 1, mallory, 1, atMs = t0))
        val ab = CircleCharters.join(circleId, a, CircleCharter(b.keys + (mallory to FakeCrypto.keyOf(mallory)), b.records + junk), FakeCrypto)
        val ba = CircleCharters.join(circleId, b, a, FakeCrypto)
        assertEquals(ab, ba)
        assertEquals(4, ab.records.size)
        assertFalse(mallory in ab.keys)
        assertEquals(setOf(founder, carol), CircleCharters.evaluate(circleId, ab, FakeCrypto).admins)
        // joining the same thing again changes nothing; a history without a root is not taken
        assertEquals(ab, CircleCharters.join(circleId, ab, b, FakeCrypto))
        assertEquals(a, CircleCharters.join(circleId, a, charter(junk), FakeCrypto))
        assertTrue(CircleCharters.join(circleId, null, charter(junk), FakeCrypto).isEmpty)
    }

    @Test
    fun `malformed records are not read`() {
        val odd = listOf(
            genesis.copy(step = 3), genesis.copy(nonce = "short"), role(bob, 0, founder), role("not-an-identity", 1, founder),
            role(bob, 1, founder, signerStep = 2), CharterRecord("other", bob, 1, founder, 1, sig = "x"),
        )
        assertTrue(odd.none { CircleCharters.wellFormed(it) })
    }

    /** What an admin can pile up: a role record for every step of one member, far more than a history holds. */
    private fun filler(count: Int, signer: String = bob) = (1..count).map { role(carol, it, signer) }

    @Test
    fun `a history filled to the brim still takes the next record (ninth audit, 22)`() {
        // Bob, an admin, signs a role record for every step Carol could ever have had.
        val full = CircleCharters.join(circleId, charter(genesis, role(bob, 1, founder)), charter(genesis, role(bob, 1, founder), *filler(254).toTypedArray()), FakeCrypto)
        assertEquals(CircleCharters.MAX_RECORDS, full.records.size)
        // The founder demotes Bob and promotes the newcomer. The kept records used to come first, and these were cut off.
        val next = charter(genesis, role(bob, 2, founder), role(newcomer, 1, founder))
        val joined = CircleCharters.join(circleId, full, next, FakeCrypto)
        val view = CircleCharters.evaluate(circleId, joined, FakeCrypto)
        assertEquals(2, view.step(bob), "Bob's demotion is kept")
        assertEquals(setOf(founder, newcomer), view.admins - carol)
        assertEquals(254, view.step(carol), "what the pile said about Carol is still said, by one record")
        assertTrue(joined.records.size <= CircleCharters.MAX_RECORDS)
        assertTrue(joined.records.size < 10, "a role somebody had in between proves nothing more: ${joined.records.size}")
        // The same from the other side, and again: nothing changes.
        assertEquals(joined, CircleCharters.join(circleId, joined, full, FakeCrypto))
    }

    @Test
    fun `a history over the cap is not thrown away as a whole (ninth audit, 22)`() {
        // An admin's own phone added its record to a full history: 257 and more records used to prove nothing.
        val over = charter(genesis, role(bob, 1, founder), *filler(300).toTypedArray(), role(newcomer, 1, founder))
        val view = CircleCharters.evaluate(circleId, over, FakeCrypto)
        assertTrue(view.rooted)
        assertEquals(setOf(founder, bob, newcomer), view.admins)
        val fitted = CircleCharters.fitted(circleId, over, FakeCrypto)
        assertTrue(fitted.records.size <= CircleCharters.MAX_RECORDS)
        val after = CircleCharters.evaluate(circleId, fitted, FakeCrypto)
        assertEquals(view.admins, after.admins)
        assertEquals(listOf(view.step(bob), view.step(carol), view.step(newcomer)), listOf(after.step(bob), after.step(carol), after.step(newcomer)))
        // A history within the cap is left exactly as it is.
        val small = charter(genesis, role(bob, 1, founder), role(bob, 2, founder))
        assertEquals(small, CircleCharters.fitted(circleId, small, FakeCrypto))
    }

    @Test
    fun `what a cut-down history keeps still counts from the founder onwards`() {
        // founder -> bob -> newcomer -> a pile about Carol signed by the newcomer; then Bob gives the role up.
        val pile = filler(300, signer = newcomer)
        val all = charter(genesis, role(bob, 1, founder), role(newcomer, 1, bob), *pile.toTypedArray(), role(bob, 2, bob))
        val fitted = CircleCharters.fitted(circleId, all, FakeCrypto)
        val view = CircleCharters.evaluate(circleId, fitted, FakeCrypto)
        assertEquals(setOf(founder, newcomer), view.admins)
        assertEquals(listOf(2, 300, 1), listOf(view.step(bob), view.step(carol), view.step(newcomer)))
        assertTrue(fitted.records.any { it.subject == bob && it.step == 1 }, "the role Bob signed the newcomer with stays, or nothing after it counts")
    }
}
