@file:Suppress("MagicNumber") // čísla údajů a příkazů jsou daná protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Jedno upozornění pro hodinky. */
data class WatchNotification(val id: Long, val appId: String, val title: String, val text: String, val timeMs: Long)

/** Jak daleko se upozornění dostalo. Jestli ho hodinky opravdu ukázaly, vidí jen člověk. */
enum class NotificationOutcome {
    /** Hodinky si vyžádaly a převzaly jeho text. */
    FETCHED,
    /** Ohlášení potvrdily, ale o text si neřekly. */
    ACKNOWLEDGED,
    /** O upozornění od tohoto telefonního klienta nestojí: odběr nezapnuly. Ohlášení pak potvrdí a zahodí. */
    NOT_SUBSCRIBED,
    REFUSED,
    NO_ANSWER,
}

/**
 * Žádost hodinek o obsah upozornění (NOTIFICATION_CONTROL): `příkaz u8 | id u32 | údaje`. Údaj je číslo u8, u textů
 * a rozšíření ještě s největší délkou u16. [fields] drží pořadí žádosti; délka 0 = bez omezení.
 */
internal data class NotificationQuery(val command: Int, val id: Long, val fields: List<Pair<Int, Int>>) {
    /** Obsah odpovědi: `příkaz u8 | id u32 | (údaj u8, délka u16, text)*`; délka zprávy patří na konec. */
    fun answer(n: WatchNotification, zone: ZoneId): ByteArray {
        val out = LeWriter().u8(command).u32(id)
        for ((field, max) in fields.sortedBy { it.first == MESSAGE_SIZE }) {
            val value = when (field) {
                APP -> n.appId.toByteArray()
                TITLE -> cut(n.title, max)
                MESSAGE -> cut(n.text, max)
                MESSAGE_SIZE -> n.text.length.toString().toByteArray()
                DATE -> DATE_FORMAT.format(Instant.ofEpochMilli(n.timeMs).atZone(zone)).toByteArray()
                ACTIONS -> ByteArray(4) // žádná tlačítka
                else -> ByteArray(0)
            }
            out.u8(field).u16(value.size).bytes(value)
        }
        return out.toByteArray()
    }

    companion object {
        const val GET_CONTENT = 0
        private const val APP = 0
        private const val TITLE = 1
        private const val SUBTITLE = 2
        private const val MESSAGE = 3
        private const val MESSAGE_SIZE = 4
        private const val DATE = 5
        private const val ACTIONS = 127
        /** Údaj neznámého významu, který si fenix 7 žádá s délkou 0; odpovídá se prázdně. */
        private const val UNKNOWN_129 = 129
        private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

        fun parse(msg: GfdiMessage): NotificationQuery {
            val r = msg.reader()
            val command = r.u8()
            val id = r.u32()
            val fields = ArrayList<Pair<Int, Int>>()
            while (command == GET_CONTENT && r.remaining > 0) {
                val field = r.u8()
                val max = if (field in setOf(TITLE, SUBTITLE, MESSAGE, ACTIONS, UNKNOWN_129)) r.u16() else 0
                if (field == ACTIONS) r.u8()
                fields += field to max
            }
            return NotificationQuery(command, id, fields)
        }

        /** Zkrátí text na nejvýš [max] bajtů, vždy na hranici znaku. */
        private fun cut(text: String, max: Int): ByteArray {
            var end = text.length
            while (max > 0 && text.substring(0, end).toByteArray().size > max) end = text.offsetByCodePoints(end, -1)
            return text.substring(0, end).toByteArray()
        }
    }
}

/** Pošle upozornění otevřenou relací, která hlásí schopnost [HostCapabilities.GNCS], a obslouží dotazy hodinek na jeho obsah. */
class NotificationSender(
    private val session: GfdiSession,
    private val recorder: TrafficRecorder = TrafficRecorder.None,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** @param insist když hodinky odběr samy nezapnou, nabídnout jim ho a upozornění poslat i tak; jinak se nepošle nic. */
    suspend fun send(n: WatchNotification, insist: Boolean = false): NotificationOutcome {
        // Hodinky nejdřív pošlou odběr vypnutý a zapnou ho hned po odpovědi telefonu (záznam relací Garmin Connect).
        var wanted = subscribed()
        if (!wanted && insist) {
            session.offerNotifications()
            wanted = subscribed()
        }
        recorder.note("Upozornění: odběr hodinkami ${if (wanted) "zapnutý" else "nezapnutý"}")
        if (!wanted && !insist) return NotificationOutcome.NOT_SUBSCRIBED
        session.send(GfdiMessage(GfdiId.NOTIFICATION_UPDATE, LeWriter().u8(ADD).u8(FLAGS).u8(CATEGORY_OTHER).u8(1).u32(n.id).u8(0).toByteArray()))
        return when (answerTo(GfdiId.NOTIFICATION_UPDATE)?.ack) {
            null -> NotificationOutcome.NO_ANSWER
            false -> NotificationOutcome.REFUSED
            true -> when {
                serve(n) -> NotificationOutcome.FETCHED
                wanted -> NotificationOutcome.ACKNOWLEDGED
                else -> NotificationOutcome.NOT_SUBSCRIBED
            }
        }
    }

    private suspend fun subscribed() = withTimeoutOrNull(SUBSCRIBE_MS) { while (!session.notificationsWanted) delay(POLL_MS) } != null

    /** Odpovídá na dotazy, dokud chodí. @return převzaly hodinky aspoň jednou obsah? */
    private suspend fun serve(n: WatchNotification): Boolean {
        var fetched = false
        while (true) {
            // Nejdřív si řeknou o náhled, celý text až po otevření upozornění na hodinkách.
            val query = session.expectOrNull(if (fetched) NEXT_QUERY_MS else FIRST_QUERY_MS) { it.id == GfdiId.NOTIFICATION_CONTROL } ?: break
            if (reply(NotificationQuery.parse(query), n)) fetched = true
        }
        return fetched
    }

    /** @return převzaly hodinky celý obsah? */
    private suspend fun reply(query: NotificationQuery, n: WatchNotification): Boolean {
        session.send(GfdiResponse.ack(GfdiId.NOTIFICATION_CONTROL, ByteArray(2)).toMessage())
        if (query.command != NotificationQuery.GET_CONTENT || query.id != n.id) return false
        val data = query.answer(n, zone)
        return data.indices.step(CHUNK).all { from ->
            val to = minOf(data.size, from + CHUNK)
            val head = LeWriter().u16(data.size).u16(GarminCrc.of(data, 0, to)).u16(from)
            session.send(GfdiMessage(GfdiId.NOTIFICATION_DATA, head.bytes(data.copyOfRange(from, to)).toByteArray()))
            answerTo(GfdiId.NOTIFICATION_DATA)?.let { it.ack && it.extra.firstOrNull()?.toInt() == 0 } ?: false
        }
    }

    private suspend fun answerTo(id: Int): GfdiResponse? =
        session.expectOrNull(ANSWER_MS) { it.id == GfdiId.RESPONSE && GfdiResponse.parse(it).requestId == id }?.let(GfdiResponse::parse)

    private companion object {
        const val ADD = 0
        /** Zobrazit hned (bit 1) a nabídnout jen zavření (bit 4). */
        const val FLAGS = 0x12
        const val CATEGORY_OTHER = 0
        const val CHUNK = 300
        const val POLL_MS = 100L
        const val SUBSCRIBE_MS = 5_000L
        const val ANSWER_MS = 5_000L
        const val FIRST_QUERY_MS = 10_000L
        const val NEXT_QUERY_MS = 15_000L
    }
}
