package app.pulse4.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Jedno vážení je jednotka pro nejednoznačnost, „Moje“, „Cizí“ i ochranný filtr – ve všech pohledech stejně. */
class WeighingsTest {
    private val uid = "1001"
    private val t0 = 1_730_000_000_000L
    private val hour = 3_600_000L
    private val pref = listOf(Provider.WITHINGS_API, Provider.MANUAL, Provider.GARMIN_PERSONAL, Provider.HEALTH_CONNECT)

    private fun withings(
        grp: Long,
        measType: Int,
        type: MetricType,
        value: Double,
        atMs: Long,
        quality: Quality = Quality.OK,
        account: String = uid,
        deleted: Boolean = false,
    ) = MetricObservation(
        id = ImportKey.of(Provider.WITHINGS_API, account, "$grp:$measType", emptyList()),
        provider = Provider.WITHINGS_API, accountId = account, externalId = "$grp:$measType", type = type,
        startUtcMs = atMs, value = value, zoneId = "Europe/Prague", localDate = "2024-10-27",
        quality = quality, deleted = deleted,
    )

    private fun other(
        id: String,
        provider: Provider,
        account: String,
        type: MetricType,
        value: Double,
        atMs: Long,
        quality: Quality = Quality.OK,
        deleted: Boolean = false,
    ) = MetricObservation(
        id = id, provider = provider, accountId = account, externalId = id, type = type, startUtcMs = atMs,
        value = value, zoneId = "Europe/Prague", localDate = "2024-10-27", quality = quality, deleted = deleted,
    )

    private fun view(
        range: ClosedFloatingPointRange<Double>? = 45.0..130.0,
        confirmed: Set<String> = emptySet(),
        rejected: Set<String> = emptySet(),
        account: String? = uid,
    ) = Weighings.View(
        activeWithingsAccount = account, weightRangeKg = range, preference = pref,
        confirmed = confirmed, rejected = rejected,
    )

    /** Moje ranní vážení (skupina 1) a nejednoznačné vážení někoho jiného o hodinu později (skupina 2). */
    private fun mineAndAmbiguous(): List<MetricObservation> = listOf(
        withings(1, 1, MetricType.WEIGHT, 80.0, t0),
        withings(1, 6, MetricType.BODY_FAT, 20.0, t0),
        withings(1, 76, MetricType.MUSCLE_MASS, 60.0, t0),
        withings(2, 1, MetricType.WEIGHT, 62.0, t0 + hour, Quality.SUSPECT),
        withings(2, 6, MetricType.BODY_FAT, 33.0, t0 + hour, Quality.SUSPECT),
        withings(2, 76, MetricType.MUSCLE_MASS, 39.0, t0 + hour, Quality.SUSPECT),
    )

    @Test fun `ambiguous weighing keeps all of its body composition out of the trend until decided`() {
        val c = Weighings.classify(mineAndAmbiguous(), view())

        assertEquals(listOf(80.0), c.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(20.0), c.effective(MetricType.BODY_FAT).map { it.value })
        assertEquals(listOf(60.0), c.effective(MetricType.MUSCLE_MASS).map { it.value })
        assertEquals(listOf(62.0), c.pending().map { it.value }, "the weighing is offered for a decision once")
    }

    @Test fun `confirming a weighing shows every row of its group`() {
        val rows = mineAndAmbiguous()
        val key = Weighings.weighingKey(rows.single { it.value == 62.0 })
        val c = Weighings.classify(rows, view(confirmed = setOf(key)))

        assertEquals(listOf(80.0, 62.0), c.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(20.0, 33.0), c.effective(MetricType.BODY_FAT).map { it.value })
        assertTrue(c.effective(MetricType.BODY_FAT).none { it.quality == Quality.SUSPECT })
        assertTrue(c.pending().isEmpty())
    }

    @Test fun `confirmation wins over the weight filter`() {
        val rows = listOf(
            withings(1, 1, MetricType.WEIGHT, 134.0, t0),
            withings(1, 6, MetricType.BODY_FAT, 38.0, t0),
        )
        val before = Weighings.classify(rows, view())
        assertTrue(before.effective(MetricType.WEIGHT).isEmpty())
        assertTrue(before.effective(MetricType.BODY_FAT).isEmpty(), "body fat of a held-back weighing is held back too")
        assertEquals(listOf(134.0), before.pending().map { it.value })

        val after = Weighings.classify(rows, view(confirmed = setOf(Weighings.weighingKey(rows[0]))))
        assertEquals(listOf(134.0), after.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(38.0), after.effective(MetricType.BODY_FAT).map { it.value })
        assertTrue(after.pending().isEmpty())
    }

    @Test fun `rejected weighing hides its siblings even when only the weight row was deleted`() {
        // Stav po "Cizí" ve starší verzi aplikace: smazaná a vyřazená je jen váha, sourozenci zůstali živí.
        val rows = mineAndAmbiguous().map { if (it.value == 62.0) it.copy(deleted = true) else it }
        val rejectedId = rows.single { it.value == 62.0 }.id
        val c = Weighings.classify(rows, view(rejected = setOf(rejectedId)))

        assertEquals(listOf(20.0), c.effective(MetricType.BODY_FAT).map { it.value })
        assertEquals(listOf(60.0), c.effective(MetricType.MUSCLE_MASS).map { it.value })
        assertTrue(c.pending().isEmpty())
    }

    @Test fun `rejected weighing also hides the same weighing received from another source`() {
        val rows = mineAndAmbiguous().map { if (it.value == 62.0) it.copy(deleted = true) else it } + listOf(
            other("hc-w", Provider.HEALTH_CONNECT, "healthconnect", MetricType.WEIGHT, 62.0, t0 + hour + 20_000),
            other("hc-f", Provider.HEALTH_CONNECT, "healthconnect", MetricType.BODY_FAT, 33.0, t0 + hour + 20_000),
        )
        val rejectedId = rows.first { it.value == 62.0 && it.provider == Provider.WITHINGS_API }.id
        val c = Weighings.classify(rows, view(rejected = setOf(rejectedId)))

        assertEquals(listOf(80.0), c.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(20.0), c.effective(MetricType.BODY_FAT).map { it.value })
    }

    @Test fun `a weight retyped into Garmin later that day is not a second weighing`() {
        fun garmin(kg: Double, atMs: Long) = other("g-$kg", Provider.GARMIN_PERSONAL, "me", MetricType.WEIGHT, kg, atMs)
        val own = mineAndAmbiguous()
        fun shown(rows: List<MetricObservation>) = Weighings.classify(rows, view()).effective(MetricType.WEIGHT).map { it.value }

        assertEquals(listOf(80.0), shown(own + garmin(80.1, t0 + 5 * hour) + garmin(79.99, t0 + 60_000)))
        assertEquals(listOf(80.0, 81.0), shown(own + garmin(81.0, t0 + 5 * hour)))
        // Vážení vyřazené jako cizí neschová to, co si uživatel zapsal sám.
        assertEquals(listOf(80.1), shown(own.map { it.copy(deleted = true) } + garmin(80.1, t0 + 5 * hour)))
    }

    @Test fun `ambiguity reported by one source holds back the copy from another source`() {
        val rows = mineAndAmbiguous() + listOf(
            other("hc-w", Provider.HEALTH_CONNECT, "healthconnect", MetricType.WEIGHT, 62.0, t0 + hour),
            other("hc-f", Provider.HEALTH_CONNECT, "healthconnect", MetricType.BODY_FAT, 33.0, t0 + hour),
        )
        val c = Weighings.classify(rows, view())

        assertEquals(listOf(80.0), c.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(20.0), c.effective(MetricType.BODY_FAT).map { it.value })
        assertEquals(1, c.pending().size, "one weighing, one decision")
        assertEquals(Provider.WITHINGS_API, c.pending().single().provider)
    }

    @Test fun `vascular group of a Body Scan follows the weighing taken at the same moment`() {
        val rows = listOf(
            withings(7, 1, MetricType.WEIGHT, 62.0, t0, Quality.SUSPECT),
            // Body Scan ukládá PWV a cévní věk do vlastní skupiny se stejným časem a bez příznaku nejednoznačnosti.
            withings(8, 91, MetricType.PULSE_WAVE_VELOCITY, 7.1, t0),
            withings(8, 155, MetricType.VASCULAR_AGE, 41.0, t0),
        )
        val c = Weighings.classify(rows, view())

        assertTrue(c.effective(MetricType.PULSE_WAVE_VELOCITY).isEmpty())
        assertTrue(c.effective(MetricType.VASCULAR_AGE).isEmpty())
        assertEquals(3, c.weighingOf(rows[0].id)?.rows?.size)
    }

    @Test fun `weights pushed by a parent and manual entries are not held back by the adult weight filter`() {
        val rows = listOf(
            other("parent-weight:abcd:1", Provider.MANUAL, "family:abcd1234", MetricType.WEIGHT, 30.4, t0),
            other("parent-weight:abcd:2", Provider.WITHINGS_API, "withings-family:abcd1234", MetricType.WEIGHT, 30.6, t0 + hour),
            other("manual-weight-3", Provider.MANUAL, Weighings.MANUAL_ACCOUNT, MetricType.WEIGHT, 31.0, t0 + 2 * hour),
            // CSV export ze sdílené váhy filtru podléhá dál.
            other("csv-4", Provider.MANUAL, "withings-csv", MetricType.WEIGHT, 29.0, t0 + 3 * hour),
        )
        val c = Weighings.classify(rows, view())

        assertEquals(listOf(30.4, 30.6, 31.0), c.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(29.0), c.pending().map { it.value })
    }

    @Test fun `implausible body water stays hidden even in a confirmed weighing`() {
        val rows = listOf(
            withings(1, 1, MetricType.WEIGHT, 80.0, t0, Quality.SUSPECT),
            withings(1, 77, MetricType.BODY_WATER, 96.0, t0, Quality.SUSPECT),
            withings(1, 6, MetricType.BODY_FAT, 21.0, t0, Quality.SUSPECT),
        )
        val c = Weighings.classify(rows, view(confirmed = setOf(Weighings.weighingKey(rows[0]))))

        assertTrue(c.effective(MetricType.BODY_WATER).isEmpty())
        assertEquals(listOf(21.0), c.effective(MetricType.BODY_FAT).map { it.value })
    }

    @Test fun `rows of another Withings profile are not part of the owner's view`() {
        val rows = listOf(
            withings(1, 1, MetricType.WEIGHT, 80.0, t0),
            withings(5, 1, MetricType.WEIGHT, 71.0, t0 + hour, account = "2002"),
            withings(5, 6, MetricType.BODY_FAT, 30.0, t0 + hour, account = "2002"),
        )
        val c = Weighings.classify(rows, view())

        assertEquals(listOf(80.0), c.effective(MetricType.WEIGHT).map { it.value })
        assertTrue(c.effective(MetricType.BODY_FAT).isEmpty())
        assertNull(c.status(rows[1].id), "foreign rows have no status at all")
    }

    @Test fun `synthetic Garmin history weights are used only when there is no real weight`() {
        val synthetic = other("garmin-hist-weight-1", Provider.GARMIN_PERSONAL, "g", MetricType.WEIGHT, 79.0, t0)
        assertEquals(listOf(79.0), Weighings.classify(listOf(synthetic), view()).effective(MetricType.WEIGHT).map { it.value })

        val withReal = listOf(synthetic, withings(1, 1, MetricType.WEIGHT, 80.0, t0 + hour))
        assertEquals(listOf(80.0), Weighings.classify(withReal, view()).effective(MetricType.WEIGHT).map { it.value })
    }

    @Test fun `record without a group is linked to the live replacement of a deleted weight`() {
        val rows = listOf(
            other("hc-old", Provider.HEALTH_CONNECT, "healthconnect", MetricType.WEIGHT, 80.0, t0, deleted = true),
            other("hc-new", Provider.HEALTH_CONNECT, "healthconnect", MetricType.WEIGHT, 80.2, t0),
            other("hc-fat", Provider.HEALTH_CONNECT, "healthconnect", MetricType.BODY_FAT, 20.0, t0),
        )
        val c = Weighings.classify(rows, view())

        assertEquals(listOf(20.0), c.effective(MetricType.BODY_FAT).map { it.value })
    }

    @Test fun `ECG is judged on its own and never linked to a weighing`() {
        val ecg = MetricObservation(
            id = ImportKey.of(Provider.WITHINGS_API, uid, "ecg:55:afib", emptyList()),
            provider = Provider.WITHINGS_API, accountId = uid, externalId = "ecg:55:afib", type = MetricType.ECG_AFIB,
            startUtcMs = t0 + hour, value = 0.0, zoneId = "Europe/Prague",
        )
        val c = Weighings.classify(mineAndAmbiguous() + ecg, view())

        assertNull(Weighings.groupKeyOfId(ecg.id))
        assertNull(Weighings.groupKeyOfId("WITHINGS_API|$uid|id:act:2024-10-27:steps"))
        assertEquals(listOf(0.0), c.effective(MetricType.ECG_AFIB).map { it.value })
    }

    @Test fun `weighing of a row lists every source and sibling`() {
        val rows = mineAndAmbiguous() + listOf(
            other("hc-w", Provider.HEALTH_CONNECT, "healthconnect", MetricType.WEIGHT, 62.0, t0 + hour),
            other("hc-f", Provider.HEALTH_CONNECT, "healthconnect", MetricType.BODY_FAT, 33.0, t0 + hour),
            // Tep ze stejné skupiny (měří ho váha při vážení) patří k vážení také.
            withings(2, 11, MetricType.HEART_RATE, 71.0, t0 + hour, Quality.SUSPECT),
        )
        val c = Weighings.classify(rows, view())
        val fatRowId = rows.single { it.type == MetricType.BODY_FAT && it.value == 33.0 && it.provider == Provider.WITHINGS_API }.id
        val weighing = c.weighingOf(fatRowId)!!

        assertEquals(setOf(62.0), weighing.anchors.map { it.value }.toSet())
        assertEquals(2, weighing.anchors.size)
        assertEquals(6, weighing.rows.size)
        assertEquals(4, c.sameSourceRowsOf(fatRowId).size, "only the Withings rows are forwarded to a child")
        assertEquals(2, weighing.keys.size)
    }

    @Test fun `excluding one row of a Withings group keeps the whole group out on re-import`() {
        val rows = mineAndAmbiguous()
        val ex = Weighings.exclusions(listOf(rows.single { it.value == 62.0 }.id))
        val imported = ImportFilter.apply(rows, ex)

        assertEquals(setOf(62.0, 33.0, 39.0), imported.filter { it.deleted }.map { it.value }.toSet())
        assertEquals(setOf(80.0, 20.0, 60.0), imported.filter { !it.deleted }.map { it.value }.toSet())
    }

    @Test fun `confirmed weighing is imported as confirmed but an implausible value stays suspect`() {
        val rows = listOf(
            withings(2, 1, MetricType.WEIGHT, 62.0, t0, Quality.SUSPECT),
            withings(2, 6, MetricType.BODY_FAT, 33.0, t0, Quality.SUSPECT),
            withings(2, 77, MetricType.BODY_WATER, 97.0, t0, Quality.SUSPECT),
            withings(3, 1, MetricType.WEIGHT, 70.0, t0 + hour, Quality.SUSPECT),
        )
        val confirmed = Weighings.confirmations(listOf(Weighings.weighingKey(rows[0])))
        val imported = ImportFilter.apply(rows, MeasurementExclusions { false }, confirmed)

        assertEquals(
            listOf(Quality.OK, Quality.OK, Quality.SUSPECT, Quality.SUSPECT),
            imported.map { it.quality },
        )
    }

    @Test fun `latest value comes from the preferred source of the last day`() {
        val rows = listOf(
            other("g1", Provider.GARMIN_PERSONAL, "g", MetricType.WEIGHT, 81.0, t0 + 2 * hour),
            withings(1, 1, MetricType.WEIGHT, 80.0, t0),
        )
        assertEquals(80.0, Weighings.latestOfLastDay(rows, pref)?.value)
        assertEquals(81.0, Weighings.latestOfLastDay(rows, emptyList())?.value)
        assertNull(Weighings.latestOfLastDay(emptyList(), pref))
    }

    @Test fun `pending rows can be listed on request`() {
        val c = Weighings.classify(mineAndAmbiguous(), view())
        val all = c.effective(MetricType.WEIGHT, includePending = true)

        assertEquals(listOf(80.0, 62.0), all.map { it.value })
        assertEquals(listOf(Quality.OK, Quality.SUSPECT), all.map { it.quality })
    }

    private fun healthConnect(id: String, type: MetricType, value: Double, atMs: Long, origin: String) =
        other(id, Provider.HEALTH_CONNECT, "healthconnect", type, value, atMs).copy(origin = origin)

    @Test fun `Health Connect records of an app the user switched off are not part of the view`() {
        val rows = listOf(
            healthConnect("hc-scale", MetricType.WEIGHT, 72.4, t0, origin = "com.example.scale"),
            healthConnect("hc-scale-fat", MetricType.BODY_FAT, 18.5, t0, origin = "com.example.scale"),
            healthConnect("hc-other", MetricType.WEIGHT, 55.0, t0 + hour, origin = "com.example.other"),
            healthConnect("hc-other-fat", MetricType.BODY_FAT, 30.0, t0 + hour, origin = "com.example.other"),
        )

        val all = Weighings.classify(rows, view())
        assertEquals(listOf(72.4, 55.0), all.effective(MetricType.WEIGHT).map { it.value })

        val hidden = Weighings.classify(rows, view().copy(hiddenOrigins = setOf("com.example.other")))
        assertEquals(listOf(72.4), hidden.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(18.5), hidden.effective(MetricType.BODY_FAT).map { it.value })
        assertNull(hidden.status("hc-other"), "a hidden app's row is neither shown nor waiting for a decision")
        assertTrue(hidden.pending().isEmpty())
    }

    @Test fun `one weighing written to Health Connect by two apps is a duplicate but two weighings of one app are not`() {
        val rows = listOf(
            healthConnect("hc-scale", MetricType.WEIGHT, 72.4, t0, origin = "com.example.scale"),
            healthConnect("hc-scale-fat", MetricType.BODY_FAT, 18.5, t0, origin = "com.example.scale"),
            healthConnect("hc-mirror", MetricType.WEIGHT, 72.4, t0 + 20_000L, origin = "com.example.mirror"),
            healthConnect("hc-mirror-fat", MetricType.BODY_FAT, 18.5, t0 + 20_000L, origin = "com.example.mirror"),
            healthConnect("hc-scale-again", MetricType.WEIGHT, 72.5, t0 + 120_000L, origin = "com.example.scale"),
        )
        val c = Weighings.classify(rows, view())

        assertEquals(listOf(72.4, 72.5), c.effective(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(18.5), c.effective(MetricType.BODY_FAT).map { it.value })
        // „Cizí“ na jedné kopii vyřadí vážení z obou aplikací, včetně tuku.
        val weighing = c.weighingOf("hc-mirror")!!
        assertEquals(setOf("hc-scale", "hc-mirror"), weighing.anchors.map { it.id }.toSet())
        assertEquals(setOf("hc-scale", "hc-scale-fat", "hc-mirror", "hc-mirror-fat"), weighing.rows.map { it.id }.toSet())
    }
}
