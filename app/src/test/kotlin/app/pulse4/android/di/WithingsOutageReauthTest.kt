package app.pulse4.android.di

import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.withings.WithingsExtendResult
import app.pulse4.withings.WithingsExtendedSession
import app.pulse4.withings.WithingsWebClient
import app.pulse4.withings.WithingsWebSession
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An outage, a rate limit or an error page of Withings is not a failed login: it must not ask the user to log in by
 * hand, must not throw away the stored password and must not post the password again and again.
 */
class WithingsOutageReauthTest {

    private class Store : WithingsAuthStateStore {
        private val map = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
        override fun delete(key: String) { map.remove(key) }
    }

    /** scalews.withings.com answering every request with the same body. */
    private fun scalews(body: String, code: Int = 200) = object : HttpGateway {
        override fun get(url: String, headers: Map<String, String>): HttpResponse = HttpResponse(code, emptyMap(), body)
        override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
            HttpResponse(code, emptyMap(), body)
    }

    /** account.withings.com accepts the stored SSO cookies and redirects to the logged-in web app. */
    private fun authWithWorkingSso(scalews: HttpGateway) = WithingsDirectAuth(
        webClient = WithingsWebClient(scalews),
        loadPersistedCookies = { """[{"name":"w_uuid","value":"device-1","domain":"withings.com"}]""" },
        clientCustomizer = { b ->
            b.addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req.newBuilder().url("https://app.withings.com/").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html></html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
        },
    )

    private fun silentSsoError(scalews: HttpGateway): WithingsLoginResult.Error =
        authWithWorkingSso(scalews).trySilentSsoRefresh() as WithingsLoginResult.Error

    // ---------------- classification of the profile request after an accepted login ----------------

    @Test
    fun `unreachable scalews after a successful SSO redirect is a network failure`() {
        val unreachable = object : HttpGateway {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = throw java.io.IOException("timeout")
            override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse =
                throw java.io.IOException("timeout")
        }
        val err = silentSsoError(unreachable)
        assertEquals("message=\"${err.message}\"", WithingsAuthFailureKind.NETWORK, err.kind)
        assertTrue("the login host accepted the cookies", err.loginAccepted)
    }

    @Test
    fun `rate-limited scalews after a successful SSO redirect is a rate limit`() {
        // Withings "Too Many Requests" envelope (status 601)
        val err = silentSsoError(scalews("""{"status":601,"error":"Too Many Requests"}"""))
        assertEquals("message=\"${err.message}\"", WithingsAuthFailureKind.RATE_LIMITED, err.kind)
        assertTrue(err.loginAccepted)
    }

    @Test
    fun `an error page from scalews after a successful SSO redirect is a server failure`() {
        val err = silentSsoError(scalews("<html><body>503 Service Unavailable</body></html>", code = 503))
        assertEquals("message=\"${err.message}\"", WithingsAuthFailureKind.NETWORK, err.kind)
        assertTrue(err.loginAccepted)
    }

    @Test
    fun `scalews refusing the renewed session is still a failed re-authentication`() {
        val err = silentSsoError(scalews("""{"status":401,"error":"Invalid session"}"""))
        assertEquals("message=\"${err.message}\"", WithingsAuthFailureKind.OTHER, err.kind)
        assertFalse(err.loginAccepted)
    }

    // ---------------- coordinator: a session that was never shown dead ----------------

    private class Harness(
        val store: Store = Store(),
        var now: Long = 100_000_000L,
        var extend: () -> WithingsExtendResult = { WithingsExtendResult.TransientError("HTTP 503") },
        var sso: () -> WithingsLoginResult = {
            WithingsLoginResult.Error("Tiché SSO obnovení nevyústilo v aktivní relaci.", WithingsAuthFailureKind.OTHER)
        },
        var login: () -> WithingsLoginResult = { error("no stored password") },
        var cookies: Boolean = true,
    ) {
        var session: WithingsWebSession? = WithingsWebSession(
            cookies = "session_key=still-valid", sessionToken = "t", primaryUserId = 1L, primaryUserName = "T", lastExtendedMs = 1L,
        )
        val prompts = mutableListOf<String>()
        var ssoCalls = 0
        var loginCalls = 0
        val coord = WithingsSessionCoordinator(
            store = store,
            nowMs = { now },
            isDirectEnabled = { true },
            loadSession = { session },
            saveSession = { session = it },
            extendSession = { _, _ -> extend() },
            hasUsableCookies = { cookies },
            trySilentSsoRefresh = { ssoCalls++; sso() },
            loginPassword = { _, _ -> loginCalls++; login() },
            onSilentRefreshOk = { _, _ -> },
            onAuthPaused = { reason, _ -> prompts += reason },
        )

        init {
            store.putString(WithingsSessionCoordinator.KEY_EMAIL, "u@example.com") // no stored password (default)
        }

        fun withPassword(): Harness {
            store.putString(WithingsSessionCoordinator.KEY_PASSWORD, "pw")
            return this
        }

        /** Keepalive ticks (service / worker / app start) every 10 minutes. */
        fun keepaliveTicks(count: Int) = repeat(count) {
            coord.renewSession()
            now += 10 * 60_000L
        }

        fun scalewsIsBack() {
            extend = { WithingsExtendResult.Success(WithingsExtendedSession("t", "session_key=still-valid")) }
            now += 60 * 60_000L
        }
    }

    @Test
    fun `a two-hour scalews outage does not latch a manual-login pause for a user without a stored password`() {
        // Whatever the silent SSO reports while scalews is down (here the unclassified failure the old code produced).
        val h = Harness()

        h.keepaliveTicks(14) // 2 h 10 min outage

        // The outage is over; the session cookie was valid the whole time.
        h.scalewsIsBack()
        val renewed = h.coord.renewSession()

        assertFalse(
            "hard pause latched by a transient outage: reason=${h.coord.pausedReason()}, msg=${h.coord.pausedMessage()}",
            h.coord.isAutoReloginPaused(),
        )
        assertTrue("the still-valid session must be extended again once scalews is back", renewed)
        assertTrue("user was prompted: ${h.prompts}", h.prompts.isEmpty())
        assertEquals("a working keepalive clears the soft failure count", 0, h.coord.reauthFailures())
    }

    @Test
    fun `an outage reported as a network failure by the silent SSO never counts as a failed attempt`() {
        val h = Harness(sso = {
            WithingsLoginResult.Error("scalews down", WithingsAuthFailureKind.NETWORK, loginAccepted = true)
        })

        h.keepaliveTicks(14)

        assertEquals(0, h.coord.reauthFailures())
        assertFalse(h.coord.isAutoReloginPaused())
        assertTrue(h.prompts.isEmpty())
    }

    @Test
    fun `without SSO cookies and without a password an outage still does not ask the user to log in`() {
        val h = Harness(cookies = false)

        h.keepaliveTicks(14)

        assertFalse("reason=${h.coord.pausedReason()}", h.coord.isAutoReloginPaused())
        assertTrue("user was prompted: ${h.prompts}", h.prompts.isEmpty())
        assertEquals(0, h.ssoCalls + h.loginCalls)
        h.scalewsIsBack()
        assertTrue(h.coord.renewSession())
    }

    @Test
    fun `a session shown dead without any silent way to renew it still asks the user at once`() {
        val h = Harness(extend = { WithingsExtendResult.Unauthorized }, cookies = false)

        assertFalse(h.coord.renewSession())

        assertEquals(WithingsSessionCoordinator.REASON_AUTH_ERROR, h.coord.pausedReason())
        assertEquals(WithingsSessionCoordinator.MSG_NO_PASSWORD, h.coord.pausedMessage())
    }

    // ---------------- stored password during an outage ----------------

    @Test
    fun `a password accepted while scalews is down is not posted again at every backoff step`() {
        val h = Harness(login = {
            WithingsLoginResult.Error("scalews down", WithingsAuthFailureKind.NETWORK, loginAccepted = true)
        }).withPassword()

        h.keepaliveTicks(14) // SSO cookies are dead (OTHER), so the stored password is the only rung

        assertEquals("one password login per spacing window", 1, h.loginCalls)
        assertEquals("pw", h.store.getString(WithingsSessionCoordinator.KEY_PASSWORD))
        assertFalse(h.coord.isAutoReloginPaused())
        assertTrue(h.coord.passwordCooldownUntilMs() > h.now)
    }

    @Test
    fun `a scalews rate limit after an accepted login only spaces the attempts and never locks renewal`() {
        val h = Harness(
            extend = { WithingsExtendResult.Unauthorized },
            sso = { WithingsLoginResult.Error("limited", WithingsAuthFailureKind.RATE_LIMITED, loginAccepted = true) },
        )

        repeat(4) {
            assertFalse(h.coord.renewSession())
            h.now = h.coord.reauthCooldownUntilMs() + 1
        }

        assertEquals("every attempt was a real one, spaced by the cooldown", 4, h.ssoCalls)
        assertFalse("reason=${h.coord.pausedReason()}", h.coord.isAutoReloginPaused())
        assertTrue(h.prompts.isEmpty())
    }

    @Test
    fun `a manual login accepted while scalews is rate limited does not stop background renewal`() {
        val h = Harness()
        h.session = null

        h.coord.recordManualAuthResult(
            WithingsLoginResult.Error("limited", WithingsAuthFailureKind.RATE_LIMITED, loginAccepted = true),
        )

        assertFalse(h.coord.isAutoReloginPaused())
        assertTrue("background attempts wait for the limit to pass", h.coord.reauthCooldownUntilMs() > h.now)
    }

    // ---------------- error pages on the password step ----------------

    private fun passwordStep(statusCode: Int, body: String) = WithingsDirectAuth.classifyPasswordLoginResponse(
        statusCode = statusCode,
        finalUrl = "https://account.withings.com/new_workflow/password_check?r=x",
        bodyText = body,
        email = "u@example.com",
    ) as WithingsLoginResult.Error

    // In the background path INVALID_CREDENTIALS deletes the stored password and latches a hard pause, so a
    // server-side error page must never be classified that way.
    @Test
    fun `a 503 error page with an alert on the password step is not a rejected password`() {
        val err = passwordStep(503, "<html><div class=\"alert alert-danger\">An unexpected error occurred.</div></html>")
        assertEquals("message=\"${err.message}\"", WithingsAuthFailureKind.NETWORK, err.kind)
    }

    @Test
    fun `a 503 error page that says try again later is a server failure and not an account lockout`() {
        val err = passwordStep(503, "<html><div class=\"alert alert-danger\">Please try again later.</div></html>")
        assertEquals("message=\"${err.message}\"", WithingsAuthFailureKind.NETWORK, err.kind)
    }

    @Test
    fun `only a known wrong-password answer is a certain rejection`() {
        val known = passwordStep(200, "<div class=\"alert alert-danger\"><li>Wrong username or password</li></div>")
        assertEquals(WithingsAuthFailureKind.INVALID_CREDENTIALS, known.kind)
        assertFalse(known.guessed)

        val unknown = passwordStep(200, "<div class=\"alert alert-danger\">An unexpected error occurred.</div>")
        assertEquals(WithingsAuthFailureKind.INVALID_CREDENTIALS, unknown.kind)
        assertTrue("an unrecognised alert is only a guess", unknown.guessed)
    }

    @Test
    fun `an unrecognised error on the password page asks for a manual login but keeps the stored password`() {
        val h = Harness(
            extend = { WithingsExtendResult.Unauthorized },
            login = { WithingsLoginResult.Error("?", WithingsAuthFailureKind.INVALID_CREDENTIALS, guessed = true) },
        ).withPassword()

        assertFalse(h.coord.renewSession())

        assertEquals(WithingsSessionCoordinator.REASON_INVALID_CREDENTIALS, h.coord.pausedReason())
        assertEquals(WithingsSessionCoordinator.MSG_FALLBACK_UNCLEAR, h.coord.pausedMessage())
        assertEquals("pw", h.store.getString(WithingsSessionCoordinator.KEY_PASSWORD))

        // The same guess from a manual attempt with the stored password does not delete it either.
        h.coord.recordManualAuthResult(
            WithingsLoginResult.Error("?", WithingsAuthFailureKind.INVALID_CREDENTIALS, guessed = true),
            attemptedPassword = "pw",
        )
        assertEquals("pw", h.store.getString(WithingsSessionCoordinator.KEY_PASSWORD))
    }

    @Test
    fun `a certain rejection of the stored password still deletes it`() {
        val h = Harness(
            extend = { WithingsExtendResult.Unauthorized },
            login = { WithingsLoginResult.Error("bad", WithingsAuthFailureKind.INVALID_CREDENTIALS) },
        ).withPassword()

        assertFalse(h.coord.renewSession())

        assertEquals(WithingsSessionCoordinator.MSG_FALLBACK_INVALID, h.coord.pausedMessage())
        assertNull(h.store.getString(WithingsSessionCoordinator.KEY_PASSWORD))
    }
}
