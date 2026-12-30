package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.runBlocking

/**
 * Vlastníkův pohled na váhu (e-withings) nad plánovačem sdílení, který přepočítává jen změněné dny (a-sync).
 *
 * Plánovač se o změně dozví z evidence změn měření. Změna nastavení, která mění, co vlastník počítá za své
 * (ochranný váhový filtr, skrytá aplikace Health Connect), ale žádné měření nepřepíše. Bez otisku vlastníkova
 * pohledu v plánovači by příjemci zůstala váha, kterou už vlastník ve svých grafech nevidí.
 */
class OwnerViewSharePlanTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private val parent = "pp00pp00pp00pp00pp00pp00pp00pp00"

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    private class Phone(val env: WithingsTestEnv, val share: ShareService, val outbox: OutboxManager, val day: LocalDate, val zone: ZoneId) {
        fun rowsToCoach(): List<OutboxRow> = env.db.outbox().all().filter { it.recipient == COACH && it.objectId == day.toString() }

        fun sharedWeights(): List<Double?> = rowsToCoach()
            .filter { it.kind == Kinds.PROJECTION_UPSERT }
            .sortedBy { it.objectVersion }
            .map { Wire.json.decodeFromString(SharedProjection.serializer(), Wire.decode(it.wire)!!.payload) }
            .map { it.fields[Field.WEIGHT]?.jsonPrimitive?.double }

        /** Vše otevřené pro příjemce je předáno a jeho aplikace to potvrdila. */
        fun ackAll(nowMs: Long) {
            for (row in env.db.outbox().openRows().filter { it.recipient == COACH }) {
                outbox.onTransportResult(row.eventId, TransportResult.Handed, nowMs)
                outbox.onAck(COACH, Ack(row.eventId, Ack.Status.ACCEPTED, null), nowMs)
            }
        }
    }

    /** Telefon vlastníka s připojeným Withings, kontaktem a grantem na váhu; plánuje přes produkční vlastníkův pohled. */
    private fun phone(): Phone {
        val env = WithingsTestEnv().also { envs += it }
        env.saveSession()
        env.sl.settings.ageProfileManager.declare(AgeState.ADULT, 1L)
        val zone = ZoneId.of(env.sl.settings.zoneId)
        val day = LocalDate.now(zone).minusDays(1)
        val outbox = OutboxManager(RoomOutboxStore(env.db))
        val ledger = RoomSentLedger(env.db)
        val share = ShareService(
            data = RoomPulseDataAccess(env.db),
            settings = RealShareSettingsAccess(env.sl.settings),
            outbox = outbox,
            sentLedger = ledger,
            recordSent = { r, k, v, h -> ledger.record(r, k, v, h) },
            selfIdProvider = { parent },
            ownerBodyView = env.sl.bodyComposition::forSharing,
            ownerBodyViewVersion = env.sl.bodyComposition::sharingViewSignature,
        )
        env.db.contacts().upsert(ContactRow(COACH, "Coach", "pub", "fp", verifiedAtMs = 1_000L))
        share.saveGrantWithPolicy(
            ShareGrant(
                id = "g1", ownerId = parent, recipients = setOf(COACH), fields = setOf(Field.WEIGHT),
                scope = TimeScope.continuousFrom(day.minusDays(1)), createdAtMs = 1L,
            ),
        ).getOrThrow()
        return Phone(env, share, outbox, day, zone)
    }

    private fun Phone.weight(
        id: String,
        kg: Double,
        hour: Int,
        minute: Int,
        provider: Provider = Provider.WITHINGS_API,
        account: String = WithingsTestEnv.OWNER_UID.toString(),
        origin: String? = null,
    ) = MetricObservation(
        id = id, provider = provider, accountId = account, externalId = id, type = MetricType.WEIGHT,
        startUtcMs = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli(), endUtcMs = null,
        value = kg, zoneId = zone.id, localDate = day.toString(), quality = Quality.OK, origin = origin,
    ).toRow()

    @Test
    fun `narrowing the weight filter removes a weighing the recipient already has`() {
        val p = phone()
        p.env.db.observations().upsert(listOf(p.weight("w-parent", 82.4, 7, 0)))
        val now = System.currentTimeMillis()
        assertEquals(1, p.share.planAndEnqueue(now))
        assertEquals(listOf<Double?>(82.4), p.sharedWeights())
        p.ackAll(now)
        assertEquals(0, p.share.planAndEnqueue(now + 30_000), "precondition: nothing changed, nothing is planned")

        // Vlastník zúží ochranný filtr: vážení 82,4 kg teď čeká na jeho rozhodnutí a z grafů zmizí.
        p.env.sl.settings.weightFilterMaxKg = 80.0
        assertTrue(p.env.withings.trend(MetricType.WEIGHT).none { it.localDate == p.day.toString() }, "precondition: the owner no longer sees it")

        assertEquals(1, p.share.planAndEnqueue(now + 60_000), "a changed owner view is planned although no measurement was written")
        assertEquals(1, p.rowsToCoach().count { it.kind == Kinds.PROJECTION_REMOVE }, "the coach is asked to remove the day")
    }

    @Test
    fun `hiding a Health Connect app removes its weighing at the recipient`() {
        val p = phone()
        val scaleApp = "com.example.scale"
        p.env.db.observations().upsert(
            listOf(p.weight("hc-1", 77.0, 7, 0, provider = Provider.HEALTH_CONNECT, account = "healthconnect", origin = scaleApp)),
        )
        val now = System.currentTimeMillis()
        assertEquals(1, p.share.planAndEnqueue(now))
        assertEquals(listOf<Double?>(77.0), p.sharedWeights())
        p.ackAll(now)

        runBlocking { p.env.sl.healthConnect.setOriginCounted(scaleApp, counted = false) }

        assertEquals(1, p.share.planAndEnqueue(now + 60_000))
        assertEquals(1, p.rowsToCoach().count { it.kind == Kinds.PROJECTION_REMOVE })

        // Vratné: po opětovném započítání se váha pošle znovu.
        p.ackAll(now + 60_000)
        runBlocking { p.env.sl.healthConnect.setOriginCounted(scaleApp, counted = true) }
        assertEquals(1, p.share.planAndEnqueue(now + 120_000))
        assertEquals(77.0, p.sharedWeights().last())
    }

    @Test
    fun `a later weighing of someone else on a shared day stays out in the incremental run`() {
        val p = phone()
        p.env.db.observations().upsert(listOf(p.weight("w-parent", 82.4, 7, 0)))
        val now = System.currentTimeMillis()
        assertEquals(1, p.share.planAndEnqueue(now))
        p.ackAll(now)

        // Další synchronizace přinese vážení dítěte na váze rodiče (mimo ochranný filtr); změní se jen tento den.
        p.env.db.observations().upsert(listOf(p.weight("w-child-on-parents-scale", 28.0, 7, 5)))

        assertEquals(0, p.share.planAndEnqueue(now + 60_000), "the day still has the content the coach already holds")
        assertEquals(listOf<Double?>(82.4), p.sharedWeights())
        assertTrue(p.rowsToCoach().none { it.kind == Kinds.PROJECTION_REMOVE })
    }

    private companion object {
        const val COACH = "coach"
    }
}
