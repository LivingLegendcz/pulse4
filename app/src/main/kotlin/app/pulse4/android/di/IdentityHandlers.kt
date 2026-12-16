package app.pulse4.android.di

import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds

/**
 * Review I-01 / B-05: handlers of the identity kinds. The services are resolved per message, so that building the
 * transport does not create them (they need the bridge, which needs the finished startup).
 */
internal fun buildIdentityHandlers(identity: () -> IdentityService): Map<String, KindHandler> = mapOf(
    Kinds.IDENTITY_ROTATE to KindHandler { env, payload, _, nowMs -> identity().onRotationNotice(env.recipient, env.author, payload, nowMs) },
)
