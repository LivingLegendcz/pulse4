package app.pulse4.android.di

import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds

/**
 * Inbound handlers of the guardian-consent protocol plus the (generalized, either direction) family-link request /
 * response handlers and the age-aware membership handler. They run inside the receive transaction (all state
 * transitions and the grant upsert of one message commit together) and never touch the network. The receiving
 * identity is always `env.recipient` (the Receiver has already checked it equals the local id).
 */
internal fun buildGuardianConsentHandlers(shareService: ShareService): Map<String, KindHandler> {
    val c = shareService.consent
    return mapOf(
        Kinds.GUARDIAN_CONSENT_REQUEST to KindHandler { env, payload, _, nowMs ->
            c.onIncomingRequest(env.recipient, env.author, payload, nowMs)
        },
        Kinds.GUARDIAN_CONSENT_APPROVED to KindHandler { env, payload, _, nowMs ->
            c.onDecision(env.recipient, env.author, payload, ConsentVerdict.APPROVED, nowMs)
        },
        Kinds.GUARDIAN_CONSENT_REJECTED to KindHandler { env, payload, _, nowMs ->
            c.onDecision(env.recipient, env.author, payload, ConsentVerdict.REJECTED, nowMs)
        },
        Kinds.GUARDIAN_CONSENT_REVOKED to KindHandler { env, payload, _, nowMs ->
            c.onRevocation(env.recipient, env.author, payload, nowMs)
        },
        Kinds.GUARDIAN_CONSENT_SYNC to KindHandler { env, payload, _, nowMs ->
            c.onConsentSync(env.recipient, env.author, payload, nowMs)
        },
        Kinds.GUARDIAN_AGE_RELEASE to KindHandler { env, payload, _, nowMs ->
            c.onAgeRelease(env.recipient, env.author, payload, nowMs)
        },
        // Review B-02: the released child tells its former guardians; their supervision ends on their phones too.
        // The time is the receiver's, as for every other kind: the notice is judged by the moment it arrived.
        Kinds.GUARDIAN_AGE_RELEASED to KindHandler { env, payload, _, nowMs ->
            c.ageRelease.onReleasedNotice(env.recipient, env.author, payload, nowMs)
        },
        Kinds.FAMILY_LINK_REQUEST to KindHandler { env, payload, _, nowMs ->
            c.onFamilyLinkRequest(env.recipient, env.author, payload, nowMs)
        },
        Kinds.FAMILY_LINK_RESPONSE to KindHandler { env, payload, _, nowMs ->
            c.onFamilyLinkResponse(env.recipient, env.author, payload, nowMs)
        },
        Kinds.FAMILY_LINK_REVOKE to KindHandler { env, payload, _, nowMs ->
            c.onFamilyLinkRevoke(env.recipient, env.author, payload, nowMs)
        },
        // The base handler checks authority and merges concurrent changes; [CircleConsentGate] then decides what is
        // stored. On a non-ADULT device a copy the guardian's approval does not cover is parked, and only the part
        // of it that narrows the circle is applied at once (review B-01).
        // Sixth audit (2): the first copy of a circle is taken only from somebody its signed history proves an admin;
        // a copy nothing can verify waits for the user ([CircleInvitations]) or, on a minor's phone, the guardian.
        Kinds.MEMBERSHIP_UPDATE to KindHandler { env, payload, store, nowMs ->
            val capture = c.circles.capture(store, env.objectId, env.author, env.recipient, payload)
            val result = BuiltInHandlers.membershipUpdate.handle(env, payload, capture, nowMs)
            val g = capture.group
            if (result == HandlerResult.Applied && g != null) {
                c.circles.accept(env.recipient, env.author, g, capture.peerCopy, store, nowMs, payload, capture)
            }
            // Review H2-V01: the member keys an admin passes on, also with a copy this device already has.
            if (result == HandlerResult.Applied || result == HandlerResult.Stale) {
                shareService.circleKeys.importFrom(env.recipient, env.author, store.group(env.objectId), payload, nowMs)
                // Sixth audit (2): what the sender's signed history adds is kept; a proven circle ends the invitations to it.
                c.circles.afterUpdate(env.recipient, env.objectId, env.author, payload, capture)
            }
            // Review B-13: a claim this member's phone just stored is passed on to the admins.
            if (result == HandlerResult.Applied) {
                shareService.succession.passOn(env.recipient, capture.before, store.group(env.objectId), env.author, nowMs)
            }
            result
        },
        // Review B-08: a member answers an invitation (waits for its guardian, joined, declined).
        Kinds.MEMBERSHIP_RESPONSE to KindHandler { env, payload, store, nowMs ->
            c.circles.onResponse(env.recipient, env.author, payload, store, nowMs)
        },
        // Review B-08: a child says who joined a circle its guardian approved.
        Kinds.CIRCLE_MEMBERS_NOTICE to KindHandler { env, payload, _, nowMs ->
            shareService.guardianNotices.onNotice(env.recipient, env.author, payload, nowMs)
        },
    )
}
