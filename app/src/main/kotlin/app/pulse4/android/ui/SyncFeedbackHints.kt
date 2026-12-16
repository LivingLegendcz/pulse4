package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.CircleSyncSummary

/**
 * Dovětek k výsledku ruční synchronizace, když je internetový uzel připojený, ale zprávy zůstaly v telefonu,
 * protože chybí schránka (propagation uzel): bez ní se doručuje jen přímo, tedy když je příjemce online.
 * Prázdný řetězec = není co dodat.
 */
internal fun directDeliveryHint(res: CircleSyncSummary, mode: NetworkMode): String = when {
    mode == NetworkMode.LOCAL_ONLY || !res.gatewayOnline || res.propagationConfigured || res.pendingLocal == 0 -> ""
    res.tooLargeForDirect > 0 ->
        " (${res.tooLargeForDirect}× příliš velké na přímé doručení bez potvrzeného spojení: nastavte schránku " +
            "(propagation uzel), nebo aktualizujte aplikaci u příjemce)"
    res.sent == 0 && res.localPeersCount == 0 ->
        " (příjemce teď není online; bez schránky (propagation uzlu) se doručí, až se připojí)"
    else -> ""
}
