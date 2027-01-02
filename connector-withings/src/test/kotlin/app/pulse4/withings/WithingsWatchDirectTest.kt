package app.pulse4.withings

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.WatchWindows
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.withings.watch.WatchSample
import app.pulse4.withings.watch.WatchSeries
import app.pulse4.withings.watch.WithingsIcon
import app.pulse4.withings.watch.WithingsWatchAdvert
import app.pulse4.withings.watch.WithingsWatchControl
import app.pulse4.withings.watch.WithingsWatchDirectMapper
import app.pulse4.withings.watch.WithingsWatchKey
import app.pulse4.withings.watch.WithingsWatchReader
import app.pulse4.withings.watch.WithingsWatchSamples
import app.pulse4.withings.watch.WppAssembler
import app.pulse4.withings.watch.WppChannel
import app.pulse4.withings.watch.WppException
import app.pulse4.withings.watch.WppFrame
import app.pulse4.withings.watch.WppItem
import app.pulse4.withings.watch.WppLink
import app.pulse4.withings.watch.WppRejectedException
import app.pulse4.withings.watch.WppSession
import app.pulse4.withings.watch.WppStandingLink
import app.pulse4.withings.watch.WppWrongKeyException
import app.pulse4.withings.watch.joinWatch
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest

/**
 * Hodinky, jak je popisuje projekt MitWit: simulace protokolu, ne důkaz chování skutečných hodinek.
 * [records] vrací záznamy řady od zadaného času; čísla příkazů a položek jsou tu schválně znovu, nezávisle na kódu.
 */
private class FakeWithingsWatch(private val secret: String = KEY, private val refused: Set<Int> = emptySet(), private val records: (Int, Int?, Long) -> List<WppItem> = { _, _, _ -> emptyList() }) : WppLink {
    override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    val asked = ArrayList<Triple<Int, Int?, Long>>()
    val commands = ArrayList<Int>()
    val replies = ArrayList<WppFrame>()
    val syncAnswers get() = replies.count { it.cmd == 321 }
    var notifications = byteArrayOf(1)
    val vibrations = ArrayList<ByteArray>()
    private val mac = byteArrayOf(1, 2, 3, 4, 5, 6)
    private val challenge = ByteArray(16) { (it * 7).toByte() }

    private fun sized(b: ByteArray) = byteArrayOf(b.size.toByte()) + b
    private fun answer(frame: WppFrame) = frame.encode().toList().chunked(19).forEach { incoming.trySend(it.toByteArray()) }
    private fun refuse(cmd: Int, code: Int) = answer(WppFrame(256, listOf(WppItem(272, ByteBuffer.allocate(6).putShort(cmd.toShort()).putInt(code).array()))))

    override suspend fun write(frame: ByteArray) {
        val f = WppFrame.decode(frame)
        if (f.channel == 1) replies += f else obey(f)
    }

    private fun obey(f: WppFrame) {
        commands += f.cmd
        when (f.cmd) {
            257 -> {
                answer(WppFrame((2 shl 14) or 300)) // oznámení, které s přihlášením nesouvisí
                answer(WppFrame((1 shl 14) or 321)) // hodinky samy žádají o synchronizaci
                answer(WppFrame(296, listOf(WppItem(290, sized(mac) + sized(challenge)))))
            }
            296 -> {
                val want = MessageDigest.getInstance("SHA-1").digest(challenge + mac + secret.toByteArray())
                if (f.item(291)!!.data.drop(1) != want.toList()) refuse(296, -1)
                else answer(WppFrame(257, listOf(WppItem(257, ByteArray(4) + sized("ScanWatch Nova".toByteArray())))))
            }
            in refused -> refuse(f.cmd, -3)
            2353 -> answer(WppFrame(2353, listOf(WppItem(2346, notifications), WppItem(2471, byteArrayOf(1)))))
            2345 -> { notifications = f.item(2346)!!.data; answer(WppFrame(2345, listOf(WppItem(256, ByteArray(0))))) }
            2490 -> { vibrations += f.item(2511)!!.data; answer(WppFrame(2490)) }
            1286, 2344, 2424 -> {
                val type = f.item(1301)?.data?.let { ByteBuffer.wrap(it).int }
                val since = ByteBuffer.wrap(f.item(1286)!!.data).int.toLong()
                asked += Triple(f.cmd, type, since)
                if ((type ?: 0) in refused) return refuse(f.cmd, -2)
                val items = records(f.cmd, type, since)
                answer(WppFrame(f.cmd, items))
                answer(WppFrame(f.cmd, listOf(WppItem(256, ByteArray(0)))))
            }
            else -> answer(WppFrame(f.cmd))
        }
    }

    companion object {
        const val KEY = "2EM5zNP37QzM00hmP6BFTD92nG15XwNd"
    }
}

class WithingsWatchDirectTest {
    private val zone = "Europe/Prague"
    private fun sec(text: String) = LocalDateTime.parse(text).atZone(ZoneId.of(zone)).toEpochSecond()
    private fun head(t: Long) = WppItem(1537, ByteBuffer.allocate(4).putInt(t.toInt()).array())
    private fun minutes(from: String, count: Int, sample: (Long) -> WatchSample) = (0 until count).map { sample(sec(from) + it * 60L) }
    private fun samples(vararg series: Pair<WatchSeries, List<WatchSample>>) =
        WithingsWatchSamples(WithingsWatchDirectMapper.startFor(LocalDate.parse("2027-01-02"), zone), series.toMap())
    private fun map(s: WithingsWatchSamples, now: String) = WithingsWatchDirectMapper.map(s, "42", zone, "ScanWatch Nova", sec(now) * 1000)
    private fun List<MetricObservation>.value(t: MetricType, day: String = "2027-01-02") = singleOrNull { it.type == t && it.localDate == day }?.value

    @Test fun `vibration and notifications are switched and a watch without them says so`() = runTest {
        val watch = FakeWithingsWatch()
        val session = WppSession(watch).also { assertEquals("ScanWatch Nova", it.authenticate(FakeWithingsWatch.KEY)) }
        assertEquals(true, WithingsWatchControl.notifications(session))
        WithingsWatchControl.setNotifications(session, on = false)
        assertEquals(0, watch.notifications.single())
        assertEquals(false, WithingsWatchControl.notifications(session))
        WithingsWatchControl.vibrate(session)
        assertEquals(WithingsWatchControl.VIBRATION_MS, ByteBuffer.wrap(watch.vibrations.single()).run { (short + short) * get().toLong() })

        val older = WppSession(FakeWithingsWatch(refused = setOf(2490, 2353))).also { it.authenticate(FakeWithingsWatch.KEY) }
        assertEquals(-3, assertFailsWith<WppRejectedException> { WithingsWatchControl.vibrate(older) }.code)
        assertFailsWith<WppRejectedException> { WithingsWatchControl.notifications(older) }
    }

    @Test fun `a standing link answers the watch by itself and passes replies on`() = runTest {
        val watch = FakeWithingsWatch()
        var news = 0
        val link = WppStandingLink(watch, this, guest = false, { app, _, _ -> if (app.endsWith("-pulse4")) WithingsIcon { x, y -> x == 0 && y == 9 } else null }) { news++ }
        val session = WppSession(link)
        assertEquals("ScanWatch Nova", session.authenticate(FakeWithingsWatch.KEY))
        assertEquals(1 to 1, watch.syncAnswers to news)

        fun ask(app: String) = watch.incoming.trySend(WppFrame((1 shl 14) or 2404, listOf(WppItem(2404, byteArrayOf(app.length.toByte()) + app.toByteArray()), WppItem(2397, byteArrayOf(0, 2, 10)))).encode())
        ask("org.example.chat")
        ask("org.example.chat-pulse4")
        testScheduler.advanceUntilIdle()
        val reply = watch.replies.single { it.cmd == 2404 }
        assertEquals(listOf(2404, 2397, 2398, 256), reply.items.map { it.type })
        assertEquals(listOf<Byte>(4, 0, 2, 0, 0), reply.item(2398)!!.data.toList())
        assertEquals(listOf<Byte>(0, 2, 10), reply.item(2397)!!.data.toList())

        // Odpověď, na kterou už nikdo nečekal, se nesmí splést s odpovědí na další žádost.
        watch.incoming.trySend(WppFrame(2353, listOf(WppItem(2346, byteArrayOf(0)))).encode())
        testScheduler.advanceUntilIdle()
        link.forgetOld()
        assertEquals(true, WithingsWatchControl.notifications(session))
        watch.incoming.close()
        link.awaitEnd()
    }

    @Test fun `login, split frames and reading of every series`() = runTest {
        val t = sec("2027-01-02T08:00:00")
        fun fake() = FakeWithingsWatch { cmd, type, _ ->
            fun item(id: Int, size: Int, fill: ByteBuffer.() -> Unit) = WppItem(id, ByteBuffer.allocate(size).apply(fill).array())
            when {
                cmd == 1286 -> listOf(
                    head(t), item(1538, 2) { putShort(60) }, item(1539, 6) { putShort(110); putInt(8_050) },
                    head(t + 60), item(2522, 4) { putShort(37); putShort(2) }, head(t + 120), item(1539, 1) { put(1) }, head(t + 180), item(1543, 2) { putShort(3) },
                )
                cmd == 2344 -> listOf(head(t), item(2345, 1) { put(61) }, head(t + 60), item(2345, 1) { put(0) })
                type == 8 -> listOf(head(t), item(2453, 6) { putShort(973) }, head(t + 60), item(2453, 6) { putShort(900); putShort(0); putShort(4) })
                type == 10 -> listOf(head(t), item(2502, 6) { putShort(1); putInt(36_420) }, head(t + 60), item(2502, 6) { putShort(5); putInt(36_000) })
                type == 11 -> listOf(head(t), item(2520, 5) { put(0); putShort(70); putShort(48) })
                else -> listOf(head(t), item(2521, 2) { putShort(14) })
            }
        }
        val watch = fake()
        val session = WppSession(watch)
        assertEquals("ScanWatch Nova", session.authenticate(FakeWithingsWatch.KEY))
        val read = WithingsWatchReader.read(session, samples(), t * 1000 + 600_000)
        session.finish()
        assertEquals(1, watch.syncAnswers)
        assertEquals(277, watch.commands.last())
        assertTrue(read.failed.isEmpty())
        val motion = read.samples.of(WatchSeries.MOTION)
        assertEquals(listOf(WatchSample(t, 60, 110.0, 80.5), WatchSample(t + 60, sleep = 2), WatchSample(t + 180, sleep = 3)), motion)
        val single = (WatchSeries.entries - WatchSeries.MOTION).map { s -> read.samples.of(s).single().value }
        assertEquals(listOf(61.0, 97.3, 36.42, 48.0, 14.0), single)

        // Totéž opakovaně přes stálé spojení pro upozornění, na kterém je i aplikace Withings.
        val shared = fake()
        val link = WppStandingLink(shared, this, guest = true, { _, _, _ -> null }) {}
        val guest = WppSession(link, guest = true).also { it.authenticate(FakeWithingsWatch.KEY) }
        repeat(2) {
            link.forgetOld()
            assertEquals(read.samples, WithingsWatchReader.read(guest, samples(), t * 1000 + 600_000).samples)
            guest.finish()
        }
        assertEquals(0, shared.syncAnswers)
        shared.incoming.close()
    }

    @Test fun `next to the Withings app the free channel goes first and the shared one is used as a guest`() = runTest {
        val tried = ArrayList<WppChannel>()
        val notes = ArrayList<String>()
        suspend fun join(free: WppLink, shared: WppLink, bonded: Boolean = true, alive: Boolean = true, first: WppChannel? = null) = joinWatch(
            FakeWithingsWatch.KEY, bonded, { c -> tried += c; if (c == WppChannel.OPEN) free else shared }, { alive }, first, { notes += it },
        ).also { assertEquals("ScanWatch Nova", it.second) }.first.finish()

        val free = FakeWithingsWatch()
        join(free, silent())
        assertEquals(listOf(1, 277), listOf(free.syncAnswers, free.commands.last()))
        assertEquals(listOf(WppChannel.OPEN), tried)

        // Na společném kanálu za telefon odpovídá a synchronizaci ukončuje aplikace Withings.
        val shared = FakeWithingsWatch()
        join(silent(), shared)
        assertEquals(0, shared.syncAnswers)
        assertFalse(277 in shared.commands)
        assertEquals(listOf("join 3 ok", "join 3 failed(no reply to 257 within 10000 ms)", "join 4 ok"), notes)

        tried.clear()
        join(silent(), shared, first = WppChannel.BONDED)
        assertEquals(listOf(WppChannel.BONDED), tried, "no waiting on the channel that was silent last time")

        tried.clear()
        assertFailsWith<WppException> { join(silent(), shared, bonded = false, first = WppChannel.BONDED) }
        assertFailsWith<WppException> { join(silent(), shared, alive = false) }
        assertFailsWith<WppWrongKeyException> { join(FakeWithingsWatch(secret = "x".repeat(32)), shared) }
        assertEquals(List(3) { WppChannel.OPEN }, tried)
    }

    private fun silent() = object : WppLink {
        override val incoming = Channel<ByteArray>()
        override suspend fun write(frame: ByteArray) = Unit
    }

    @Test fun `a wrong key is told apart from silence`() = runTest {
        assertFailsWith<WppWrongKeyException> { WppSession(FakeWithingsWatch(secret = "x".repeat(32))).authenticate(FakeWithingsWatch.KEY) }
        assertEquals(WppException::class, assertFailsWith<WppException> { WppSession(silent()).authenticate(FakeWithingsWatch.KEY) }::class)
    }

    @Test fun `the next read continues from the last record and replaces the overlap`() = runTest {
        val t = sec("2027-01-02T08:00:00")
        fun steps(at: Long, n: Int) = listOf(head(at), WppItem(1539, ByteBuffer.allocate(6).putShort(n.toShort()).array()))
        val before = samples(WatchSeries.MOTION to listOf(WatchSample(t - 7200, value = 5.0), WatchSample(t, value = 10.0)), WatchSeries.HEART_RATE to listOf(WatchSample(t, value = 60.0)))
            .copy(wideAtSec = t)
        val watch = FakeWithingsWatch(refused = setOf(10)) { cmd, _, _ -> if (cmd == 1286) steps(t, 40) + steps(t + 60, 20) + steps(t + 9_000_000, 9) else emptyList() }
        val read = WithingsWatchReader.read(WppSession(watch), before, (t + 120) * 1000)
        assertEquals(listOf(5.0, 40.0, 20.0), read.samples.of(WatchSeries.MOTION).map { it.value })
        assertEquals(60.0, read.samples.of(WatchSeries.HEART_RATE).single().value, "an empty answer keeps what is stored")
        assertEquals(setOf(WatchSeries.TEMPERATURE), read.failed)
        assertEquals(t - 3600, watch.asked[0].third)
        assertEquals(t, watch.asked[1].third)
        assertEquals(before.fromSec, watch.asked[2].third)
        // Po třech hodinách se pohyb čte o půl dne zpět, kvůli fázím spánku dopočítaným až ráno.
        WithingsWatchReader.read(WppSession(watch), before, (t + 4 * 3600) * 1000)
        assertEquals(maxOf(before.fromSec, t - 12 * 3600), watch.asked.last { it.first == 1286 }.third)
    }

    @Test fun `a night with waking up becomes one sleep with its values`() {
        val motion = minutes("2027-01-01T23:00:00", 480) { WatchSample(it, value = 0.0, sleep = when ((it - sec("2027-01-01T23:00:00")) / 60) { in 0..9 -> 0; in 200..209 -> 0; in 10..99 -> 2; in 300..359 -> 3; else -> 1 }) } +
            minutes("2027-01-02T10:00:00", 30) { WatchSample(it, value = 100.0, distanceM = 75.0) }
        val night = minutes("2027-01-02T01:00:00", 60) { WatchSample(it, value = 50.0) }
        val rows = map(
            samples(
                WatchSeries.MOTION to motion, WatchSeries.HEART_RATE to night + WatchSample(sec("2027-01-02T10:00:00"), value = 41.0) + WatchSample(sec("2027-01-02T02:30:00"), value = 47.0),
                WatchSeries.HRV to night.map { it.copy(value = 40.0) } + WatchSample(sec("2027-01-02T12:00:00"), value = 200.0), WatchSeries.RESPIRATION to night.map { it.copy(value = 14.0) },
                WatchSeries.TEMPERATURE to night.map { it.copy(value = 36.5) },
            ),
            "2027-01-02T12:30:00",
        )
        assertEquals(460 * 60.0, rows.value(MetricType.SLEEP_DURATION))
        assertEquals(listOf(90.0, 60.0, 10.0, 1.0), listOf(MetricType.SLEEP_DEEP, MetricType.SLEEP_REM, MetricType.SLEEP_AWAKE).map { rows.value(it)!! / 60 } + rows.value(MetricType.SLEEP_AWAKE_COUNT)!!)
        assertEquals(listOf(47.0, 40.0, 14.0), listOf(MetricType.RESTING_HEART_RATE, MetricType.HRV, MetricType.RESPIRATION).map { rows.value(it) })
        assertEquals(listOf(3000.0, 2250.0), listOf(MetricType.STEPS, MetricType.DISTANCE).map { rows.value(it) })
        assertTrue(rows.all { it.provider == Provider.WITHINGS_DIRECT && it.accountId == "42" && WatchWindows.source(it.origin) == "ScanWatch Nova" })
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        val temperature = rows.filter { it.type == MetricType.TEMPERATURE }
        assertEquals(4, temperature.size)
        assertEquals(36.5, WatchWindows.lastSample(temperature.last()).value)
    }

    @Test fun `sleep in progress and days before the first whole one wait`() {
        val asleep = samples(WatchSeries.MOTION to minutes("2027-01-02T22:00:00", 60) { WatchSample(it, value = 0.0, sleep = 1) })
        assertNull(map(asleep, "2027-01-02T23:05:00").value(MetricType.SLEEP_DURATION))
        assertEquals(1, map(asleep, "2027-01-02T23:30:00").count { it.type == MetricType.SLEEP_DURATION })
        val early = samples(WatchSeries.MOTION to minutes("2027-01-01T20:00:00", 5) { WatchSample(it, value = 90.0) })
        assertTrue(map(early, "2027-01-02T12:00:00").isEmpty())
        val kept = early.keepFrom(sec("2027-01-03T12:00:00"))
        assertEquals(LocalDate.parse("2027-01-04"), WithingsWatchDirectMapper.firstDay(kept, zone))
        assertTrue(kept.of(WatchSeries.MOTION).isEmpty())
    }

    @Test fun `the watch is recognised by its key and broken bytes do not stop reading`() {
        // Spočítáno nezávisle: SHA-1 klíče po XOR se solí A1 B2, složené do dvou bajtů.
        val salt = byteArrayOf(0xA1.toByte(), 0xB2.toByte())
        val digest = MessageDigest.getInstance("SHA-1").digest(FakeWithingsWatch.KEY.toByteArray().mapIndexed { i, b -> (b.toInt() xor salt[i % 2].toInt()).toByte() }.toByteArray())
        val hash = ByteArray(2).also { h -> digest.forEachIndexed { i, b -> h[i % 2] = (h[i % 2].toInt() xor b.toInt()).toByte() } }
        val advert = byteArrayOf(1, 2, 0x11, 9, 0x34) + salt + hash
        assertTrue(WithingsWatchKey("other-key-0123456789", FakeWithingsWatch.KEY).matches(advert))
        assertFalse(WithingsWatchAdvert.matches(advert, "other-key-0123456789"))
        assertFalse(WithingsWatchAdvert.matches(byteArrayOf(1, 2, 0x34, 1), FakeWithingsWatch.KEY))
        assertEquals(1, WppAssembler().feed(WppFrame(277).encode() + byteArrayOf(7, 7)).size)
        assertEquals(FakeWithingsWatch.KEY, WithingsWatchKey.typed(" '${FakeWithingsWatch.KEY}'\n")?.secret)
        assertNull(WithingsWatchKey.typed("krátký klíč"))
    }

    @Test fun `keys come from the device list with the current session only`() {
        val calls = ArrayList<Pair<String, Map<String, String>>>()
        val http = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>) = error("unexpected $url")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse {
                calls += url.substringAfterLast('/') to form
                return HttpResponse(200, emptyMap(), if (url.endsWith("account")) """{"status":0,"body":{"account":[{"id":777}]}}""" else """{"status":0,"body":{"associations":[
                    {"deviceid":1,"kl":"${"k".repeat(32)}","deviceproperties":{"model":94,"deviceproperties":{"advertise_key":"${"a".repeat(32)}"}}},{"deviceid":2,"kl":""}]}}""")
            }
        }
        val session = WithingsWebSession("session_key=abc", primaryUserId = 42)
        val found = WithingsWebClient(http).getDeviceKeys(session)
        assertEquals(listOf("account", "association"), calls.map { it.first })
        assertEquals("777", calls[1].second["accountid"])
        assertEquals(WithingsWatchKey("k".repeat(32), "a".repeat(32)), found.keys.single())
        assertEquals("KEYS account=0,list=0,devices=2,keys=1,models=94/?", found.trace)
    }
}
