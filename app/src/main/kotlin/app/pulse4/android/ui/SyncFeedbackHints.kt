package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.CircleSyncSummary
import app.pulse4.domain.tr

/**
 * Dovětek k výsledku ruční synchronizace, když je internetový uzel připojený, ale zprávy zůstaly v telefonu,
 * protože chybí schránka (propagation uzel): bez ní se doručuje jen přímo, tedy když je příjemce online.
 * Prázdný řetězec = není co dodat.
 */
internal fun directDeliveryHint(res: CircleSyncSummary, mode: NetworkMode): String = when {
    mode == NetworkMode.LOCAL_ONLY || !res.gatewayOnline || res.propagationConfigured || res.pendingLocal == 0 -> ""
    res.tooLargeForDirect > 0 ->
        tr(
            " (${res.tooLargeForDirect}× příliš velké na přímé doručení bez potvrzeného spojení: nastavte schránku",
            " (${res.tooLargeForDirect}× too large for direct delivery without a confirmed connection: set a mailbox",
        ) +
            tr(", nebo aktualizujte aplikaci u příjemce)", ", or update the recipient's app)")
    res.sent == 0 && res.localPeersCount == 0 ->
        tr(" (příjemce teď není online; bez schránky se doručí, až se připojí)", " (the recipient is not online now; without a mailbox it is delivered when they connect)")
    else -> ""
}
