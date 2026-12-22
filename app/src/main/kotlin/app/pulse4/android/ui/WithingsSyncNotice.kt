package app.pulse4.android.ui

import android.content.Context
import androidx.annotation.StringRes
import app.pulse4.android.R
import app.pulse4.withings.WithingsSyncOutcome

/** Text hlášky po ruční synchronizaci Withings: prostředek a jeho argumenty, nebo doslovný důvod od správce relace. */
internal data class WithingsSyncNotice(
    @StringRes val textRes: Int,
    val args: List<Any> = emptyList(),
    val verbatim: String? = null,
) {
    fun text(ctx: Context): String = verbatim ?: ctx.getString(textRes, *args.toTypedArray())
}

/** Jedna hláška pro každou příčinu; o vypršelé relaci mluví jen výsledky, kde relace opravdu vypršela. */
internal fun withingsSyncNotice(outcome: WithingsSyncOutcome, formatTime: (Long) -> String): WithingsSyncNotice =
    when (outcome) {
        is WithingsSyncOutcome.Imported -> WithingsSyncNotice(
            if (outcome.partial) R.string.withings_sync_imported_partial else R.string.withings_sync_imported,
            listOf(outcome.saved),
        )
        WithingsSyncOutcome.Offline -> WithingsSyncNotice(R.string.withings_sync_offline)
        is WithingsSyncOutcome.RateLimited -> outcome.retryAtMs
            ?.let { WithingsSyncNotice(R.string.withings_sync_rate_limited_until, listOf(formatTime(it))) }
            ?: WithingsSyncNotice(R.string.withings_sync_rate_limited)
        is WithingsSyncOutcome.ServerTrouble -> outcome.retryAtMs
            ?.let { WithingsSyncNotice(R.string.withings_sync_server_until, listOf(formatTime(it))) }
            ?: WithingsSyncNotice(R.string.withings_sync_server)
        is WithingsSyncOutcome.LoginRequired ->
            WithingsSyncNotice(R.string.withings_sync_login_required, verbatim = outcome.reason?.takeIf { it.isNotBlank() })
        is WithingsSyncOutcome.SessionRenewing -> WithingsSyncNotice(
            when (outcome.wait) {
                WithingsSyncOutcome.RenewalWait.PROTECTIVE_PAUSE -> R.string.withings_sync_session_pause
                WithingsSyncOutcome.RenewalWait.PASSWORD_SPACING -> R.string.withings_sync_session_renewing
            },
            listOf(outcome.waitMinutes),
        )
        WithingsSyncOutcome.SessionExpired -> WithingsSyncNotice(R.string.withings_sync_session_expired)
        WithingsSyncOutcome.AccessDenied -> WithingsSyncNotice(R.string.withings_sync_access_denied)
        WithingsSyncOutcome.NotConnected -> WithingsSyncNotice(R.string.withings_sync_not_connected)
        WithingsSyncOutcome.AlreadyRunning -> WithingsSyncNotice(R.string.withings_sync_running)
        WithingsSyncOutcome.NotStarted -> WithingsSyncNotice(R.string.withings_sync_not_started)
    }
