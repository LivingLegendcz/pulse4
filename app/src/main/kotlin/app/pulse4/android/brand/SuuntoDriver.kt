package app.pulse4.android.brand

import android.content.Context
import app.pulse4.android.ble.SuuntoWatchLink
import app.pulse4.brand.BrandConnect
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandLink
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandRead
import app.pulse4.brand.BrandSource
import app.pulse4.brand.SourceBrand
import app.pulse4.suunto.ble.SuuntoBrandRead

/** Hodinky Suunto přímo přes Bluetooth. Párují se až při prvním čtení, kód na displeji opíše uživatel. */
internal class SuuntoDriver(private val context: Context) : BrandDriver {
    override val brand = SourceBrand.SUUNTO
    override val link = BrandLink.BLUETOOTH

    /** Kvůli spánku si hodinky při každém čtení zapisují soubor, proto ne častěji než po hodině. */
    override val spacingMs = 3_600_000L

    override suspend fun connect(how: BrandConnect): BrandSource? =
        how.choose(SuuntoWatchLink.find(context).ifEmpty { throw BrandException(BrandProblem.NOT_FOUND, "no Suunto watch in range") })

    override suspend fun read(source: BrandSource, how: BrandRead) =
        SuuntoWatchLink.read(context, source.id, how.interactive) { transport, listen -> SuuntoBrandRead(how).read(transport, listen) }
}
