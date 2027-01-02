@file:Suppress("MagicNumber") // čísla údajů a událostí jsou daná protokolem (viz docs/withings-ble.md)

package app.pulse4.withings.watch

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Upozornění z telefonu na hodinkách Withings. Hodinky si pro ně chodí do telefonu, podobně jako k iPhonu (ANCS).
 * Rozložení zpráv podle scanwatch-offline (MIT, Copyright (c) 2026 Franz Stecher), pozorované na ScanWatch 2; kód je vlastní.
 */

/** Druh upozornění, podle kterého hodinky volí ikonu a chování. */
enum class WithingsNoticeKind(val code: Int) { OTHER(0), RINGING(1), MISSED_CALL(2), MESSAGE(4), SCHEDULE(5), EMAIL(6) }

/** Jedno upozornění. [key] ho určuje v telefonu, [appId] vybírá ikonu, [app] je název aplikace. */
data class WithingsNotice(val key: String, val appId: String, val app: String, val title: String, val text: String, val timeMs: Long, val kind: WithingsNoticeKind) {
    internal fun sameContent(o: WithingsNotice) = copy(timeMs = o.timeMs) == o

    internal fun field(id: Int): String = when (id) {
        APP -> appId
        TITLE -> title
        SUBTITLE -> app
        TEXT -> text
        else -> ""
    }

    internal companion object {
        const val APP = 0
        const val TITLE = 1
        const val SUBTITLE = 2
        const val TEXT = 3
    }
}

/** Služba, kterou telefon hodinkám nabízí. */
object WithingsNoticeGatt {
    val SERVICE: UUID = id("57")

    /** Sem hodinky píší, co z upozornění chtějí. */
    val REQUEST: UUID = id("58")

    /** Tudy jim telefon ohlašuje nová a zrušená upozornění. */
    val EVENTS: UUID = id("59")

    /** Tudy dostávají obsah, o který si řekly. */
    val CONTENT: UUID = id("5a")

    private fun id(n: String) = UUID.fromString("100000$n-5749-5448-0037-000000000000")
}

/**
 * Upozornění čekající na hodinky. Žije déle než jedno spojení: co přijde bez hodinek v dosahu, ohlásí se po návratu, pokud
 * to není starší než [MAX_AGE_MS]. Obsah drží jen v paměti. Části se posílají po jedné, další až po [sent].
 *
 * @param transmit odešle jednu část; `false` = nešlo to
 */
@Suppress("TooManyFunctions") // jedna malá funkce na událost spojení
class WithingsNotices(private val clock: () -> Long = System::currentTimeMillis, private val transmit: (UUID, ByteArray) -> Boolean) {
    private class Entry(val uid: Int, val notice: WithingsNotice, var announced: Boolean = false)

    private val active = LinkedHashMap<String, Entry>()
    private val outgoing = ArrayDeque<Pair<UUID, ByteArray>>()
    private var sending = false
    private var partSize = DEFAULT_PART

    /** Čísla začínají časem, aby se po restartu aplikace nepotkala s upozorněními, která hodinky ještě mají. */
    private var nextUid = (clock() / 1000).toInt() and Int.MAX_VALUE

    /** Řekly si připojené hodinky o upozornění z Pulse4? */
    private val _wanted = MutableStateFlow(false)
    val wanted: StateFlow<Boolean> get() = _wanted

    /** Nové nebo změněné upozornění; stejné podruhé hodinky neruší. */
    @Synchronized fun post(n: WithingsNotice) {
        if (active[n.key]?.notice?.sameContent(n) == true) return
        remove(n.key)
        active[n.key] = Entry(nextUid, n)
        nextUid = (nextUid + 1) and Int.MAX_VALUE
        while (active.size > MAX_ACTIVE) active.remove(active.keys.first())
        announce()
    }

    @Synchronized fun remove(key: String) {
        val old = active.remove(key) ?: return
        if (old.announced && _wanted.value) event(REMOVED, old)
    }

    @Synchronized fun clear() {
        active.clear()
        disconnected()
    }

    /** Hodinky si odběr zapnuly nebo vypnuly. */
    @Synchronized fun subscribed(on: Boolean) {
        _wanted.value = on
        if (on) announce()
    }

    @Synchronized fun disconnected() {
        _wanted.value = false
        outgoing.clear()
        sending = false
        partSize = DEFAULT_PART
    }

    @Synchronized fun mtu(size: Int) {
        partSize = size - ATT_OVERHEAD
    }

    /** Hodinky si řekly o obsah: `0 | číslo u32 | (údaj u8, u textů i největší délka u16)*`. */
    @Synchronized fun requested(request: ByteArray) {
        if (request.size < REQUEST_HEAD || request[0].toInt() != GET_CONTENT) return
        val r = ByteBuffer.wrap(request, 1, request.size - 1)
        val uid = r.int
        val notice = active.values.firstOrNull { it.uid == uid }?.notice
        enqueue(WithingsNoticeGatt.CONTENT, if (notice == null) byteArrayOf(UNKNOWN_NOTICE) else content(uid, notice, r))
    }

    /** Odpověď má na rozdíl od žádosti čísla little-endian: `0 | číslo u32 | (údaj u8, délka u16, text)*`. */
    private fun content(uid: Int, n: WithingsNotice, asked: ByteBuffer): ByteArray {
        val out = ArrayList<Pair<Int, ByteArray>>()
        while (asked.hasRemaining()) {
            val field = asked.u8()
            val max = if (field in WithingsNotice.TITLE..WithingsNotice.TEXT && asked.remaining() >= Short.SIZE_BYTES) asked.u16() else 0
            out += field to cut(n.field(field), max)
        }
        val b = ByteBuffer.allocate(REQUEST_HEAD + out.sumOf { FIELD_HEAD + it.second.size }).order(ByteOrder.LITTLE_ENDIAN)
        b.put(GET_CONTENT.toByte()).putInt(uid)
        out.forEach { (field, value) -> b.put(field.toByte()).putShort(value.size.toShort()).put(value) }
        return b.array()
    }

    /** Telefon část předal, může jít další. */
    @Synchronized fun sent() {
        sending = false
        pump()
    }

    private fun announce() {
        if (!_wanted.value) return
        active.values.filter { !it.announced }.forEach {
            it.announced = true
            // Co čekalo dlouho (hodinky byly mimo dosah), už je nemá rozvibrovat.
            if (clock() - it.notice.timeMs <= MAX_AGE_MS) event(ADDED, it)
        }
    }

    /** `událost u8 | 2 | druh u8 | počet u8 | číslo u32`. */
    private fun event(event: Int, e: Entry) = enqueue(
        WithingsNoticeGatt.EVENTS,
        ByteBuffer.allocate(EVENT_SIZE).put(event.toByte()).put(2).put(e.notice.kind.code.toByte()).put(if (event == ADDED) 1 else 0).putInt(e.uid).array(),
    )

    private fun enqueue(to: UUID, bytes: ByteArray) {
        bytes.toList().chunked(partSize).forEach { outgoing += to to it.toByteArray() }
        pump()
    }

    private fun pump() {
        while (!sending && outgoing.isNotEmpty()) outgoing.removeFirst().let { (to, part) -> sending = transmit(to, part) }
    }

    companion object {
        const val MAX_AGE_MS = 30 * 60_000L
        private const val MAX_ACTIVE = 50
        private const val ATT_OVERHEAD = 3
        private const val DEFAULT_PART = 20
        private const val GET_CONTENT = 0
        private const val REQUEST_HEAD = 5
        private const val FIELD_HEAD = 3
        private const val EVENT_SIZE = 8
        private const val ADDED = 0
        private const val REMOVED = 2
        private const val UNKNOWN_NOTICE = 0xA2.toByte()
        private const val DOTS = "..."

        /** Zkrátí text na nejvýš [max] bajtů i s třemi tečkami, vždy na hranici znaku; 0 = bez omezení. */
        internal fun cut(text: String, max: Int): ByteArray {
            val whole = text.toByteArray()
            if (max == 0 || whole.size <= max) return whole
            val dots = if (max > DOTS.length) DOTS else ""
            var end = text.length
            while (end > 0 && text.substring(0, end).toByteArray().size + dots.length > max) end = text.offsetByCodePoints(end, -1)
            return (text.substring(0, end) + dots).toByteArray()
        }
    }
}

/** Jednobarevná ikona pro hodinky: po sloupcích, v každém bajtu osm bodů shora od nejnižšího bitu. */
class WithingsIcon(private val lit: (x: Int, y: Int) -> Boolean) {
    internal fun encode(width: Int, height: Int): ByteArray {
        val perColumn = (height + 7) / 8
        val out = ByteArray(perColumn * width)
        for (x in 0 until width) for (y in 0 until height) if (lit(x, y)) out[x * perColumn + y / 8] = (out[x * perColumn + y / 8].toInt() or (1 shl y % 8)).toByte()
        return out
    }
}

/**
 * Stálé spojení: odděluje to, oč si říkají samy hodinky, od odpovědí, na které čeká [WppSession]. Ta mezi dvěma žádostmi
 * nic nečte, takže by se na hodinky nikdo neozval.
 *
 * @param guest na kanálu mluví i aplikace Withings, viz [WppSession]
 * @param icon kreslí ikonu aplikace v dané velikosti; `null` = cizí aplikace, odpoví si na ni ten, kdo upozornění poslal
 * @param onNews hodinky mají nová data
 */
class WppStandingLink(private val link: WppLink, scope: CoroutineScope, private val guest: Boolean, private val icon: (String, Int, Int) -> WithingsIcon?, private val onNews: () -> Unit) : WppLink {
    override val incoming = Channel<ByteArray>(MAX_FRAMES, BufferOverflow.DROP_OLDEST)
    private val writing = Mutex()
    private val reading = scope.launch {
        val assembler = WppAssembler()
        @Suppress("TooGenericExceptionCaught") // důvod konce spojení patří tomu, kdo čeká na odpověď
        try {
            for (part in link.incoming) assembler.feed(part).forEach { receive(it) }
            incoming.close()
        } catch (e: RuntimeException) {
            incoming.close(e)
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
    }

    private suspend fun receive(f: WppFrame) {
        when {
            f.channel == 0 -> incoming.send(f.encode())
            f.channel != 1 -> Unit
            f.cmd == WppCmd.SYNC_REQUEST -> {
                if (!guest) write(WppFrame.fromWatch(WppCmd.SYNC_REQUEST).encode())
                onNews()
            }
            f.cmd == WppCmd.NOTICE_APP_GET -> appIcon(f)?.let { write(it.encode()) }
        }
    }

    private fun appIcon(f: WppFrame): WppFrame? {
        val app = f.items.filter { it.type == WppObj.NOTICE_APP }.joinToString("") { String(it.read().sized()) }
        val size = f.item(WppObj.IMAGE_SIZE)?.data?.takeIf { it.size >= 3 }
        val width = size?.get(1)?.toUByte()?.toInt()?.takeIf { it > 0 } ?: ICON_SIZE
        val height = size?.get(2)?.toUByte()?.toInt()?.takeIf { it > 0 } ?: ICON_SIZE
        val image = icon(app, width, height)?.encode(width, height) ?: return null
        return WppFrame.fromWatch(
            WppCmd.NOTICE_APP_GET,
            pieces(WppObj.NOTICE_APP, app.toByteArray()) + WppItem(WppObj.IMAGE_SIZE, byteArrayOf(0, width.toByte(), height.toByte())) +
                pieces(WppObj.IMAGE, image) + WppItem(WppObj.END, ByteArray(0)),
        )
    }

    private fun pieces(type: Int, bytes: ByteArray) = bytes.toList().chunked(PIECE).map { WppItem(type, sized(it.toByteArray())) }

    override suspend fun write(frame: ByteArray) = writing.withLock { link.write(frame) }

    /** Zahodí odpovědi, na které už nikdo nečeká. Volat před každým dalším použitím spojení. */
    fun forgetOld() {
        do { val old = incoming.tryReceive() } while (old.isSuccess)
    }

    /** Čeká, dokud spojení trvá. */
    suspend fun awaitEnd() = reading.join()

    private companion object {
        const val MAX_FRAMES = 2048
        const val PIECE = 64
        const val ICON_SIZE = 34
    }
}
