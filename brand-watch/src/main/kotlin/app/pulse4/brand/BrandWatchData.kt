package app.pulse4.brand

import app.pulse4.domain.Activity
import app.pulse4.domain.TrackPoint
import app.pulse4.withings.HcSleep
import java.time.LocalDate

/**
 * Část dat z jednoho čtení, bez závislosti na značce. Čas je v ms UTC. Všechno je nepovinné a nic z toho, co tu chybí,
 * se v aplikaci nemaže.
 *
 * Vzorky ([heartRate] a další) se ukládají jako průměry čtvrthodin, proto musí každá čtvrthodina přijít celá v jediné
 * části: číst od začátku čtvrthodiny (nejlépe dne) a nedělit ji mezi dvě volání.
 */
class BrandWatchData(
    val days: List<BrandDay> = emptyList(),
    /** Celé noci. Den, který tu má spánek, nahradí dřív uložený spánek téhož dne. Pole `origin` se nepoužívá. */
    val sleep: List<HcSleep> = emptyList(),
    val nights: List<BrandNight> = emptyList(),
    val heartRate: List<BrandSample> = emptyList(),
    val spo2: List<BrandSample> = emptyList(),
    val temperature: List<BrandSample> = emptyList(),
    val stress: List<BrandSample> = emptyList(),
    /** Zásoba energie v procentech, obdoba Body Battery. */
    val energy: List<BrandSample> = emptyList(),
    val activities: List<BrandActivity> = emptyList(),
    val batteryPercent: Int? = null,
)

data class BrandSample(val atMs: Long, val value: Double)

/** Součty dne od půlnoci. */
data class BrandDay(
    val date: LocalDate,
    val steps: Int? = null,
    val distanceM: Double? = null,
    val activeKcal: Double? = null,
    /** Celkový výdej i s klidovým. */
    val totalKcal: Double? = null,
)

/** Souhrn noci; [date] je den probuzení. */
data class BrandNight(
    val date: LocalDate,
    val restingHeartRate: Double? = null,
    val hrvMs: Double? = null,
    val respirationPerMin: Double? = null,
    val sleepScore: Double? = null,
)

/**
 * Trénink. `activity.externalId` je stálé číslo u výrobce; `id`, `provider` a `accountId` doplní aplikace.
 * Se souborem [fit] stačí v [activity] začátek, délka a sport: podle nich se hledá dvojí trénink, zbytek se přečte ze
 * souboru. Když soubor přečíst nejde, uloží se souhrn a [track].
 */
class BrandActivity(val activity: Activity, val track: List<TrackPoint> = emptyList(), val fit: ByteArray? = null)
