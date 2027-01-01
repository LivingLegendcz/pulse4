package app.pulse4.analytics

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal const val HOUR_MS = 3_600_000L
internal const val DAY_MS = 24 * HOUR_MS

/** Co dnes dává smysl; seřazeno od nejlehčího, aby šlo stropy skládat přes `minOf`. */
enum class TrainingLevel { REST, LIGHT, REGULAR, HARD }

/**
 * Návrh na dnešní trénink z poslední aktivity, času od ní a stavu po noci. Obecné vodítko, ne lékařská rada ani
 * tréninkový plán.
 *
 * Každé pravidlo dává strop a platí nejnižší z nich:
 * - **Čas od náročné aktivity.** Stanley, Peake & Buchheit 2013 (Sports Med 43:1259): autonomní nervový systém se
 *   zotavuje do 24 h po lehké, 24–48 h po prahové a nejméně 48 h po velmi náročné zátěži. Proto je po náročné aktivitě
 *   [HARD_RECOVERY_H] h jen lehký pohyb, po střední [MODERATE_RECOVERY_H] h lehký a do [HARD_RECOVERY_H] h běžný.
 *   Rozhoduje aktivita, která strop drží nejdéle, ne nutně ta poslední.
 * - **Stav po noci.** Den pod normálem = lehce nebo volno. Tak postupovaly studie s tréninkem podle HRV (Kiviniemi et
 *   al. 2007; přehled Granero-Gallegos et al. 2020). Vychází z [Readiness] a karty „Váš den“, nic se nehodnotí podruhé.
 *   Jedna zřetelně horší hodnota (spánek, tři poslední noci, HRV, klidový tep, Body Battery, dech, včerejší stres) jen
 *   ubere náročný trénink ([RecoveryReading]).
 * - **Pauza** vychází ze spánku a předchozích tréninků dohromady: horší noc (celkově, nebo jen kratší spánek) po včerejší
 *   zátěži, dva náročné dny po sobě, šest dní zátěže v řadě, nebo tři dny v neobvykle náročném týdnu (naše pravidla).
 * - **Nemoc** si člověk označí sám: dokud trvá, nenavrhuje se nic, potom se zátěž vrací postupně ([Illness]).
 * - **Nejvýš [MAX_HARD_PER_WEEK] náročné tréninky za 7 dní** a jen u člověka, který trénuje pravidelně (zvyklost
 *   vytrvalostního tréninku, Seiler 2010, Int J Sports Physiol Perform 5:276). Kdo trénuje zhruba jednou týdně, má
 *   nejvýš jeden (naše pravidlo).
 * - **Neobvykle náročný týden** jen ubere náročný trénink. Poměr zátěží není předpověď zranění: u 5 205 běžců
 *   s ním riziko nerostlo (Frandsen et al. 2025, Br J Sports Med). Rostlo po jednom běhu o víc než 10 % delším než
 *   nejdelší za 30 dní, proto [TrainingOption.maxRunM].
 * - **Plán k běžeckému cíli** ([RunPlan]) určí druh a délku běhu na dnešek a dny bez běhu; ostatní stropy platí dál, takže
 *   po špatné noci nebo náročném dni se běh z plánu zkrátí nebo vynechá. V den cíle rozhoduje jen nemoc a hodnoty daleko
 *   pod normálem.
 * - **Na výběr je víc druhů pohybu** se stejnými stropy, posilování má navíc vlastní pravidla ([TrainingOptions]).
 * - Dlouhá pauza a zastaralá data mají vlastní strop (naše pravidla, ne výsledek studie).
 */
object DailyTraining {
    const val HISTORY_DAYS = 60

    /** Jak staré aktivity smějí posloužit ke srovnání tomu, kdo jich za [HISTORY_DAYS] dní má málo. */
    const val OLDER_DAYS = 365
    const val HARD_RECOVERY_H = 48
    const val MODERATE_RECOVERY_H = 24
    const val MAX_HARD_PER_WEEK = 2

    private const val STALE_H = 36
    private const val UNUSABLE_DAYS = 7
    private const val SAME_ACTIVITY_OVERLAP = 0.5

    /** Trénink, který má člověk na dnešek sám v plánu. */
    data class Planned(
        val id: String,
        val name: String,
        val demanding: Boolean,
        /** Chůze nebo protažení: hodí se i na den volna. */
        val gentle: Boolean = false,
    )

    /** Co je dnes v plánu k běžeckému cíli; [run] `null` = den bez běhu. */
    data class PlanDay(val run: PlannedRun?)

    data class Input(
        val nowMs: Long,
        val zone: ZoneId,
        val sessions: List<RatedSession>,
        /** Aktivity starší než [HISTORY_DAYS] dní; samy o ničem nerozhodují, jen se s nimi srovnává. */
        val older: List<RatedSession> = emptyList(),
        val hrMaxBpm: Int? = null,
        val restingBpm: Int? = null,
        val readiness: Readiness.Verdict? = null,
        /** Karta „Váš den“ hlásí den pod normálem; `null` = data z noci nejsou. */
        val nightBelow: Boolean? = null,
        /** Spánek, HRV a další hodnoty regenerace proti vlastnímu obvyklému stavu. */
        val recovery: List<RecoveryReading> = emptyList(),
        /** Poslední data ze zdroje, který se stahuje sám; `null` = takový zdroj člověk nemá. */
        val lastDataMs: Long? = null,
        /** Náročný trénink se nenavrhuje dětem ani tomu, u koho věk neznáme: zdroje pravidel jsou o dospělých. */
        val adult: Boolean = true,
        val planned: Planned? = null,
        val illness: Illness? = null,
        /** Dnešek podle plánu k běžeckému cíli; `null` = člověk žádný plán nemá. */
        val plan: PlanDay? = null,
    ) {
        internal fun day(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    }

    sealed interface Reason {
        /** Aktivita, která dnes drží strop nejvíc, a kolik celých hodin od jejího konce uplynulo. */
        data class Recovering(val session: RatedSession, val hours: Long) : Reason
        /** Den pod normálem: podle Připravenosti, nebo jen podle hodnot z noci. */
        data class BelowUsual(val byReadiness: Boolean) : Reason
        data object FarBelowUsual : Reason
        /** Horší spánek po předchozí zátěži; [lastNight] = dnešní noc, jinak průměr posledních tří. */
        data class PoorSleep(val lastNight: Boolean) : Reason
        data object HardDaysInRow : Reason
        data class AfterIllness(val progress: Illness.Return) : Reason
        /** Den jako celek pod normálem není, ale některá hodnota regenerace je zřetelně horší. */
        data object WorseReadings : Reason
        data class NoRestDay(val days: Int) : Reason
        data class LongPause(val days: Long) : Reason
        data class BusyWeek(val percentMore: Int) : Reason
        data class EnoughHard(val count: Int) : Reason
        /** Dnešek drží plán k běžeckému cíli, ne únava. */
        data class ByPlan(val run: PlannedRun?) : Reason
        data object Rested : Reason
    }

    sealed interface Result {
        /** Za [HISTORY_DAYS] dní žádná aktivita: není z čeho radit. */
        data object NoActivities : Result
        /** Data se přestala stahovat; doporučení by stálo na staré aktivitě. */
        data class OldData(val lastDataMs: Long) : Result
        /** Označená nemoc trvá: žádný trénink, ať jsou data jakákoli. */
        data class Ill(val illness: Illness, val day: Int, val planned: Planned?) : Result
        data class Advice(
            val level: TrainingLevel,
            /** Dnes už proběhla střední nebo náročná aktivita: další se nenavrhuje. */
            val doneToday: Boolean,
            val last: RatedSession,
            val reasons: List<Reason>,
            /** Z čeho si dnes jde vybrat, nikdy prázdné; první je hlavní návrh podle toho, co člověk dělá nejčastěji. */
            val options: List<TrainingOption>,
            /** Odkdy bude dávat smysl běžný trénink; jen když ho dnes drží čas od aktivity. */
            val regularFromMs: Long?,
            /** Data jsou starší než den a půl, novější aktivita tu může chybět. */
            val staleSinceMs: Long?,
            val nightKnown: Boolean,
            val planned: Planned?,
            val recovery: List<RecoveryReading> = emptyList(),
            /** Dnešní běh z plánu k cíli, pokud ho dnešní stav nedovolí celý. */
            val eased: PlannedRun? = null,
        ) : Result {
            val planTooHard: Boolean
                get() = planned != null && !doneToday && (level == TrainingLevel.REST && !planned.gentle || planned.demanding && level < TrainingLevel.HARD)
        }
    }

    fun evaluate(input: Input): Result {
        val sessions = PersonalLoad.rate(distinct(input.sessions.filter { it.startMs in input.nowMs - HISTORY_DAYS * DAY_MS..input.nowMs }), distinct(input.older)).sortedBy { it.endMs }
        val dataAgeMs = input.lastDataMs?.let { input.nowMs - maxOf(it, sessions.lastOrNull()?.endMs ?: it) } ?: 0L
        val today = input.day(input.nowMs)
        return when {
            input.illness != null && input.illness.wellFrom == null -> Result.Ill(input.illness, input.illness.dayOfIllness(today), input.planned)
            input.lastDataMs != null && dataAgeMs > UNUSABLE_DAYS * DAY_MS -> Result.OldData(input.lastDataMs)
            sessions.isEmpty() -> Result.NoActivities
            else -> advise(input, sessions, input.lastDataMs?.takeIf { dataAgeMs > STALE_H * HOUR_MS })
        }
    }

    private fun advise(input: Input, sessions: List<RatedSession>, staleSinceMs: Long?): Result.Advice {
        val rules = TrainingCaps(input, sessions)
        val allowed = if (input.adult && staleSinceMs == null && rules.trainsRegularly) TrainingLevel.HARD else TrainingLevel.REGULAR
        val level = minOf(allowed, rules.caps.minOfOrNull { it.level } ?: TrainingLevel.HARD)
        val today = input.day(input.nowMs)
        val options = TrainingOptions(input, sessions, rules, level).all()
        return Result.Advice(
            level = level,
            doneToday = sessions.any { it.strain != Strain.LIGHT && input.day(it.startMs) == today },
            last = sessions.last(),
            // Vysvětlují jen stropy, které návrh opravdu drží; ostatní by jen odváděly pozornost.
            reasons = rules.caps.filter { it.level == level }.map { it.reason }.ifEmpty { listOf(Reason.Rested) },
            options = options,
            regularFromMs = rules.regularFromMs.takeIf { level < TrainingLevel.REGULAR },
            staleSinceMs = staleSinceMs,
            nightKnown = input.readiness != null || input.nightBelow != null || input.recovery.any { it.kind.lastNight },
            planned = input.planned,
            recovery = input.recovery,
            eased = input.plan?.run?.takeIf { options.none { o -> o.planned == it } },
        )
    }

    /** Stejná aktivita ze dvou zdrojů (hodinky a účet) se smí počítat jen jednou; zůstane ta s nejlepším hodnocením. */
    fun distinct(sessions: List<RatedSession>): List<RatedSession> =
        sessions.sortedWith(compareByDescending<RatedSession> { it.ownRating }.thenByDescending { it.ratedByDevice }.thenByDescending { it.measured }.thenByDescending { it.strain }.thenByDescending { it.minutes })
            .fold(emptyList()) { kept, s -> if (kept.any { same(it, s) }) kept else kept + s }

    private fun same(a: RatedSession, b: RatedSession): Boolean {
        val overlap = minOf(a.endMs, b.endMs) - maxOf(a.startMs, b.startMs)
        return overlap > SAME_ACTIVITY_OVERLAP * minOf(a.endMs - a.startMs, b.endMs - b.startMs)
    }
}
