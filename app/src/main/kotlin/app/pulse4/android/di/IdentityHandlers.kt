package app.pulse4.android.di

import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds

/**
 * Review I-01 / B-05: handlers of the identity and family-continuity kinds. The services are resolved per message, so
 * that building the transport does not create them (they need the bridge, which needs the finished startup).
 */
internal fun buildIdentityHandlers(
    identity: () -> IdentityService,
    family: () -> FamilyContinuityService,
): Map<String, KindHandler> = mapOf(
    Kinds.IDENTITY_ROTATE to KindHandler { env, payload, _, nowMs -> identity().onRotationNotice(env.recipient, env.author, payload, nowMs) },
    Kinds.GUARDIAN_SUCCESSION_NOTICE to KindHandler { env, payload, _, nowMs ->
        family().onSuccessionNotice(env.recipient, env.author, payload, nowMs)
    },
    Kinds.GUARDIAN_SUCCESSION_VETO to KindHandler { env, payload, _, nowMs -> family().onSuccessionVeto(env.recipient, env.author, payload, nowMs) },
    Kinds.GUARDIAN_AGE_MAJORITY to KindHandler { env, payload, _, nowMs -> family().onMajority(env.recipient, env.author, payload, nowMs) },
    Kinds.GUARDIAN_AGE_MAJORITY_OBJECTION to KindHandler { env, payload, _, _ -> family().onMajorityObjection(env.recipient, env.author, payload) },
)
