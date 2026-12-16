package app.pulse4.withings

import app.pulse4.provider.AreaResult
import app.pulse4.provider.AreaState
import app.pulse4.provider.ProviderError
import app.pulse4.provider.RetryAction
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the user is told after a manual Withings sync: the real cause, never a generic "session expired" or "done". */
class WithingsSyncOutcomeTest {
    private val now = 1_000_000_000L

    private fun outcome(
        result: AreaResult?,
        area: AreaState = AreaState(),
        renewal: WithingsRenewalState = WithingsRenewalState(),
        running: Boolean = false,
    ) = WithingsSyncOutcomes.of(result, area, renewal, running, now)

    @Test
    fun `an unreachable server is offline and not an expired session`() {
        assertEquals(WithingsSyncOutcome.Offline, outcome(AreaResult.NeedsUser(RetryAction.ShowNetworkUnavailable)))
        // ... even while the renewal ladder happens to be cooling down
        assertEquals(
            WithingsSyncOutcome.Offline,
            outcome(AreaResult.NeedsUser(RetryAction.ShowNetworkUnavailable), renewal = WithingsRenewalState(reauthCooldownUntilMs = now + 60_000L)),
        )
    }

    @Test
    fun `a deferred run names the cause and the time of the next attempt`() {
        assertEquals(
            WithingsSyncOutcome.RateLimited(now + 30_000L),
            outcome(AreaResult.Deferred(now + 30_000L), AreaState(lastError = "RateLimited", retryNotBeforeMs = now + 30_000L)),
        )
        assertEquals(
            WithingsSyncOutcome.ServerTrouble(now + 30_000L),
            outcome(AreaResult.Deferred(now + 30_000L), AreaState(lastError = "Server", retryNotBeforeMs = now + 30_000L)),
        )
    }

    @Test
    fun `a run skipped inside the waiting time is not reported as done`() {
        assertEquals(
            WithingsSyncOutcome.RateLimited(now + 3_600_000L),
            outcome(AreaResult.Skipped, AreaState(lastError = "RateLimited", retryNotBeforeMs = now + 3_600_000L)),
        )
        assertEquals(
            WithingsSyncOutcome.ServerTrouble(now + 20_000L),
            outcome(AreaResult.Skipped, AreaState(lastError = "Timeout", retryNotBeforeMs = now + 20_000L)),
        )
    }

    @Test
    fun `an expired session says how the renewal stands`() {
        val expired = AreaResult.NeedsUser(RetryAction.NeedNewApiKey)
        assertEquals(WithingsSyncOutcome.SessionExpired, outcome(expired))
        assertEquals(WithingsSyncOutcome.SessionExpired, outcome(AreaResult.Failed(ProviderError.Unauthorized())))
        assertEquals(
            WithingsSyncOutcome.LoginRequired("Withings chce kód"),
            outcome(expired, renewal = WithingsRenewalState(pausedMessage = "Withings chce kód", reauthCooldownUntilMs = now + 1)),
        )
        assertEquals(
            WithingsSyncOutcome.SessionRenewing(15, WithingsSyncOutcome.RenewalWait.PROTECTIVE_PAUSE),
            outcome(expired, renewal = WithingsRenewalState(reauthCooldownUntilMs = now + 14 * 60_000L + 1, passwordCooldownUntilMs = now + 3_600_000L)),
        )
        assertEquals(
            WithingsSyncOutcome.SessionRenewing(60, WithingsSyncOutcome.RenewalWait.PASSWORD_SPACING),
            outcome(expired, renewal = WithingsRenewalState(passwordCooldownUntilMs = now + 3_600_000L)),
        )
    }

    @Test
    fun `a successful import mentions areas that were not downloaded`() {
        assertEquals(WithingsSyncOutcome.Imported(3, partial = false), outcome(AreaResult.Success(3)))
        assertEquals(
            WithingsSyncOutcome.Imported(3, partial = true),
            outcome(AreaResult.Success(3), AreaState(lastError = "Partial:SLEEP=Server")),
        )
    }

    @Test
    fun `an import that did not start says why`() {
        assertEquals(WithingsSyncOutcome.AlreadyRunning, outcome(null, running = true))
        assertEquals(WithingsSyncOutcome.LoginRequired("pauza"), outcome(null, renewal = WithingsRenewalState(pausedMessage = "pauza")))
        assertEquals(WithingsSyncOutcome.NotStarted, outcome(null))
        assertEquals(WithingsSyncOutcome.AccessDenied, outcome(AreaResult.NeedsUser(RetryAction.ShowForbidden)))
        assertEquals(WithingsSyncOutcome.NotConnected, outcome(AreaResult.NeedsUser(RetryAction.ShowNotConfigured)))
    }
}
