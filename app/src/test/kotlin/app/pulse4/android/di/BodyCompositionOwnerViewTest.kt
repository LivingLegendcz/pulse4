package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Weighings
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive

/**
 * Jeden vlastníkův pohled na váhu a složení těla pro všechny obrazovky i pro sdílení: co vlastníkův trend
 * skrývá (vážení člena rodiny, jiný profil Withings), nesmí se objevit v referenčních hodnotách, v historii
 * jako započítané ani u příjemce sdílení.
 */
class BodyCompositionOwnerViewTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private fun newEnv() = WithingsTestEnv().also { envs += it }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    private fun row(
        id: String,
        type: MetricType,
        value: Double,
        day: LocalDate,
        hour: Int,
        minute: Int,
        zone: ZoneId,
        account: String = WithingsTestEnv.OWNER_UID.toString(),
    ) = MetricObservation(
        id = id, provider = Provider.WITHINGS_API, accountId = account, externalId = id, type = type,
        startUtcMs = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli(), endUtcMs = null,
        value = value, zoneId = zone.id, localDate = day.toString(), quality = Quality.OK,
    ).toRow()

    @Test
    fun `metric detail and Metrics take the reference weight from the owner's visible weighing`() {
        val env = newEnv()
        env.saveSession()
        val zone = ZoneId.of(env.sl.settings.zoneId)
        val day = LocalDate.now(zone).minusDays(1)
        env.db.observations().upsert(
            listOf(
                row("w-mine", MetricType.WEIGHT, 80.0, day, 7, 0, zone),
                row("f-mine", MetricType.BODY_FAT, 20.0, day, 7, 0, zone),
                // Dítě stouplo na sdílenou váhu později téhož dne; trend vážení skrývá (mimo 45–130 kg).
                row("w-child", MetricType.WEIGHT, 31.0, day, 18, 0, zone),
            ),
        )

        val reference = env.withings.bodyReference(30)

        assertEquals(80.0, reference.refWeightKg, "fat in kg is computed from the owner's weight, not the hidden 31 kg")
        assertEquals(80.0, reference.weightsByDate[day.toString()])
        assertEquals(20.0, reference.latestFatPct)
        assertEquals(listOf(80.0), env.withings.trend(MetricType.WEIGHT, 30).map { it.value }, "same rows as the trend")
    }

    @Test
    fun `reference values fall back to an older valid weighing, never to a raw row`() {
        val env = newEnv()
        env.saveSession()
        val zone = ZoneId.of(env.sl.settings.zoneId)
        val today = LocalDate.now(zone)
        env.db.observations().upsert(
            listOf(
                row("w-old", MetricType.WEIGHT, 79.0, today.minusDays(40), 7, 0, zone),
                row("w-child", MetricType.WEIGHT, 31.0, today.minusDays(1), 18, 0, zone),
            ),
        )

        assertEquals(79.0, env.withings.bodyReference(7).refWeightKg)
        assertEquals(79.0, env.withings.latestEffective(MetricType.WEIGHT)?.value)
    }

    @Test
    fun `history marks a held-back weighing as not counted and leaves out another profile's rows`() {
        val env = newEnv()
        env.saveSession()
        val zone = ZoneId.of(env.sl.settings.zoneId)
        val day = LocalDate.now(zone).minusDays(1)
        env.db.observations().upsert(
            listOf(
                row("w-mine", MetricType.WEIGHT, 80.0, day, 7, 0, zone),
                row("w-child", MetricType.WEIGHT, 31.0, day, 18, 0, zone),
                row("w-other-profile", MetricType.WEIGHT, 70.0, day, 19, 0, zone, account = "9009"),
            ),
        )
        val page = env.db.observations().pagedForType(MetricType.WEIGHT.name, limit = 8, offset = 0).map { it.toDomain() }

        val statuses = env.withings.weighingStatuses(page)

        assertEquals(Weighings.Status.SHOWN, statuses["w-mine"])
        assertEquals(Weighings.Status.PENDING, statuses["w-child"])
        assertNull(statuses["w-other-profile"], "rows of another Withings profile are not listed at all")
    }

    @Test
    fun `weighing hidden from the owner's trend is not shared as the owner's weight`() {
        val parent = "pp00pp00pp00pp00pp00pp00pp00pp00"
        val env = newEnv()
        env.saveSession()
        env.sl.settings.ageProfileManager.declare(AgeState.ADULT, 1L)
        val zone = ZoneId.of(env.sl.settings.zoneId)
        val day = LocalDate.now(zone).minusDays(1)
        env.db.observations().upsert(
            listOf(
                row("w-parent", MetricType.WEIGHT, 82.4, day, 7, 0, zone),
                // Dítě stouplo na váhu po rodiči a Withings vážení zařadil rodiči jako běžnou skupinu (attrib 0).
                row("w-child-on-parents-scale", MetricType.WEIGHT, 28.0, day, 7, 5, zone),
                row("f-child-on-parents-scale", MetricType.BODY_FAT, 17.0, day, 7, 5, zone),
            ),
        )
        val ownerView = env.withings.trend(MetricType.WEIGHT).filter { it.localDate == day.toString() }.map { it.value }
        assertEquals(listOf(82.4), ownerView, "precondition: the owner's trend hides the 28 kg weighing")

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
        )
        env.db.contacts().upsert(ContactRow("coach", "Coach", "pub", "fp", verifiedAtMs = 1_000L))
        val now = System.currentTimeMillis()
        share.saveGrantWithPolicy(
            ShareGrant(
                id = "g1", ownerId = parent, recipients = setOf("coach"), fields = setOf(Field.WEIGHT, Field.BODY_FAT),
                scope = TimeScope.continuousFrom(day.minusDays(1)), createdAtMs = now,
            ),
        ).getOrThrow()
        assertTrue(share.planAndEnqueue(now) > 0, "precondition: the day is planned for the coach")

        val sent = env.db.outbox().all()
            .filter { it.kind == Kinds.PROJECTION_UPSERT && it.recipient == "coach" }
            .map { Wire.json.decodeFromString(SharedProjection.serializer(), Wire.decode(it.wire)!!.payload) }
            .single { it.date == day.toString() }

        assertEquals(ownerView.single(), sent.fields.getValue(Field.WEIGHT).jsonPrimitive.double, 0.001)
        assertNull(sent.fields[Field.BODY_FAT], "body fat of the hidden weighing is not shared either")
    }

    @Test
    fun `share boundary keeps every source of a visible weighing for the grant's source filter`() {
        val env = newEnv()
        env.saveSession()
        val zone = ZoneId.of(env.sl.settings.zoneId)
        val day = LocalDate.now(zone).minusDays(1)
        val withingsRow = row("w-withings", MetricType.WEIGHT, 80.0, day, 7, 0, zone)
        val garminRow = MetricObservation(
            id = "w-garmin", provider = Provider.GARMIN_PERSONAL, accountId = "g", externalId = "w-garmin",
            type = MetricType.WEIGHT, startUtcMs = withingsRow.startUtcMs + 60_000L, value = 80.1, zoneId = zone.id,
            localDate = day.toString(),
        ).toRow()
        env.db.observations().upsert(listOf(withingsRow, garminRow))
        val raw = env.db.observations().forRange(day.toString(), day.toString()).map { it.toDomain() }

        val shared = env.sl.bodyComposition.forSharing(raw, day.toString(), day.toString())

        assertEquals(setOf("w-withings", "w-garmin"), shared.map { it.id }.toSet())
    }

    @Test
    fun `default source preference is the same for the owner's trend and for sharing`() {
        val env = newEnv()

        assertEquals(Weighings.DEFAULT_PREFERENCE.map { it.name }, env.sl.settings.weightPreference)
    }
}
