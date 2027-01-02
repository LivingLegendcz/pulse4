package app.pulse4.coros

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Návrat z prohlížeče na adresu v tomto telefonu (RFC 8252, oddíl 7.3), tak jak to dělá i oficiální nástroj Corosu.
 * Poslouchá jen na 127.0.0.1 a jen do konce přihlášení. Cizí dotaz nevadí: bez správného `state` se nepřijme.
 */
class CorosCallback : Closeable {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val server = try {
        ServerSocket(PORT, BACKLOG, loopback)
    } catch (_: IOException) {
        ServerSocket(0, BACKLOG, loopback) // port drží jiná aplikace
    }
    val redirectUri: String = "http://127.0.0.1:${server.localPort}$PATH"

    /** Počká na návrat k přihlášení [login] a prohlížeči ukáže [page] (celé HTML). Zrušení čekání zavře i port. */
    suspend fun await(login: CorosLogin, page: String): String = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { close() }
        thread(name = "coros-callback", isDaemon = true) {
            try {
                var answer: String? = null
                while (answer == null) answer = server.accept().use { serve(it, login, page) }
                waiting.resume(answer)
            } catch (e: SocketException) {
                if (waiting.isActive) waiting.resumeWithException(e)
            }
        }
    }

    @Suppress("StringShouldBeRawString") // hlavička HTTP
    private fun serve(socket: Socket, login: CorosLogin, page: String): String? = try {
        socket.soTimeout = READ_TIMEOUT_MS
        val line = readLine(socket)
        val target = line.split(' ').takeIf { it.size >= 2 && it[0] == "GET" }?.get(1)
        val url = target?.takeIf { it.startsWith("$PATH?") }?.let { redirectUri + it.removePrefix(PATH) }
        val ours = url?.takeIf { CorosAuth.query(it)["state"] == login.state }
        val body = (if (ours != null) page else "").toByteArray()
        val head = "HTTP/1.1 ${if (ours != null) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(head.toByteArray() + body); flush() }
        ours
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }

    private fun readLine(socket: Socket): String {
        val out = StringBuilder()
        val input = socket.getInputStream()
        while (out.length < MAX_LINE) {
            val c = input.read()
            if (c == -1 || c == '\n'.code) break
            out.append(c.toChar())
        }
        return out.trim().toString()
    }

    override fun close() = server.close()

    private companion object {
        const val PORT = 43127
        const val PATH = "/callback"
        const val BACKLOG = 4
        const val READ_TIMEOUT_MS = 5_000
        const val MAX_LINE = 8_192
    }
}
