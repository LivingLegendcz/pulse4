package app.pulse4.android.brand

import android.content.Context
import app.pulse4.android.brand.polar.PolarDriver
import app.pulse4.android.brand.polar.SdkPolarLink
import app.pulse4.android.di.ServiceLocator
import app.pulse4.brand.BrandDriver
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import kotlinx.coroutines.sync.Mutex

/** Hodinky dalších značek. Nová značka přidá ovladač do [drivers] a svou kartu dostane v Nastavení sama. */
class BrandSources internal constructor(context: Context, sl: ServiceLocator, drivers: List<BrandDriver> = drivers(context)) {
    /** Společný zámek: telefon i oznámení služby zvládají jedno dlouhé čtení naráz. */
    private val lock = Mutex()
    val all: List<BrandSourceService> = drivers.map { BrandSourceService(context, sl, it, lock) }

    fun of(brand: SourceBrand): BrandSourceService? = all.firstOrNull { it.brand == brand }

    suspend fun syncOnOpen() = all.forEach { s ->
        runCatchingCancellable { s.syncScheduled() }.onFailure { PLog.w("BrandSources", it) { "${s.brand} sync on open failed" } }
    }

    /** Zapomene přidané hodinky i účty; načtené hodnoty nechá být. */
    fun forgetAll() = all.forEach { it.forget() }

    companion object {
        /** Složka s pamětí ovladačů, mimo zálohy. */
        const val DIR = "brand-watch"

        private fun drivers(context: Context): List<BrandDriver> =
            listOf(PolarDriver(SdkPolarLink(context)), corosDriver(context), SuuntoDriver(context))
    }
}
