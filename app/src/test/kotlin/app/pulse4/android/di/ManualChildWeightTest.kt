package app.pulse4.android.di

import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Weighings
import app.pulse4.sync.Wire
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.OutboxManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Váha dítěte, kterou rodič ručně zapíše v Nastavení, je ruční údaj, ne měření Withings: odchází jako
 * [Provider.MANUAL] s původem „ručně od rodiče“ a dítě ji uloží jako vlastní zdroj od rodiče.
 */
class ManualChildWeightTest {
    private val parent = "bb00bb00bb00bb00bb00bb00bb00bb00"
    private val child = "ca11ca11ca11ca11ca11ca11ca11ca11"
    private val envs = mutableListOf<WithingsTestEnv>()

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    @Test
    fun aTypedChildWeightIsAManualEntryNotWithingsData() {
        val obs = WithingsService.manualChildWeight(31.4, nowMs = 1_000L, zoneId = "Europe/Prague", localDate = "2026-12-16")

        assertEquals(Provider.MANUAL, obs.provider)
        assertEquals(Weighings.MANUAL_ACCOUNT, obs.accountId)
        assertNull(obs.externalId)
        assertTrue("withings" !in obs.id, obs.id)
    }

    @Test
    fun theWireMessageCarriesTheManualSourceAndTheChildStoresItAsTheParentsEntry() {
        val env = WithingsTestEnv(selfId = child).also { envs += it }
        env.sl.settings.acceptWeightFromParent = true
        env.insertVerifiedLink(parent, child)
        val now = System.currentTimeMillis()
        val typed = WithingsService.manualChildWeight(31.4, now - 60_000L, env.sl.settings.zoneId, "2026-12-16")

        val parentOutbox = OutboxManager(RoomOutboxStore(env.newDb()))
        val queued = WithingsService.forwardChildObservations(
            observations = listOf(typed), childRecipient = child, selfId = parent, outbox = parentOutbox,
            lastSent = { _, _ -> null }, recordSent = { _, _, _, _ -> }, nowMs = now,
        )
        assertEquals(1, queued)
        val msg = assertNotNull(Wire.decode(parentOutbox.due(now).single().wire))
        val sent = Wire.json.decodeFromString(MetricObservation.serializer(), msg.payload)
        assertEquals(Provider.MANUAL, sent.provider)
        assertEquals(WithingsService.MANUAL_FAMILY_ORIGIN_PREFIX + parent, sent.origin)

        val handlers = buildFamilyAndWeightHandlers(RoomPulseDataAccess(env.db), RealShareSettingsAccess(env.sl.settings))
        val result = handlers.getValue(WithingsService.FAMILY_WEIGHT_PUSH_KIND)
            .handle(msg.envelope, msg.payload, app.pulse4.android.data.RoomReceiverStore(env.db), now)
        assertEquals(HandlerResult.Applied, result)
        val stored = assertNotNull(env.db.observations().latest(MetricType.WEIGHT.name))
        assertEquals(31.4, stored.value)
        assertEquals(Provider.MANUAL.name, stored.provider)
        assertTrue(stored.accountId.startsWith(Weighings.FAMILY_ACCOUNT_PREFIX), stored.accountId)
    }

    @Test
    fun weighingsFromTheParentsWithingsKeepTheirWithingsOrigin() {
        assertEquals("withings-family:$parent", WithingsService.familyOrigin(Provider.WITHINGS_API, parent))
        assertEquals("manual-family:$parent", WithingsService.familyOrigin(Provider.MANUAL, parent))
    }
}
