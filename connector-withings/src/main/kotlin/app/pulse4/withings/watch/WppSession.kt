package app.pulse4.withings.watch

import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull

/** Spojení s hodinkami; části zpráv chodí do [incoming], [write] odešle celou zprávu. */
interface WppLink {
    val incoming: ReceiveChannel<ByteArray>
    suspend fun write(frame: ByteArray)
}

open class WppException(message: String) : RuntimeException(message)

/** Hodinky příkaz odmítly. */
class WppRejectedException(command: Int, val code: Int) : WppException("command $command refused, code $code")

/** Hodinky nepřijaly klíč: je z jiných hodinek, nebo se hodinky mezitím přidaly do aplikace Withings znovu. */
class WppWrongKeyException(code: Int) : WppException("key refused, code $code")

/** Žádosti a odpovědi nad [WppLink] a přihlášení klíčem. */
class WppSession(private val link: WppLink, private val timeoutMs: Long = REPLY_TIMEOUT_MS) {
    private val assembler = WppAssembler()
    private val frames = ArrayDeque<WppFrame>()

    private suspend fun send(frame: WppFrame) = link.write(frame.encode())

    private suspend fun next(): WppFrame {
        while (frames.isEmpty()) frames += assembler.feed(link.incoming.receive())
        return frames.removeFirst()
    }

    /** Odpověď [cmd] na příkaz [sent]. Nesouvisející zprávy se přeskočí, žádost hodinek o synchronizaci se potvrdí. */
    private suspend fun reply(cmd: Int, sent: Int = cmd): WppFrame = withTimeoutOrNull(timeoutMs) {
        var answer: WppFrame? = null
        while (answer == null) {
            val f = next()
            when {
                f.channel == 1 && f.cmd == WppCmd.SYNC_REQUEST -> send(WppFrame.fromWatch(WppCmd.SYNC_REQUEST))
                f.channel != 0 -> Unit
                f.cmd == cmd -> answer = f
                f.cmd == WppCmd.ERROR -> f.item(WppObj.CMD_ERROR)?.read()?.takeIf { it.u16() == sent }?.let { throw WppRejectedException(sent, it.int) }
            }
        }
        answer
    } ?: throw WppException("no reply to $sent within $timeoutMs ms")

    suspend fun request(cmd: Int, vararg items: WppItem): WppFrame {
        send(WppFrame(cmd, items.toList()))
        return reply(cmd)
    }

    /** Žádost, na kterou hodinky odpoví řadou zpráv; poslední nese značku konce. */
    suspend fun requestAll(cmd: Int, vararg items: WppItem): List<WppFrame> {
        send(WppFrame(cmd, items.toList()))
        val out = ArrayList<WppFrame>()
        do out += reply(cmd) while (out.last().item(WppObj.END) == null)
        return out
    }

    /** Přihlásí se klíčem [secret] a vrátí jméno hodinek. Klíč sám se neposílá, jen otisk s náhodnou výzvou hodinek. */
    suspend fun authenticate(secret: String): String {
        val probe = ByteBuffer.allocate(PROBE_SIZE).put(1).put(1).putInt(APP_VERSION).array()
        send(WppFrame(WppCmd.PROBE, listOf(WppItem(WppObj.APP_PROBE, probe), WppItem(WppObj.APP_FEATURES, FEATURES))))
        val asked = reply(WppCmd.CHALLENGE, sent = WppCmd.PROBE).item(WppObj.CHALLENGE)?.read() ?: throw WppException("no challenge")
        val mac = asked.sized()
        val challenge = asked.sized()
        val ours = ByteArray(CHALLENGE_SIZE).also { SecureRandom().nextBytes(it) }
        send(
            WppFrame(
                WppCmd.CHALLENGE,
                listOf(
                    WppItem(WppObj.CHALLENGE_ANSWER, sized(sha1(challenge + mac + secret.toByteArray()))),
                    WppItem(WppObj.CHALLENGE, sized(mac) + sized(ours)),
                ),
            ),
        )
        val accepted = try {
            reply(WppCmd.PROBE, sent = WppCmd.CHALLENGE)
        } catch (@Suppress("SwallowedException") e: WppRejectedException) {
            throw WppWrongKeyException(e.code)
        }
        val name = accepted.item(WppObj.PROBE_REPLY)?.read()?.let { it.int; String(it.sized()) }.orEmpty()
        request(WppCmd.INITIAL_CONNECT)
        return name
    }

    /** Řádný konec synchronizace. */
    suspend fun finish() {
        request(WppCmd.SYNC_OK)
    }

    private companion object {
        const val REPLY_TIMEOUT_MS = 20_000L
        const val PROBE_SIZE = 6
        const val CHALLENGE_SIZE = 16

        /** Verze aplikace a schopnosti, které hodinky znají z aplikace Withings. */
        const val APP_VERSION = 202_611_020
        val FEATURES = byteArrayOf(0x00, 0x25)
    }
}
