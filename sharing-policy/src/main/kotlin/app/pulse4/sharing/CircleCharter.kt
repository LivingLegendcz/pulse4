package app.pulse4.sharing

import kotlinx.serialization.Serializable

/**
 * Circle ids that are bound to the identity of their founder (sixth audit, finding 2).
 *
 * A circle id used to be a random string. The first copy of a circle a phone did not know was taken from any
 * contact that called itself admin in that copy, so whoever knew the id could get in before the real admin and the
 * phone then refused the real admin for good ("circle squatting"). A new circle gets an id that is the hash of its
 * founder's identity and a nonce; the founder proves it with a signed [CharterRecord] of type
 * [CircleCharters.GENESIS], and nobody else can make such a record for that id.
 */
object CircleIds {
    private const val PREFIX = "c1-"
    private const val ID_HEX = 32
    private val BOUND = Regex("c1-[0-9a-f]{32}")
    private val NONCE = Regex("[0-9a-f]{32}")

    /** The id of the circle that [founder] founds with [nonce] (32 hex characters, random). */
    fun derive(founder: String, nonce: String): String =
        PREFIX + ConsentCanonical.sha256Hex("pulse4-circle-id-v1\n$founder\n$nonce".toByteArray(Charsets.UTF_8)).take(ID_HEX)

    /** Was [circleId] made by [derive]? Any other id comes from a release before the binding (a "legacy" circle). */
    fun isFounderBound(circleId: String): Boolean = BOUND.matches(circleId)

    fun wellFormedNonce(nonce: String): Boolean = NONCE.matches(nonce)
}

/**
 * One signed fact of a circle's admin history: [subject] has the admin role [step] ([Group.roleLength]: odd = admin,
 * even = lost the role), says [signer], who was an admin in its own role [signerStep] when it signed.
 *
 * - [CircleCharters.GENESIS]: the founder about itself, with the [nonce] the circle id is derived from.
 * - [CircleCharters.ROLE]: an admin about anybody (a promotion, a handover, a demotion, a removal), or about itself
 *   when it gives the role up. Nobody promotes itself.
 * - [CircleCharters.TAKEOVER]: a member about itself after it took over a circle whose admins went silent (review
 *   B-13). No admin signed it, so it proves nothing to a phone that did not see the takeover happen.
 *
 * The signature is Ed25519 over [canonical], made with the key of [signer] that [CircleCharter.keys] carries.
 */
@Serializable
data class CharterRecord(
    val type: String,
    val subject: String,
    val step: Int,
    val signer: String,
    val signerStep: Int = 0,
    val nonce: String = "",
    val atMs: Long = 0L,
    val sig: String = "",
) {
    /** What is signed. The circle id is part of it, so a record cannot be moved to another circle. */
    fun canonical(circleId: String): ByteArray = listOf(
        "pulse4-circle-charter-v1",
        "circle=" + ConsentCanonical.esc(circleId),
        "type=" + ConsentCanonical.esc(type),
        "subject=" + ConsentCanonical.esc(subject),
        "step=$step",
        "signer=" + ConsentCanonical.esc(signer),
        "signerStep=$signerStep",
        "nonce=" + ConsentCanonical.esc(nonce),
        "at=$atMs",
    ).joinToString("\n").toByteArray(Charsets.UTF_8)

    /** The fact without its signature and time: two records with the same fact say the same thing. */
    val fact: String get() = listOf(type, subject, step.toString(), signer, signerStep.toString(), nonce).joinToString("|")
}

/**
 * The signed admin history of one circle: [records], and the public key (Base64, 64 bytes, as in the pairing QR) of
 * everybody who signed one, by identity. It travels with every membership update; a release that does not know it
 * ignores it.
 */
@Serializable
data class CircleCharter(
    val keys: Map<String, String> = emptyMap(),
    val records: List<CharterRecord> = emptyList(),
) {
    val isEmpty: Boolean get() = records.isEmpty()
}

/** The cryptography a charter needs; the app provides it (the identity of a key, Ed25519). */
interface CharterCrypto {
    /** The identity the 64-byte public key [publicKeyB64] belongs to, `null` when it is no such key. */
    fun identityOf(publicKeyB64: String): String?

    /** Is [signatureB64] the signature of [message] by the Ed25519 half of [publicKeyB64]? */
    fun verify(publicKeyB64: String, message: ByteArray, signatureB64: String): Boolean
}

/** What a charter proves about the admins of its circle. */
class CharterView internal constructor(
    /** The founder whose signed genesis record matches the circle id; `null` = the charter proves nothing. */
    val founder: String?,
    private val steps: Map<String, Int>,
    /** The records that count (authentic and signed by somebody the charter shows as an admin). */
    val valid: List<CharterRecord>,
) {
    val rooted: Boolean get() = founder != null

    /** The proven admin role of [identity] ([Group.roleLength]); 0 = the charter says nothing about it. */
    fun step(identity: String): Int = steps[identity] ?: 0

    /** Everybody the charter shows as an admin now. */
    val admins: Set<String> get() = steps.filterValues { it % 2 == 1 }.keys

    companion object {
        val NONE = CharterView(null, emptyMap(), emptyList())
    }
}

/**
 * The signed admin history of a circle (sixth audit, finding 2).
 *
 * A charter is a set of [CharterRecord]s. It starts at the founder ([CircleIds], the genesis record); every later
 * change of the admin role is a record signed by somebody the charter already shows as an admin. So a phone that
 * knows nothing about a circle can still check, from the founder onwards, that whoever sends it the circle is one of
 * its admins. The records are facts with a causal length, like [Group.demotions]: copies are joined by putting the
 * records together, in any order, and the longest proven role of an identity wins.
 *
 * What a charter cannot prove: that an admin who lost the role did not sign something afterwards with the role it
 * once had. A phone that already knows the circle therefore keeps deciding by its own copy, as before; the charter
 * decides only about a circle the phone does not know yet.
 */
object CircleCharters {
    const val GENESIS = "genesis"
    const val ROLE = "role"
    const val TAKEOVER = "takeover"

    /**
     * A kept history has at most this many records (a circle changes its admins a handful of times in its life).
     * One that would grow beyond is cut down to what still matters ([CharterFit]), never by leaving out what is new.
     */
    const val MAX_RECORDS = 256

    /** Of a history that came with more records than this, only so many are looked at (bounds the signature checks). */
    private const val MAX_READ = 4 * MAX_RECORDS

    /**
     * The longest role a record can speak of: the one that ended for good ([CircleHistory.MAX_COUNT]). Tenth audit
     * (5): the limit used to be the old cap of the counts, so the demotion of an admin that had written that cap
     * next to its own name could not be signed, and the history went on showing it as an admin.
     */
    private const val MAX_STEP = 2 * CircleHistory.MAX_COUNT
    private const val MAX_KEY_CHARS = 128
    private const val MAX_SIG_CHARS = 128
    private val IDENTITY = Regex("[0-9a-f]{32}")
    private val TYPES = setOf(GENESIS, ROLE, TAKEOVER)

    /** A record as it may come from the wire. Says nothing about its signature. */
    fun wellFormed(r: CharterRecord): Boolean = sized(r) && when (r.type) {
        GENESIS -> selfSigned(r) && r.step == 1 && CircleIds.wellFormedNonce(r.nonce)
        TAKEOVER -> selfSigned(r) && r.step % 2 == 1 && r.nonce.isEmpty()
        else -> byAdmin(r)
    }

    /** The identities, numbers and sizes of a record, whatever its type. */
    private fun sized(r: CharterRecord): Boolean =
        r.type in TYPES && IDENTITY.matches(r.subject) && IDENTITY.matches(r.signer) && r.step in 1..MAX_STEP &&
            r.signerStep in 0..MAX_STEP && r.sig.length in 1..MAX_SIG_CHARS && r.atMs >= 0L

    /** A record somebody makes about itself without a role to sign with (genesis, takeover). */
    private fun selfSigned(r: CharterRecord): Boolean = r.subject == r.signer && r.signerStep == 0

    /** An admin signs in an odd role of its own; it gives a role to others only, and may give up its own. */
    private fun byAdmin(r: CharterRecord): Boolean =
        r.signerStep % 2 == 1 && r.nonce.isEmpty() && (r.subject != r.signer || r.step == r.signerStep + 1)

    /**
     * What [charter] proves about the admins of [circleId]. A takeover record counts only where [trustTakeover] says
     * so: on a phone whose own copy of the circle agrees with it.
     */
    fun evaluate(
        circleId: String,
        charter: CircleCharter?,
        crypto: CharterCrypto,
        trustTakeover: (CharterRecord) -> Boolean = { false },
    ): CharterView = proven(circleId, authentic(circleId, charter, crypto), trustTakeover)

    /** What the [authentic] records of a charter prove, from the founder's genesis record onwards. */
    private fun proven(circleId: String, authentic: List<CharterRecord>, trustTakeover: (CharterRecord) -> Boolean): CharterView {
        val genesis = authentic.firstOrNull { it.type == GENESIS && CircleIds.derive(it.signer, it.nonce) == circleId }
            ?: return CharterView.NONE
        val proven = HashSet<Pair<String, Int>>()
        val valid = ArrayList<CharterRecord>()
        proven += genesis.subject to 1
        valid += genesis
        val open = authentic.filterTo(ArrayList()) { it.type != GENESIS }
        // A record counts once its signer's role is proven; every pass adds at least one record or ends.
        var added = true
        while (added && open.isNotEmpty()) {
            added = false
            val left = open.iterator()
            while (left.hasNext()) {
                val r = left.next()
                val counts = if (r.type == TAKEOVER) trustTakeover(r) else (r.signer to r.signerStep) in proven
                if (counts) {
                    proven += r.subject to r.step
                    valid += r
                    left.remove()
                    added = true
                }
            }
        }
        val steps = HashMap<String, Int>()
        for ((id, step) in proven) if (step > (steps[id] ?: 0)) steps[id] = step
        return CharterView(genesis.subject, steps, valid)
    }

    /** The records of [charter] that are well formed and really signed by the key of their signer. */
    private fun authentic(circleId: String, charter: CircleCharter?, crypto: CharterCrypto): List<CharterRecord> {
        if (charter == null || !CircleIds.isFounderBound(circleId)) return emptyList()
        // Ninth audit (22): a history over the cap used to prove nothing at all, so one record too many (an admin's
        // own phone added it without a cap) cost the circle its whole proof. The size bounds the work, not the proof.
        val read = if (charter.records.size <= MAX_READ) charter.records else charter.records.sortedBy { it.type != GENESIS }.take(MAX_READ)
        val owners = HashMap<String, Boolean>()
        return read.filter { r ->
            val key = charter.keys[r.signer]?.takeIf { it.length <= MAX_KEY_CHARS }
            key != null && wellFormed(r) &&
                owners.getOrPut(r.signer) { crypto.identityOf(key) == r.signer } &&
                crypto.verify(key, r.canonical(circleId), r.sig)
        }.distinctBy { it.fact }
    }

    /**
     * [known] with what [incoming] adds: only the records that count in both together (so nothing unproven piles
     * up), each fact once, with the keys of their signers. The same in any order of joining.
     */
    fun join(
        circleId: String,
        known: CircleCharter?,
        incoming: CircleCharter?,
        crypto: CharterCrypto,
        trustTakeover: (CharterRecord) -> Boolean = { false },
    ): CircleCharter {
        val a = known ?: CircleCharter()
        if (incoming == null || incoming.isEmpty) return a
        // Ninth audit (22): the kept records used to come first and the list was cut at the cap, so a history an
        // admin had filled up could never take another record (its own demotion, the next admin). Everything proven
        // is looked at, and what does not fit is chosen by what it still proves ([CharterFit]).
        val all = CircleCharter(incoming.keys + a.keys, (a.records + incoming.records).distinctBy { it.fact })
        val view = evaluate(circleId, all, crypto, trustTakeover)
        return if (view.rooted) CharterFit.kept(all.keys, view) else a
    }

    /**
     * The records the admin [self] still has to sign so that the charter says what its copy [g] says about the
     * admin role (unsigned, [CharterRecord.sig] empty). [view] is what the charter proves now. An admin signs for
     * every admin and former admin of [g], for the member it offers the circle to ([Group.pendingAdminHandover]:
     * the offer is signed when it is made, because the admin may be gone when it is taken), and for itself when it
     * gives the role up. Nothing when the charter does not show [self] as an admin: then somebody else has to sign.
     */
    fun missing(g: Group, view: CharterView, self: String, nowMs: Long): List<CharterRecord> {
        val mine = view.step(self)
        if (!view.rooted || mine % 2 == 0 || g.dissolved) return emptyList()
        val wanted = LinkedHashMap<String, Int>()
        for (id in (g.effectiveAdmins + g.demotions.keys).sorted()) wanted[id] = g.roleLength(id)
        g.pendingAdminHandover?.takeIf { it.initiatedBy == self && it.targetMemberId !in g.effectiveAdmins }?.let {
            wanted[it.targetMemberId] = g.roleLength(it.targetMemberId) + 1
        }
        return wanted.mapNotNull { (id, step) ->
            val own = id == self
            when {
                step <= view.step(id) || step > MAX_STEP -> null
                // Nobody promotes itself; its own role an admin only ends, and only the one it signs with.
                own && step != mine + 1 -> null
                else -> CharterRecord(ROLE, id, step, self, mine, atMs = nowMs)
            }
        }
    }

    /** The founder's first record of a circle it founds with [nonce] (unsigned). */
    fun genesis(founder: String, nonce: String, nowMs: Long): CharterRecord =
        CharterRecord(GENESIS, founder, 1, founder, nonce = nonce, atMs = nowMs)

    /** The record of [claimant], who took the circle over and now has the admin role [step] (unsigned). */
    fun takeover(claimant: String, step: Int, nowMs: Long): CharterRecord =
        CharterRecord(TAKEOVER, claimant, step, claimant, atMs = nowMs)
}

/** Ninth audit (22): what a history that grew over [CircleCharters.MAX_RECORDS] keeps. */
object CharterFit {
    /**
     * [charter] as it is while it fits [CircleCharters.MAX_RECORDS]; otherwise only what it proves, cut down to the
     * records that still matter. For the phone that adds its own records to the history it keeps.
     */
    fun fitted(circleId: String, charter: CircleCharter, crypto: CharterCrypto, trustTakeover: (CharterRecord) -> Boolean = { false }): CircleCharter {
        if (charter.records.size <= CircleCharters.MAX_RECORDS) return charter
        val view = CircleCharters.evaluate(circleId, charter, crypto, trustTakeover)
        return if (view.rooted) kept(charter.keys, view) else charter
    }

    internal fun kept(keys: Map<String, String>, view: CharterView): CircleCharter {
        val records = (if (view.valid.size <= CircleCharters.MAX_RECORDS) view.valid else needed(view))
            .sortedWith(compareBy<CharterRecord> { it.type != CircleCharters.GENESIS }.thenBy { it.fact })
        val signers = records.mapTo(HashSet()) { it.signer }
        return CircleCharter(keys.filterKeys { it in signers }.toSortedMap(), records)
    }

    /**
     * The records of [view] a history cannot do without: the founder's, for every identity the one that proves the
     * role it has now (its longest), and whatever those need to count (the role their signers signed with, back to
     * the founder). A role somebody had in between, and a second signature under the same fact, prove nothing more.
     * Should even that be too much, the identities with the longest histories give way last.
     */
    private fun needed(view: CharterView): List<CharterRecord> {
        // [CharterView.valid] is in the order of proof: the first record of a role comes after its signer's.
        val first = LinkedHashMap<Pair<String, Int>, CharterRecord>()
        for (r in view.valid) if (r.subject to r.step !in first) first[r.subject to r.step] = r
        val keep = LinkedHashSet<CharterRecord>()
        fun take(role: Pair<String, Int>) {
            var next: Pair<String, Int>? = role
            while (next != null) {
                val r = first[next] ?: return
                if (!keep.add(r)) return
                next = if (r.type == CircleCharters.ROLE) r.signer to r.signerStep else null
            }
        }
        view.valid.firstOrNull { it.type == CircleCharters.GENESIS }?.let { keep += it }
        for (now in first.keys.filter { (id, step) -> step == view.step(id) }.sortedByDescending { it.second }) {
            if (keep.size >= CircleCharters.MAX_RECORDS) break
            take(now)
        }
        return keep.take(CircleCharters.MAX_RECORDS)
    }
}

/** What a phone does with the first copy of a circle it does not know. */
enum class CircleAdmission {
    /** The charter proves that the sender is an admin of this circle: the copy is taken as it is. */
    VERIFIED,

    /**
     * Nothing proves that the sender administers this circle ([CircleDoubt] says why). The copy comes from a contact
     * the user paired with in person; the user decides.
     */
    UNVERIFIED,

    /** Not taken. */
    REFUSED,
}

/** Why the first copy of a circle cannot be verified ([CircleAdmission.UNVERIFIED]); the invitation says it. */
enum class CircleDoubt {
    /** The circle is older than the signed history: its id is not bound to a founder. */
    LEGACY,

    /** The history leads to the sender only through a takeover (review B-13), which nobody but the sender signed. */
    TAKEOVER,

    /** The circle has a founder-bound id, but the copy came without a history that shows the sender as an admin. */
    UNPROVEN,
}

/**
 * The one check for the first copy of a circle (sixth audit, findings 2, 28 and 30). Every path that can bring a
 * circle the phone does not know (a membership update, both handover messages, an invitation parked on a minor's
 * phone) asks here.
 */
object CircleAdmissions {
    /**
     * May the device [recipient] take [g] from [author] as the first copy of a circle it does not know?
     *
     * As before, the sender must be an admin and member of its own copy and name the recipient as a member. What is
     * new: that alone is what any contact can write about itself, so it is no longer enough.
     * - A copy is taken as it is only when the circle has a founder-bound id ([CircleIds]) and the [charter] shows
     *   the sender as an admin, from the founder onwards ([CircleAdmission.VERIFIED]).
     * - Any other copy proves nothing ([doubt]): the circle is older than the charter, its admin took it over, or
     *   the sender has no history to show (an admin on an older release, or somebody who made the circle up). Such
     *   a copy is taken only from a contact ([authorIsContact]: paired in person, never somebody whose key another
     *   admin merely passed on), and only as an invitation the user has to confirm ([CircleAdmission.UNVERIFIED]).
     *   It never stands in the way of a proven copy.
     */
    @Suppress("LongParameterList")
    fun firstCopy(
        g: Group,
        author: String,
        recipient: String,
        charter: CircleCharter?,
        crypto: CharterCrypto?,
        authorIsContact: Boolean,
    ): CircleAdmission {
        val shaped = g.version in 1..CircleAdminPolicy.MAX_VERSION_STEP && CircleAdminPolicy.hasAuthority(g, author) && recipient in g.members
        return when {
            !shaped -> CircleAdmission.REFUSED
            proves(g.id, author, charter, crypto) -> CircleAdmission.VERIFIED
            authorIsContact -> CircleAdmission.UNVERIFIED
            else -> CircleAdmission.REFUSED
        }
    }

    /** Does [charter] show [author] as an admin of [circleId], from the founder onwards and without a takeover? */
    fun proves(circleId: String, author: String, charter: CircleCharter?, crypto: CharterCrypto?): Boolean =
        crypto != null && CircleIds.isFounderBound(circleId) && author in CircleCharters.evaluate(circleId, charter, crypto).admins

    /**
     * Tenth audit (35): does [author] still prove to be an admin to a device that already keeps the copy [existing]
     * of the circle (it left or was removed, and [author] adds it back)? The history [sent] with the message is
     * joined with the one the device [kept], so a record the sender left out (its own demotion) counts, and the
     * role it proves must be at least as long as the one [existing] knows of it ([Group.roleLength]): a copy that
     * saw the sender lose the role is not overruled by the records from before.
     */
    fun provesToKnown(existing: Group, author: String, kept: CircleCharter?, sent: CircleCharter?, crypto: CharterCrypto?): Boolean {
        if (crypto == null || !CircleIds.isFounderBound(existing.id)) return false
        val all = CircleCharters.join(existing.id, kept, sent, crypto)
        val step = CircleCharters.evaluate(existing.id, all, crypto).step(author)
        return step % 2 == 1 && step >= existing.roleLength(author)
    }

    /** Why a copy of [circleId] from [author] that [proves] nothing cannot be verified. */
    fun doubt(circleId: String, author: String, charter: CircleCharter?, crypto: CharterCrypto?): CircleDoubt = when {
        !CircleIds.isFounderBound(circleId) -> CircleDoubt.LEGACY
        // What the charter would show if every takeover in it were true.
        crypto != null && author in CircleCharters.evaluate(circleId, charter, crypto) { true }.admins -> CircleDoubt.TAKEOVER
        else -> CircleDoubt.UNPROVEN
    }
}
