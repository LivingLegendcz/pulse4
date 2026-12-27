package app.pulse4.android.di

import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.android.data.AgeProfileManager
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.Settings
import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfileRecord
import app.pulse4.sharing.AgeState
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Wire
import kotlinx.serialization.Serializable

@Serializable
internal enum class TakeoverPhase { PENDING, DONE, FAILED }

/** The new phone's record of an identity taken over from a backup (settings `identity.takeover`). */
@Serializable
internal data class TakeoverState(
    val schema: Int = 1,
    val identityId: String,
    val backupCreatedAtMs: Long,
    val restoredAtMs: Long,
    val phase: TakeoverPhase = TakeoverPhase.PENDING,
    val takenOverAtMs: Long? = null,
    /** From a [IdentityExport.RECOVERY] backup: the old phone did not stop, so changing the key is advised. */
    val recovered: Boolean = false,
    /** The user saw the advice shown after the takeover. */
    val acknowledged: Boolean = false,
    /**
     * A [recovered] backup is older than what the lost phone did since: sharing ended after it was written is active
     * in it again. Until the user has looked at the restored sharing and confirmed it, no shared data leaves this
     * phone ([IdentityTransfer.sharingHeld]). Records written before this field existed count as confirmed.
     */
    val sharingConfirmed: Boolean = true,
)

/** What a backup carries of the identity (review G-01). */
enum class IdentityExport {
    /** Data only: a phone that restores it is a new identity (the default, as before). */
    NONE,

    /** Moving to a new phone now: this phone stops using the identity the moment the backup is written. */
    MOVE,

    /** Kept for a lost or broken phone: this phone keeps the identity, a restore needs the user to confirm it is gone. */
    RECOVERY,
}

/** How a restore treats the identity a backup carries (review G-01). */
enum class IdentityTakeover {
    /** Data only; the identity part is left alone. */
    NONE,

    /** The backup moved the identity: the old phone stopped using it when the backup was written. */
    MOVED,

    /** The user confirmed that the old phone is gone (lost, broken or reset); needed for a [IdentityExport.RECOVERY] backup. */
    OLD_PHONE_GONE,
}

/** May this phone put its identity into a backup? */
enum class HandoverCheck {
    OK,
    NO_IDENTITY,
    ROTATION_IN_PROGRESS,
    TAKEOVER_PENDING,
    ALREADY_HANDED_OVER,

    /** A prepared backup that moves the identity, on a phone that uses the identity again: it must not leave the phone. */
    IN_USE_AGAIN,
}

/** May this phone take over the identity of a backup? */
enum class TakeoverCheck {
    OK,

    /** The phone already has contacts, sharing, circles, family links or approvals of its own identity. */
    NOT_CLEAN,
    ROTATION_IN_PROGRESS,
    TAKEOVER_PENDING,

    /** This phone handed its own identity over; it is the old phone, not a new one. */
    HANDED_OVER,

    /** The old phone kept using the identity of this backup and the user has not confirmed that it is gone. */
    OLD_PHONE_NOT_CONFIRMED,
}

/** What the backup controller needs from the handover (a fake in tests). */
internal interface IdentityHandoverControl {
    fun handoverCheck(): HandoverCheck

    /** From now on the phone neither sends nor receives with its identity. */
    fun freeze(nowMs: Long)

    /** The identity is used here again (the backup never left the phone, or the user takes it back). */
    fun resume()

    /** The identity is away now: handed over and not taken back. */
    fun handedOver(): Boolean

    /** A backup that moves the identity was saved outside the app: it works elsewhere until the key changes. */
    fun moveSaved(nowMs: Long)
}

/**
 * Review G-01: two live phones must never share one identity. The phone that writes an identity backup stops using the
 * identity at that moment ([freeze]: the transport neither sends nor receives, the bridge stays off the network); the
 * phone that takes it over checks that it is clean, keeps the seed aside and switches at its next start
 * ([completePendingTakeover]), before the bridge ever runs with the moved identity.
 */
internal class IdentityTransfer(
    private val db: AppDatabase,
    private val settings: Settings,
    private val secrets: IdentitySecrets,
    /** Stops the bridge at once; its next start reads [suspended] (off the network while it holds). */
    private val stopTransport: () -> Unit = {},
    /** After [resume]: queued messages go out again. */
    private val afterResume: () -> Unit = {},
) : IdentityHandoverControl {
    fun handedOverAtMs(): Long? = handedOverAtMs(settings::getRaw)

    fun takeover(): TakeoverState? = loadTakeover(settings::getRaw)

    fun suspended(): Boolean = suspended(settings::getRaw)

    override fun handoverCheck(): HandoverCheck = when {
        secrets.seed() == null -> HandoverCheck.NO_IDENTITY
        handedOverAtMs() != null -> HandoverCheck.ALREADY_HANDED_OVER
        takeover()?.phase == TakeoverPhase.PENDING -> HandoverCheck.TAKEOVER_PENDING
        IdentityService.loadRotation(settings::getRaw)?.let { it.phase != OwnRotationPhase.SWITCHED || !it.followUpDone } == true ->
            HandoverCheck.ROTATION_IN_PROGRESS
        else -> HandoverCheck.OK
    }

    override fun freeze(nowMs: Long) {
        settings.put(KEY_HANDED_OVER, nowMs.toString())
        settings.flushPendingWrites()
        runCatchingCancellable { stopTransport() }.onFailure { e -> PLog.w(TAG, e) { "Bridge not stopped at the handover" } }
        PLog.i(TAG) { "Identity handed over; this phone stays off the network with it" }
    }

    override fun resume() {
        if (handedOverAtMs() == null) return
        settings.put(KEY_HANDED_OVER, "")
        settings.flushPendingWrites()
        // The bridge started while the identity was away stays off the network until it starts again.
        runCatchingCancellable { stopTransport() }.onFailure { e -> PLog.w(TAG, e) { "Bridge not restarted after the resume" } }
        runCatchingCancellable { afterResume() }
        PLog.i(TAG) { "Identity used on this phone again" }
    }

    override fun handedOver(): Boolean = handedOverAtMs() != null

    override fun moveSaved(nowMs: Long) {
        settings.put(KEY_MOVE_SAVED, nowMs.toString())
        settings.flushPendingWrites()
    }

    /** The user read the advice about the saved backup. */
    fun acknowledgeMoveBackup() {
        settings.put(KEY_MOVE_SAVED, "")
    }

    /** The user read the advice shown after a takeover. */
    /** The user confirmed the sharing restored from a recovery backup; shared data goes out again. */
    fun confirmRestoredSharing() {
        val state = takeover() ?: return
        settings.put(KEY_TAKEOVER, Wire.json.encodeToString(TakeoverState.serializer(), state.copy(sharingConfirmed = true)))
    }

    fun acknowledgeTakeover() {
        val state = takeover() ?: return
        settings.put(KEY_TAKEOVER, Wire.json.encodeToString(TakeoverState.serializer(), state.copy(acknowledged = true)))
    }

    internal companion object {
        private const val TAG = "IdentityTransfer"
        const val KEY_HANDED_OVER = "identity.handedOverAtMs"
        const val KEY_TAKEOVER = "identity.takeover"

        /** When a backup that moves the identity left this phone (a time, no ids); cleared by a change of the key. */
        const val KEY_MOVE_SAVED = "identity.moveBackupSavedAtMs"

        fun handedOverAtMs(getRaw: (String) -> String?): Long? = getRaw(KEY_HANDED_OVER)?.toLongOrNull()

        /**
         * When a backup that moves the identity was saved, on a phone that uses the identity again: that file lets
         * another phone take the identity over without any question, so the user is told to delete it and to change
         * the key. `null` while the identity is away, after the key changed and once the user dismissed the advice.
         */
        fun moveBackupAtLarge(getRaw: (String) -> String?): Long? =
            getRaw(KEY_MOVE_SAVED)?.toLongOrNull()?.takeIf { handedOverAtMs(getRaw) == null }

        fun loadTakeover(getRaw: (String) -> String?): TakeoverState? =
            getRaw(KEY_TAKEOVER)?.takeIf { it.isNotBlank() }
                ?.let { runCatchingCancellable { Wire.json.decodeFromString(TakeoverState.serializer(), it) }.getOrNull() }

        /** Neither sending nor receiving: the identity was handed over, or a takeover waits for the next start. */
        fun suspended(getRaw: (String) -> String?): Boolean =
            handedOverAtMs(getRaw) != null || loadTakeover(getRaw)?.phase.let { it == TakeoverPhase.PENDING || it == TakeoverPhase.FAILED }

        /**
         * Whom the restored identity shares with, for the confirmation after a recovery: names of the recipients of
         * its active grants (a contact's name, or the start of its address) and of the circles shared with.
         */
        fun restoredSharingNames(self: String?, grants: List<ShareGrant>, groups: Map<String, Group>, contacts: Map<String, String>): List<String> {
            val own = grants.filter { it.active && it.ownerId == self }
            val people = own.flatMap { it.recipients }.filter { it != self }.map { contacts[it]?.takeIf(String::isNotBlank) ?: it.take(SHORT_ADDRESS) }
            val circles = own.mapNotNull { it.groupId }.mapNotNull { groups[it]?.name?.takeIf(String::isNotBlank) }
            return (people + circles).distinct().sorted()
        }
        private const val SHORT_ADDRESS = 8

        /** Sharing restored from a recovery backup still waits for the user's confirmation: shared data stays here. */
        fun sharingHeld(getRaw: (String) -> String?): Boolean =
            loadTakeover(getRaw)?.let { it.recovered && !it.sharingConfirmed } == true

        /**
         * The identity of a takeover that failed at the start (its kept key was lost), when nothing else happened on
         * this phone since: a restore of the same identity may then run again. `null` otherwise.
         */
        fun failedTakeover(getRaw: (String) -> String?): String? {
            val state = loadTakeover(getRaw)?.takeIf { it.phase == TakeoverPhase.FAILED } ?: return null
            val rotating = IdentityService.loadRotation(getRaw)?.let { it.phase != OwnRotationPhase.SWITCHED || !it.followUpDone } == true
            return state.identityId.takeIf { handedOverAtMs(getRaw) == null && !rotating }
        }

        fun takeoverCheck(db: AppDatabase, getRaw: (String) -> String?): TakeoverCheck {
            val dao = db.identity()
            val takeover = loadTakeover(getRaw)
            return when {
                handedOverAtMs(getRaw) != null -> TakeoverCheck.HANDED_OVER
                takeover?.phase == TakeoverPhase.PENDING -> TakeoverCheck.TAKEOVER_PENDING
                IdentityService.loadRotation(getRaw)?.let { it.phase != OwnRotationPhase.SWITCHED || !it.followUpDone } == true ->
                    TakeoverCheck.ROTATION_IN_PROGRESS
                dao.contactCount() + dao.grantCount() + dao.groupCount() + dao.familyLinkCount() + dao.consentCount() > 0 ->
                    TakeoverCheck.NOT_CLEAN
                else -> TakeoverCheck.OK
            }
        }

        /**
         * Inside the restore's transaction: the seed is kept aside before the database commits, so a crash leaves
         * either nothing (an unclaimed seed is dropped at the next start) or both. The identity switches at the next
         * start, before the bridge runs; until then the transport is suspended.
         */
        fun stageTakeover(db: AppDatabase, secrets: IdentitySecrets, bundle: IdentityBundle, seed: ByteArray, nowMs: Long) {
            secrets.putTakeoverSeed(seed)
            val state = TakeoverState(
                identityId = bundle.identityId, backupCreatedAtMs = bundle.createdAtMs, restoredAtMs = nowMs, recovered = !bundle.handedOver,
                sharingConfirmed = bundle.handedOver,
            )
            db.settings().put(SettingRow(KEY_TAKEOVER, Wire.json.encodeToString(TakeoverState.serializer(), state)))
            forgetBirthDateOfSupervisedIdentity(db)
            // Review B-05: a waiting period goes on here from what it reached, with no credit for this phone's clocks.
            FamilyContinuityService.restartCountsAfterTakeover(db)
        }

        /**
         * The birth date never travels (it is not in any backup). One typed on this phone before the takeover was
         * never checked by the guardians of a supervised identity, so it must not end the minority by itself
         * ([FamilyContinuityService.tickMajority]); the guardian's release stays the way out.
         */
        private fun forgetBirthDateOfSupervisedIdentity(db: AppDatabase) {
            val state = db.settings().get(AgeProfileManager.KEY_AGE_V2)
                ?.let { runCatchingCancellable { Wire.json.decodeFromString(AgeProfileRecord.serializer(), it) }.getOrNull() }
                ?.state
            if (state != AgeState.ADULT) db.identity().deleteSetting(KEY_BIRTH_DATE)
        }

        /**
         * Startup, before the bridge reads the identity: a staged takeover is carried out. Messages the phone queued
         * under its own fresh identity between the restore and the restart are cancelled; the moved identity's own
         * queue goes out from here.
         */
        /**
         * A backup kept for a lost phone is older than what that phone sent and received since. The next share run
         * treats every contact as paired anew: it compares again all that this identity shares with them and asks
         * each of them to send again what they share with it (`snapshot.request`), so that data delivered to the lost
         * phone after the backup reaches this one too.
         */
        private fun resyncWithContacts(settings: Settings) {
            val key = SharePlanner.STATE_KEY
            val planner = settings.getRaw(key)?.takeIf { it.isNotBlank() }
                ?.let { runCatchingCancellable { Wire.json.decodeFromString(SharePlannerState.serializer(), it) }.getOrNull() }
            val reset = (planner ?: SharePlannerState()).copy(fingerprint = "", contacts = emptyMap())
            settings.put(key, Wire.json.encodeToString(SharePlannerState.serializer(), reset))
        }

        fun completePendingTakeover(db: AppDatabase, settings: Settings, secrets: IdentitySecrets, nowMs: Long): Boolean {
            val state = loadTakeover(settings::getRaw)?.takeIf { it.phase == TakeoverPhase.PENDING }
            val seed = secrets.takeoverSeed()
            if (state == null || seed == null || IdentityKeys.of(seed).id != state.identityId) {
                if (state != null) {
                    PLog.e(TAG) { "Identity takeover cannot finish: the kept key is missing or does not match" }
                    settings.put(KEY_TAKEOVER, Wire.json.encodeToString(TakeoverState.serializer(), state.copy(phase = TakeoverPhase.FAILED)))
                } else if (seed != null) {
                    // A seed kept aside by a restore that never committed.
                    secrets.deleteTakeoverSeed()
                }
                return false
            }
            if (secrets.seed()?.let { IdentityKeys.of(it).id } != state.identityId) secrets.replaceIdentity(seed)
            db.runInTransaction {
                for (row in db.outbox().openRows()) {
                    val author = Wire.decode(row.wire)?.envelope?.author
                    if (author != state.identityId) db.outbox().update(row.copy(state = DeliveryState.CANCELLED.name))
                }
                if (state.recovered) resyncWithContacts(settings)
                settings.put(
                    KEY_TAKEOVER,
                    Wire.json.encodeToString(TakeoverState.serializer(), state.copy(phase = TakeoverPhase.DONE, takenOverAtMs = nowMs)),
                )
            }
            secrets.deleteTakeoverSeed()
            PLog.i(TAG) { "Identity taken over from a backup" }
            return true
        }

    }
}
