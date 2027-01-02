package app.pulse4.android.di

import app.pulse4.android.PlainSealer
import app.pulse4.android.reticulum.GarminExtTokens
import app.pulse4.android.security.SecretStore
import app.pulse4.android.testContext
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.garmin.ble.DirectoryEntry
import app.pulse4.provider.ProviderError
import com.garmin.fit.BufferEncoder
import com.garmin.fit.DateTime
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import java.util.Date
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** Soubory z hodinek do účtu Garmin: nic dvakrát, nic neúplného a nic, co uživatel nechce. */
class WatchToGarminTest {
    private val now = 1_798_819_200_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    /** Účet, který soubor pozná podle hodinek a času vytvoření, jako Garmin. */
    private val garmin = object : GarminFileApi {
        val files = LinkedHashMap<String, ByteArray>()
        var calls = 0
        var fails: (Int) -> ProviderError? = { null }
        override fun uploadFit(fit: ByteArray, name: String) {
            fails(++calls)?.let { throw it }
            val id = app.pulse4.garmin.ble.FitHeadKey.fileId(fit).toString()
            if (files.putIfAbsent(id, fit) != null) throw ProviderError.Server(409)
        }
        fun types() = files.keys.map { it.substringBefore('/').toInt() }
    }
    private var saved: String? = null
    private var account: String? = "jana"
    private val disk = LinkedHashMap<String, Pair<ByteArray, Long>>()
    private fun sender() = WatchToGarmin(
        { saved }, { saved = it }, garmin, { account }, { disk[it]?.first }, { disk.mapValues { (_, v) -> v.second } }, { true },
    )

    private fun fit(type: Int, createdMs: Long, records: Int = 1) = BufferEncoder(Fit.ProtocolVersion.V2_0).apply {
        write(FileIdMesg().apply {
            setFieldValue(FileIdMesg.TypeFieldNum, 0, type.toShort(), Fit.SUBFIELD_INDEX_MAIN_FIELD)
            serialNumber = 3_456_789_012L; manufacturer = 1; timeCreated = DateTime(Date(createdMs))
        })
        repeat(records) { write(RecordMesg().apply { timestamp = DateTime(Date(createdMs + it * minute)); heartRate = 60 }) }
        if (type == 4) write(SessionMesg().apply { startTime = DateTime(Date(createdMs)); totalTimerTime = 1_800f; totalElapsedTime = 1_800f; sport = com.garmin.fit.Sport.RUNNING })
    }.close()

    private fun hash(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun WatchToGarmin.read(vararg files: ByteArray, at: Long) {
        files.forEach { disk[hash(it)] = it to at; offer(it, at) }
        saved = saved!!.replace(Regex("\"lastReadMs\":\\d+"), "\"lastReadMs\":$at").let { if ("lastReadMs" in it) it else it.dropLast(1) + ",\"lastReadMs\":$at}" }
    }

    @Test
    fun `nothing is sent until it is turned on, then stored and new files go once`() {
        val s = sender()
        disk["old"] = fit(32, now - 40 * day) to now - 40 * day
        fit(32, now - 2 * day).let { disk[hash(it)] = it to now - 2 * day }
        s.offer(fit(4, now - hour), now)
        assertEquals(0, s.run(now))
        assertTrue(s.setEnabled(true, now))
        assertEquals(1, s.run(now), "měsíc starý soubor už ne")
        s.read(fit(4, now), fit(2, now), fit(9, now), at = now + hour)
        assertEquals(1, s.run(now + hour), "nastavení a váha z hodinek se neposílají")
        s.read(fit(4, now), at = now + 2 * hour)
        assertEquals(0, s.run(now + 2 * hour))
        assertEquals(2, garmin.calls)
        s.setEnabled(false, now)
        s.offer(fit(4, now + 3 * hour), now + 3 * hour)
        assertEquals(0, s.run(now + 4 * hour))
    }

    @Test
    fun `a file the watch still writes to waits and only its last form is sent`() {
        val s = sender().apply { setEnabled(true, now) }
        s.read(fit(32, now - hour, records = 3), at = now)
        assertEquals(0, s.run(now))
        // Za hodinu je v témže souboru víc, čeká se znovu; pak už hodinky založily další.
        val whole = fit(32, now - hour, records = 9)
        s.read(whole, at = now + hour)
        assertEquals(0, s.run(now + hour))
        s.read(fit(32, now + hour + minute), at = now + hour + 5 * minute)
        assertEquals(1, s.run(now + hour + 5 * minute))
        assertTrue(whole.contentEquals(garmin.files.values.single()))
        // Poslední soubor: při dalším čtení po půl hodině stejný, tedy uzavřený. Bez dalšího čtení nejpozději za den.
        s.read(at = now + 2 * hour)
        assertEquals(1, s.run(now + 2 * hour))
        s.read(fit(49, now), fit(68, now + minute), at = now + 3 * hour)
        assertEquals(0, s.run(now + 20 * hour))
        assertEquals(2, s.run(now + 27 * hour))
        assertEquals(listOf(32, 32, 68, 49), garmin.types(), "spánek až po HRV téže noci")
    }

    @Test
    fun `an outage loses nothing and what the account already has is not an error`() {
        val s = sender().apply { setEnabled(true, now) }
        val run = fit(4, now - hour)
        s.read(run, fit(4, now), at = now)
        garmin.fails = { ProviderError.Timeout() }
        assertEquals(0, s.run(now))
        assertEquals(ProviderError.NETWORK_CODE, s.state().error)
        // Odpověď se ztratila, soubor ale dorazil.
        garmin.files["4/3456789012/" + app.pulse4.garmin.ble.FitHeadKey.fileId(run)!!.createdS] = run
        garmin.fails = { null }
        assertEquals(1, s.run(now + minute))
        assertEquals(Triple(null, 0, 0), s.state().let { Triple(it.error, it.waiting.size, it.refused) })
    }

    @Test
    fun `a refused file does not stop the others, a refused watch or account does`() {
        val s = sender().apply { setEnabled(true, now) }
        s.read(fit(4, now - 3 * hour), fit(4, now - 2 * hour), fit(4, now - hour), at = now)
        garmin.fails = { call -> ProviderError.Server(if (call == 1) 422 else 500).takeIf { call <= 2 } }
        assertEquals(1, s.run(now))
        assertEquals(Triple(null, 1, 1), s.state().let { Triple(it.error, it.waiting.size, it.refused) }, "soubor po chybě serveru čeká")
        garmin.fails = { ProviderError.Server(419) }
        s.run(now + minute)
        assertEquals(WatchToGarmin.NO_DEVICE, s.state().error)
        val calls = garmin.calls
        garmin.fails = { null }
        assertEquals(0, s.run(now + 2 * minute))
        assertEquals(calls, garmin.calls, "odmítnutí se nezkouší pořád dokola")
        assertEquals(1, s.run(now + 2 * hour))
        // Jiný účet nedostane nic, dokud se volba nepotvrdí znovu.
        account = "petr"
        s.read(fit(4, now + 3 * hour), at = now + 3 * hour)
        assertEquals(0, s.run(now + 3 * hour))
        assertFalse(s.enabled())
        account = null
        assertFalse(s.setEnabled(true, now))
    }

    @Test
    fun `only files pulse4 read itself are queued, without workouts that are in the account or deleted`() = withJdbcRoomDb { db ->
        val sl = ServiceLocator(testContext(createTempDirectory("uplink").toFile()), dbOverride = db, sealerOverride = PlainSealer)
        val tokens = GarminExtTokens(accessToken = "a", refreshToken = "r", expiresAtMs = Long.MAX_VALUE, email = "a@example.com")
        sl.secrets.putString(SecretStore.GARMIN_EXT_TOKENS, Json.encodeToString(GarminExtTokens.serializer(), tokens))
        val s = WatchToGarmin.of(sl, garmin)
        assertTrue(s.setEnabled(true, now))
        fun store(bytes: ByteArray, own: Boolean = true) = runBlocking {
            val entry = DirectoryEntry(1, 128, 4, 1, 0, 0, bytes.size.toLong(), 0)
            sl.garminDirect.sink(own = own) { now }.run { rawFile(entry, bytes); activityFit(entry, bytes) }
        }
        val (fresh, inAccount, deleted, heard) = (1..4).map { fit(4, now - it * 3 * hour) }
        listOf(fresh, inAccount, deleted).forEach { store(it) }
        store(heard, own = false)
        assertEquals(3, s.state().waiting.size, "co zachytí vedle Garmin Connect, dopraví do účtu on")
        val row = db.activities().allNow().single { hash(inAccount) in it.id }
        db.activities().upsert(row.copy(id = "garmin-77"))
        sl.importService.removeFileActivity(hash(inAccount))
        sl.importService.removeFileActivity(hash(deleted))
        // Neodeslané kopie přežijí i úklid starých souborů.
        repeat(70) { sl.garminDirect.saveRawFit(byteArrayOf(it.toByte())) }
        assertEquals(1, s.run(now + hour))
        assertTrue(fresh.contentEquals(garmin.files.values.single()))
        assertEquals(0, s.state().waiting.size)
    }
}
