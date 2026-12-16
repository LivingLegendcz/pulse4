package app.pulse4.android.di

import app.pulse4.android.data.AreaStateRow
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Weighings
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.SentRecord
import app.pulse4.android.data.RoomOutboxStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Weight and body composition a parent forwards to the child's phone: versioned at the receiver, retractable,
 * respecting the child's own "not mine" decision, and stored apart from the child's own Withings connection.
 */
class FamilyWeightPushTest {
    private val parent = "bb00bb00bb00bb00bb00bb00bb00bb00"
    private val child = "ca11ca11ca11ca11ca11ca11ca11ca11"
    private val envs = mutableListOf<WithingsTestEnv>()

    private fun childPhone() = WithingsTestEnv(selfId = child).also {
        envs += it
        it.sl.settings.acceptWeightFromParent = true
        it.insertVerifiedLink(parent, child)
    }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    private fun WithingsTestEnv.liveWeight() = db.observations().latest(MetricType.WEIGHT.name)

    @Test
    fun `an older version delivered late does not replace the newer one`() {
        val env = childPhone()
        val now = System.currentTimeMillis()
        val at = now - 7_200_000L

        // Version 2 (corrected at the source) arrives directly, version 1 is fetched from the node afterwards.
        assertEquals(HandlerResult.Applied, env.deliverPush(parent, child, env.childObservation(40.7, at), now, version = 2L))
        assertEquals(HandlerResult.Stale, env.deliverPush(parent, child, env.childObservation(41.2, at), now + 1_000L, version = 1L))

        assertEquals(40.7, env.liveWeight()?.value)
    }

    @Test
    fun `a weighing the child marked as not theirs is not restored by a later push`() {
        val env = childPhone()
        val now = System.currentTimeMillis()
        val at = now - 7_200_000L
        env.deliverPush(parent, child, env.childObservation(30.4, at), now)
        env.deliverPush(parent, child, env.childObservation(18.0, at, type = MetricType.BODY_FAT, measType = 6), now)
        val stored = assertNotNull(env.liveWeight())

        env.withings.markWrong(stored.id, now)
        assertNull(env.liveWeight())

        // The parent's copy changed, or the child's "accept weight from parent" switch asked for a snapshot.
        assertEquals(HandlerResult.Applied, env.deliverPush(parent, child, env.childObservation(30.5, at), now + 5_000L, version = 2L))
        assertEquals(
            HandlerResult.Applied,
            env.deliverPush(parent, child, env.childObservation(18.5, at, type = MetricType.BODY_FAT, measType = 6), now + 5_000L, version = 2L),
        )

        assertNull(env.liveWeight(), "the weighing the child excluded is live again")
        assertNull(env.db.observations().latest(MetricType.BODY_FAT.name), "its body fat came back")
    }

    @Test
    fun `a measurement deleted at the parent's source is retracted at the child`() {
        val env = childPhone()
        val now = System.currentTimeMillis()
        val obs = env.childObservation(30.4, now - 7_200_000L, grpId = 77)
        env.deliverPush(parent, child, obs, now)
        assertNotNull(env.liveWeight())

        assertEquals(HandlerResult.Applied, env.deliverRetraction(parent, child, obs.id, grpId = 77, sentVersion = 1L, nowMs = now + 1_000L))
        assertNull(env.liveWeight(), "the child keeps a measurement that no longer exists at the source")

        // The first version fetched late from the node must not bring it back ...
        assertEquals(HandlerResult.Stale, env.deliverPush(parent, child, obs, now + 2_000L, version = 1L))
        assertNull(env.liveWeight())
        // ... but the same measurement restored at the source (a newer version) is accepted again.
        assertEquals(HandlerResult.Applied, env.deliverPush(parent, child, obs, now + 3_000L, version = 3L))
        assertEquals(30.4, env.liveWeight()?.value)
    }

    @Test
    fun `only measurements that were forwarded and whose group was deleted are retracted and only once`() {
        val env = childPhone()
        val outbox = OutboxManager(RoomOutboxStore(env.newDb()))
        val recorded = mutableListOf<Pair<String, String>>()
        val sent = listOf(
            "own_weight/WITHINGS_API|2002|id:77:1" to SentRecord(2L, "h1"),
            "own_weight/WITHINGS_API|2002|id:77:6" to SentRecord(1L, "h2"),
            "own_weight/WITHINGS_API|2002|id:78:1" to SentRecord(1L, "h3"),
            "own_weight/WITHINGS_API|2002|id:79:1" to SentRecord(4L, WithingsService.RETRACTED_HASH),
            "own_weight/withings-child-123" to SentRecord(1L, "h4"),
        )

        val queued = WithingsService.retractChildObservations(
            deletedGroupIds = setOf(77L, 79L), sent = sent, childRecipient = child, selfId = parent, outbox = outbox,
            recordSent = { _, k, v, h -> recorded += "$k@$v" to h }, nowMs = 1_000L,
        )

        assertEquals(2, queued)
        assertEquals(
            listOf("own_weight/WITHINGS_API|2002|id:77:1@3", "own_weight/WITHINGS_API|2002|id:77:6@2"),
            recorded.map { it.first },
        )
        assertTrue(recorded.all { it.second == WithingsService.RETRACTED_HASH })
    }

    @Test
    fun `a pushed weight is its own source and leaves the receiver's Withings sync state alone`() {
        val env = childPhone()
        val now = System.currentTimeMillis()
        // The receiver's own Withings import is failing and backing off.
        env.db.areaStates().put(AreaStateRow("withings.WEIGHT", 5_000L, 5_000L, now - 60_000L, "Unauthorized", now + 3_600_000L))

        assertEquals(HandlerResult.Applied, env.deliverPush(parent, child, env.childObservation(30.4, now - 7_200_000L), now))

        val after = env.db.areaStates().get("withings.WEIGHT")
        assertEquals("Unauthorized", after?.lastError, "a pushed weight is not a successful Withings import (row=$after)")
        assertEquals(now + 3_600_000L, after?.retryNotBeforeMs)
        assertEquals(now, env.db.areaStates().get("family.WEIGHT")?.lastSuccessMs)
        val stored = assertNotNull(env.liveWeight())
        assertEquals(Provider.MANUAL.name, stored.provider)
        assertTrue(stored.accountId.startsWith(Weighings.FAMILY_ACCOUNT_PREFIX), "account=${stored.accountId}")
        assertEquals(listOf(30.4), env.withings.trend(MetricType.WEIGHT).map { it.value }, "it is the child's own weight")
    }
}
