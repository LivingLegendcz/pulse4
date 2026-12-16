package app.pulse4.ui

/**
 * Jediná škála viscerálního tuku v aplikaci: zařazení výrobce. Withings udává index 0–20 a hodnoty 0 až 5 včetně
 * označuje jako normální, 5,1–20 jako vysoké (podpora Withings, „Visceral fat“). Withings je jediný zdroj této metriky.
 */
object VisceralFatScale {
    const val NORMAL_MAX = 5.0
    const val INDEX_MAX = 20.0

    fun isNormal(index: Double): Boolean = index <= NORMAL_MAX
}
