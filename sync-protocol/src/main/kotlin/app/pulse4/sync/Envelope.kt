package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Návrhové ochranné limity aplikace; nejsou to limity Reticula a cizí schránka může mít přísnější. */
data class ProtocolLimits(
    val maxEventBytes: Int = 128 * 1024,
    val summaryTargetBytes: Int = 4 * 1024,
    val maxQueueBytes: Long = 100L * 1024 * 1024,
    val unackedSummaryTtlMs: Long = 7L * 24 * 3600 * 1000,
    /**
     * Zprávu, jejíž uložení propagation uzel potvrdil, uzel drží až do vypršení ([NODE_MESSAGE_EXPIRY_MS]) a stejnou
     * zprávu podruhé nepřijme. Opakovat vklad dřív proto nic nedoručí, jen stojí data a baterii; výjimkou je změna uzlu
     * ([OutboxManager.redepositStored]).
     */
    val storedPropagationRetryMs: Long = NODE_MESSAGE_EXPIRY_MS,
    val storedPropagationTtlMs: Long = 14L * 24 * 3600 * 1000,
    /**
     * Řídicí zprávy (odebrání, změna členství, zrušení vazby) pro příjemce, který si je nevyzvedl, se po této době
     * přestanou držet ve frontě. Odebrání pak znovu vytvoří plánovač, až se příjemce ozve.
     */
    val controlTtlMs: Long = NODE_MESSAGE_EXPIRY_MS,
) {
    companion object {
        /** Výchozí doba, po kterou LXMF propagation uzel drží nevyzvednutou zprávu (`LXMRouter.MESSAGE_EXPIRY`). */
        const val NODE_MESSAGE_EXPIRY_MS: Long = 30L * 24 * 3600 * 1000
    }
}

object Kinds {
    /**
     * Pozdrav nového kontaktu (H2-01): odesílatel si příjemce přidal z QR kódu a posílá mu svůj veřejný klíč a jméno
     * ([ContactHello]). Příjemce, který odesílatele nezná, ho ukáže jako žádost o spárování s otiskem klíče a nikdy ho
     * nepřijme sám; od známého kontaktu potvrzuje, že spárování je oboustranné. Starší verze ho od kontaktu odmítnou
     * jako neznámý druh, od neznámého odesílatele ho zahodí jako dřív.
     */
    const val CONTACT_HELLO = "contact.hello"

    const val PROJECTION_UPSERT = "projection.upsert"
    const val PROJECTION_REMOVE = "projection.remove"
    const val MEMBERSHIP_UPDATE = "membership.update"
    const val PLAN_PROPOSAL = "plan.proposal"
    const val PLAN_REVISION = "plan.revision"
    const val PLAN_DECISION = "plan.decision"
    const val SNAPSHOT_REQUEST = "snapshot.request"
    const val ACK = "ack"

    /**
     * Kontakt -> kontakt: verze drátového formátu a druhy zpráv, kterým aplikace rozumí (I-09, [PeerCapabilities]).
     * Starší verze ji odmítne jako neznámý druh (ACK REJECTED, UNKNOWN_SCHEMA); odesílatel si ji pak vede jako verzi
     * bez výměny schopností a nic dalšího se nemění.
     */
    const val CAPABILITIES = "peer.capabilities"
    const val FAMILY_LINK_REQUEST = "family.link.request"
    const val FAMILY_LINK_RESPONSE = "family.link.response"
    const val ADMIN_HANDOVER_REQUEST = "admin.handover.request"
    const val ADMIN_HANDOVER_ACCEPT = "admin.handover.accept"
    const val FAMILY_LINK_REVOKE = "family.link.revoke"
    const val GUARDIAN_CONSENT_REQUEST = "guardian.consent.request"
    const val GUARDIAN_CONSENT_APPROVED = "guardian.consent.approved"
    const val GUARDIAN_CONSENT_REJECTED = "guardian.consent.rejected"
    const val GUARDIAN_CONSENT_REVOKED = "guardian.consent.revoked"
    const val GUARDIAN_CONSENT_SYNC = "guardian.consent.sync"
    const val GUARDIAN_AGE_RELEASE = "guardian.age.release"

    /** Child -> its guardians: the release was applied, supervision is over (review B-02). */
    const val GUARDIAN_AGE_RELEASED = "guardian.age.released"

    /**
     * Review I-01: the author moves to a new identity; the payload is a rotation record signed by the old and the new
     * key (`IdentityRotationNotice`). A version without this kind refuses it as unknown (ACK REJECTED): the sender
     * then shows that contact as one that has to pair with the new identity in person.
     */
    const val IDENTITY_ROTATE = "identity.rotate"

    /**
     * Review B-05: child -> the guardian being replaced and the other guardians: a new identity will take over this
     * guardian's role after a waiting period, unless one of them objects with [GUARDIAN_SUCCESSION_VETO]. The notice
     * is repeated while the child waits, and the veto period runs from the first ACK ACCEPTED of a guardian's phone.
     * An older version refuses both as unknown kinds (ACK REJECTED): that is no confirmation, the child's phone then
     * waits several times longer and counts the wait again from every sign of life of the replaced phone.
     */
    const val GUARDIAN_SUCCESSION_NOTICE = "guardian.succession.notice"
    const val GUARDIAN_SUCCESSION_VETO = "guardian.succession.veto"

    /**
     * Review B-05: child -> its guardians: the stored date of birth says the child is of age (claim, then release
     * after the objection period); a guardian answers with [GUARDIAN_AGE_MAJORITY_OBJECTION] when the date is wrong.
     * The claim is repeated, and the objection period of a guardian runs from that phone's ACK ACCEPTED. An older
     * guardian version refuses both as unknown kinds: its period never starts, and the supervision ends only by that
     * guardian's ordinary signed release (or after the guardian's app was updated and the period passed).
     */
    const val GUARDIAN_AGE_MAJORITY = "guardian.age.majority"
    const val GUARDIAN_AGE_MAJORITY_OBJECTION = "guardian.age.majority.objection"

    /** Member -> admins of a circle: the invitation waits for a guardian, is accepted, or is declined (review B-08). */
    const val MEMBERSHIP_RESPONSE = "membership.response"

    /**
     * Child -> its guardians: members joined a circle the guardian approved, which needs no new approval (review
     * B-08). Releases up to 0.2.15 do not know it and reject it for good (`UNKNOWN_SCHEMA`).
     */
    const val CIRCLE_MEMBERS_NOTICE = "circle.members.notice"

    /** Kontaktům: do kterých schránek mi mají ukládat zprávy ([ContactMailboxes]). Starší verze druh nezná a odmítne ho. */
    const val CONTACT_MAILBOX = "contact.mailbox"

    /** Kontaktu: domluva na propojovacím serveru jen pro nás dva ([ContactServer]). Starší verze druh nezná. */
    const val CONTACT_SERVER = "contact.server"

    /** Kontaktu: seznámení s jiným kontaktem odesílatele ([Introduction]). Starší verze druh nezná. */
    const val CONTACT_INTRODUCTION = "contact.introduction"

    /** Správce -> členové kruhu: zadání společného cíle ([CircleGoal]), bez naměřených hodnot. Starší verze ho odmítne jako neznámý druh. */
    const val CIRCLE_GOAL = "circle.goal"

    /** Správce -> členové kruhu: o která data kruh žádá ([CircleSharing]). Nic nezapíná. Starší verze druh nezná. */
    const val CIRCLE_SHARING = "circle.sharing"

    /** Majiteli aktivity: pochvala za aktivitu, kterou odesílateli poslal ([ActivityPraise]), bez textu. Starší verze druh nezná. */
    const val ACTIVITY_PRAISE = "activity.praise"

    /**
     * Zprávy nesoucí celý stav objektu: novější verze nahradí starší nedoručenou a nepotvrzená po lhůtě vypršení
     * se vytvoří znovu z aktuálního stavu. Kopie plánu a odpověď na návrh jsou také úplný stav (A-02); návrhy plánu
     * a odvolání se nikdy neslučují.
     */
    val supersedable = setOf(PROJECTION_UPSERT, PLAN_REVISION, PLAN_DECISION)

    /**
     * Řídicí zprávy: nenesou data ke sdílení, ale říkají protistraně, aby něco odebrala nebo přestala používat.
     * Úklid po odebrání kontaktu je nesmí zrušit a mají vlastní dobu platnosti ([ProtocolLimits.controlTtlMs]).
     */
    val control = setOf(PROJECTION_REMOVE, MEMBERSHIP_UPDATE, FAMILY_LINK_REVOKE)

    /**
     * Zprávy, které musí odejít i po odebrání kontaktu. Vedle řídicích zpráv jsou to oznámení, bez kterých by
     * protistrana zrušení vazby odmítla nebo vyložila jinak, než bylo míněno, případně by jí zůstal stav, který už
     * neplatí: propuštění z dohledu (jinak by následné zrušení vazby spustilo u dítěte úklid nezletilého), oznámení
     * bývalému zástupci, že dohled skončil (jinak by zrušení vazby od „nezletilého“ odmítl), a odpověď člena správcům
     * kruhu (jinak by ho v kruhu vedli dál). Na rozdíl od řídicích zpráv nemají vlastní dobu platnosti.
     */
    val keptOnContactRemoval = control + setOf(GUARDIAN_AGE_RELEASE, GUARDIAN_AGE_RELEASED, MEMBERSHIP_RESPONSE)

    /**
     * Review H2-V01: what a circle member that this device never paired with may send, once an admin of a circle
     * both belong to passed on its key ([CircleWire.KEYS_KEY]): data shared to the circle, the circle's own messages
     * and acknowledgements. Family links and guardian consent still need a contact paired in person.
     *
     * A training plan shared with the circle is such data too (review H2-04): its owner sends the copy
     * ([PLAN_REVISION]) and the answers to proposals ([PLAN_DECISION]), a member with the right to propose sends
     * [PLAN_PROPOSAL]. Each handler checks the rest: a copy only of the sender's own plan, a proposal only by the
     * right its recipient gave, an answer only to a proposal this device sent to that owner.
     *
     * The shared goal of the circle ([CIRCLE_GOAL]) and what it asks its members for ([CIRCLE_SHARING]) are the
     * circle's own messages; their handlers take them from an admin only. Praise for an activity ([ACTIVITY_PRAISE])
     * is taken only from somebody this device sent that activity to.
     *
     * Two kinds that say nothing about health come with them, because the circle's traffic does not work without:
     * - [CAPABILITIES] (review I-09): which kinds the member's app understands. Without it a message of a kind the
     *   member does not know would be refused for good instead of waiting for the member's update.
     * - [IDENTITY_ROTATE] (review I-01): the member's signed change of key. It is checked against the key the admin
     *   passed on, like a contact's against the key from the pairing. Without it this device would take the member
     *   under its new key for somebody new and would lose what it shared before.
     */
    val circleScoped = setOf(
        ACK, PROJECTION_UPSERT, PROJECTION_REMOVE, SNAPSHOT_REQUEST, MEMBERSHIP_UPDATE, MEMBERSHIP_RESPONSE,
        ADMIN_HANDOVER_REQUEST, ADMIN_HANDOVER_ACCEPT, PLAN_REVISION, PLAN_PROPOSAL, PLAN_DECISION, CAPABILITIES, IDENTITY_ROTATE,
        CIRCLE_GOAL, CIRCLE_SHARING, ACTIVITY_PRAISE,
    )

    /**
     * What such a member may still send after it left the last shared circle: the clean-up of what it shared, and
     * its change of key, because the clean-up that follows comes from the new key.
     */
    val circleCleanup = setOf(ACK, PROJECTION_REMOVE, IDENTITY_ROTATE)
}

/**
 * Obálka události. Hodiny telefonu nejsou autoritou pro pořadí – rozhoduje [objectVersion].
 * `payload` je řetězec přesně v podobě, z níž se počítá [contentHash].
 */
@Serializable
data class Envelope(
    val v: Int,
    val eventId: String,
    val author: String,
    val recipient: String,
    val kind: String,
    val objectType: String,
    val objectId: String,
    val objectVersion: Long,
    val baseVersion: Long? = null,
    val grantRef: String? = null,
    val membershipVersion: Long? = null,
    val createdAtMs: Long,
    val expiresAtMs: Long? = null,
    val contentHash: String,
)

@Serializable
data class WireMessage(val envelope: Envelope, val payload: String)

@Serializable
data class Ack(val refEventId: String, val status: Status, val reason: String? = null) {
    @Serializable enum class Status { ACCEPTED, DUPLICATE, STALE, REJECTED, NEED_SNAPSHOT }
}

object Wire {
    const val VERSION = 1
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun hashOf(payload: String) = sha256Hex(payload.toByteArray(Charsets.UTF_8))

    fun encode(m: WireMessage): ByteArray = json.encodeToString(m).toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): WireMessage? =
        runCatchingCancellable { json.decodeFromString<WireMessage>(bytes.toString(Charsets.UTF_8)) }.getOrNull()

    fun newEventId(): String = UUID.randomUUID().toString()
}

/** Sestavení odchozí zprávy; hash se počítá z přesného textu payloadu. */
class MessageBuilder(
    private val selfId: String,
    private val newId: () -> String = Wire::newEventId,
) {
    fun build(
        recipient: String,
        kind: String,
        objectType: String,
        objectId: String,
        objectVersion: Long,
        payload: String,
        nowMs: Long,
        baseVersion: Long? = null,
        grantRef: String? = null,
        membershipVersion: Long? = null,
        expiresAtMs: Long? = null,
    ): WireMessage = WireMessage(
        Envelope(
            v = Wire.VERSION, eventId = newId(), author = selfId, recipient = recipient, kind = kind,
            objectType = objectType, objectId = objectId, objectVersion = objectVersion,
            baseVersion = baseVersion, grantRef = grantRef, membershipVersion = membershipVersion,
            createdAtMs = nowMs, expiresAtMs = expiresAtMs, contentHash = Wire.hashOf(payload),
        ),
        payload,
    )
}
