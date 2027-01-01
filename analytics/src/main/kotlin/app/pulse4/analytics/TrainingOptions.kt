package app.pulse4.analytics

import app.pulse4.analytics.DailyTraining.Reason
import app.pulse4.domain.Sport
import kotlin.math.roundToInt

/** Mezi čím si jde na kartě „Dnešní trénink“ vybrat; pořadí je pořadí nabídky. [REST] je pauza, žádný pohyb. */
enum class TrainingChoice { RUN, RIDE, STRENGTH, CARDIO, SWIM, WALK, MOBILITY, REST }

/** Podoby náročnějšího běhu v pořadí nabídky: souvisle v tempu, rychlé 400m úseky, krátké sprinty. */
enum class RunStyle { TEMPO, INTERVALS, SPRINTS }

/** Část těla pro střídání posilování. Střed těla se nepočítá, zapojuje se skoro vždy. */
enum class BodyPart { UPPER, LEGS }

/** Co dnes posilovat. [BODYWEIGHT] je celé tělo jen s vlastní vahou. */
enum class StrengthFocus { FULL, BODYWEIGHT, UPPER, LEGS }

/** Jedna možnost na dnešek. [level] nikdy nepřekročí to, co dnes dovolují pravidla v [DailyTraining]. */
data class TrainingOption(
    val choice: TrainingChoice,
    val level: TrainingLevel,
    val sport: Sport,
    /** Délka podle vlastních aktivit; `null`, když ji určuje hotový trénink. */
    val minutes: Int? = null,
    /** Horní mez běhu v metrech: o desetinu víc než nejdelší běh za 30 dní. */
    val maxRunM: Double? = null,
    /** Tempo, tep a vzdálenost k volnému a běžnému běhu nebo jízdě; u klidného kardia tep. */
    val guide: SessionGuide? = null,
    /** Jen u posilování; `null` = dnes raději ne. */
    val focus: StrengthFocus? = null,
    val why: Why? = null,
    /** Jen u náročnějšího běhu: které podoby dnes připadají v úvahu, první je hlavní. */
    val styles: List<RunStyle> = emptyList(),
    /** Běh z plánu k cíli, který tahle možnost celý splní. */
    val planned: PlannedRun? = null,
) {
    val available: Boolean get() = choice != TrainingChoice.STRENGTH || focus != null

    sealed interface Why {
        /** Nohy odpočívají po běhu, kole nebo chůzi. */
        data object LegsRest : Why
        /** Část těla, která se cvičila v posledních dvou dnech, má pauzu. */
        data class Alternate(val trained: BodyPart) : Why
        /** Tenhle pohyb člověk v poslední době nedělal: začít krátce a lehce. */
        data object NewToYou : Why
        /** Posilovat až od [fromMs]. */
        data class TooSoon(val fromMs: Long) : Why
        /** Posilování dnes brzdí noc, ne čas od aktivity. */
        data object NotRested : Why
        /** První dny po nemoci se neposiluje. */
        data object AfterIllness : Why
    }
}

/**
 * Nabídka na dnešek: hlavní návrh a k němu další druhy pohybu pod stejným stropem.
 *
 * Posilování má navíc pauzu [DailyTraining.HARD_RECOVERY_H] h pro stejné svaly. Tolik uvádí doporučení ACSM pro 2 až 3
 * tréninky týdně (cituje je Cuthbert et al. 2021, Sports Med) a podobně dlouho trvalo zotavení po sériích do selhání
 * (Morán-Navarro et al. 2017, Eur J Appl Physiol). Kdy se smí cvičit druhá polovina těla a že po běhu nebo kole
 * odpočívají jen nohy, jsou naše pravidla. Stejně tak lehký začátek u pohybu, který člověk nedělá.
 *
 * Sprinty dostane jen ten, kdo v poslední době běhá ([FAMILIAR] běhy), a jako každý náročný trénink nejdřív dva dny po
 * větší zátěži. Studie sprintů měly trénované běžce a mezi tréninky dva dny volna (Koral et al. 2018, Front Physiol).
 */
internal class TrainingOptions(private val input: DailyTraining.Input, private val sessions: List<RatedSession>, private val rules: TrainingCaps, private val level: TrainingLevel) {
    private val now = input.nowMs
    /** Posilování, po kterém svaly ještě mají pauzu, a jiné aktivity, kvůli kterým je dnes jen lehký den. */
    private val recent = sessions.filter { it.sport == Sport.STRENGTH && now - it.endMs < DailyTraining.HARD_RECOVERY_H * HOUR_MS }
    private val tired = rules.holding.filter { it.sport != Sport.STRENGTH }

    /** První dny po nemoci jen krátce. */
    private val short = rules.returning?.step == Illness.Step.SHORT

    /** Běh z plánu k cíli, na který má dnešek dost sil. */
    private val planned = input.plan?.run?.takeIf { !short && level >= NEEDS.getValue(it.kind) }
    private val main = when {
        level == TrainingLevel.REST || input.plan == null -> TrainingTarget.of(sessions, level, now).sport
        input.plan.run != null -> Sport.RUNNING
        else -> TrainingTarget.of(sessions, level, now, without = Sport.RUNNING).sport
    }
    private val first = choiceOf(main)

    fun all(): List<TrainingOption> {
        val offered = TrainingChoice.entries.filter {
            when (it) {
                TrainingChoice.WALK, TrainingChoice.MOBILITY, TrainingChoice.REST -> true
                // Bazén nemá každý po ruce.
                TrainingChoice.SWIM -> level > TrainingLevel.REST && times(Sport.SWIMMING) > 0
                else -> level > TrainingLevel.REST
            }
        }
        val options = offered.map { if (it == first) option(it, main) else option(it) }
        return options.sortedBy { rank(it.choice) }
    }

    /** V den volna je pauza hlavní návrh, jindy hned druhá možnost, aby byla vidět bez posouvání. */
    private fun rank(c: TrainingChoice): Int = when {
        c == TrainingChoice.REST && level == TrainingLevel.REST -> 0
        c == first -> 1
        c == TrainingChoice.REST -> 2
        else -> Int.MAX_VALUE
    }

    private fun option(choice: TrainingChoice, sport: Sport = SPORTS.getValue(choice)): TrainingOption = when (choice) {
        TrainingChoice.RUN, TrainingChoice.RIDE, TrainingChoice.SWIM -> moving(choice, sport)
        TrainingChoice.STRENGTH -> if (short) TrainingOption(choice, level, sport, why = TrainingOption.Why.AfterIllness) else strength()
        TrainingChoice.CARDIO -> cardio()
        TrainingChoice.WALK -> TrainingOption(choice, TrainingLevel.LIGHT, sport, target(TrainingLevel.LIGHT, sport).minutes ?: if (short) TrainingTarget.MIN_SUGGESTED else WALK_MIN)
        TrainingChoice.MOBILITY -> TrainingOption(choice, TrainingLevel.LIGHT, sport)
        TrainingChoice.REST -> TrainingOption(choice, TrainingLevel.REST, sport)
    }

    private fun moving(choice: TrainingChoice, sport: Sport): TrainingOption {
        planned?.takeIf { choice == TrainingChoice.RUN && it.kind != RunKind.FAST }?.let { return fromPlan(it) }
        val new = choice != first && times(sport) < FAMILIAR
        val own = if (new) TrainingLevel.LIGHT else level
        val target = target(own, sport)
        return TrainingOption(
            choice, own, sport, target.minutes ?: TrainingTarget.MIN_SUGGESTED.takeIf { new }, target.maxRunM,
            SessionGuide.of(input, sessions, own, target), why = TrainingOption.Why.NewToYou.takeIf { new },
            styles = if (choice != TrainingChoice.RUN || own != TrainingLevel.HARD) emptyList() else RunStyle.entries.filter { it != RunStyle.SPRINTS || times(sport) >= FAMILIAR }.sortedByDescending { it == planned?.style },
            planned = planned.takeIf { choice == TrainingChoice.RUN },
        )
    }

    /** Volný nebo dlouhý běh přesně podle plánu: vzdálenost z plánu, tempo a z něj minuty z vlastních běhů. */
    private fun fromPlan(run: PlannedRun): TrainingOption {
        val meters = checkNotNull(run.meters).toDouble()
        val guide = SessionGuide.of(input, sessions, TrainingLevel.LIGHT, TrainingTarget(Sport.RUNNING, null, null))
        val fast = guide?.paceFast
        val slow = guide?.paceSlow
        val perKm = if (fast != null && slow != null) (fast + slow) / 2.0 else UNKNOWN_PACE_S
        return TrainingOption(
            TrainingChoice.RUN, level, Sport.RUNNING, (meters / M_PER_KM * perKm / S_PER_MIN).roundToInt().takeIf { run.kind != RunKind.RACE },
            guide = (guide ?: SessionGuide()).copy(distanceM = meters).takeIf { run.kind != RunKind.RACE }, planned = run,
        )
    }

    /** Lehký den: klidné souvislé kardio podle tepu. Běžný den kruh, náročnější intervaly. */
    private fun cardio(): TrainingOption {
        val target = TrainingTarget(Sport.OTHER, TrainingTarget.MIN_SUGGESTED, null).takeIf { level == TrainingLevel.LIGHT }
        return TrainingOption(TrainingChoice.CARDIO, level, Sport.OTHER, target?.minutes, guide = target?.let { SessionGuide.of(input, sessions, level, it) })
    }

    private fun strength(): TrainingOption {
        fun result(focus: StrengthFocus?, why: TrainingOption.Why? = null) = TrainingOption(TrainingChoice.STRENGTH, level, Sport.STRENGTH, focus = focus, why = why)
        val resting = recent.flatMap { it.trained ?: BodyPart.entries }.toSet() + if (tired.isEmpty()) emptySet() else setOf(BodyPart.LEGS)
        return when {
            lightBecause { it is Reason.BelowUsual } -> result(null, TrainingOption.Why.NotRested)
            resting.size == BodyPart.entries.size || tooFresh() -> result(null, TrainingOption.Why.TooSoon(strengthFrom()))
            lightBecause { it is Reason.LongPause || it is Reason.AfterIllness } || !input.adult -> result(StrengthFocus.BODYWEIGHT)
            tired.isNotEmpty() -> result(StrengthFocus.UPPER, TrainingOption.Why.LegsRest)
            resting.isNotEmpty() -> result(OTHER_HALF.getValue(resting.single()), TrainingOption.Why.Alternate(resting.single()))
            times(Sport.STRENGTH) == 0 -> result(StrengthFocus.BODYWEIGHT, TrainingOption.Why.NewToYou)
            else -> result(StrengthFocus.FULL)
        }
    }

    private fun lightBecause(test: (Reason) -> Boolean) = rules.caps.any { it.level == TrainingLevel.LIGHT && test(it.reason) }

    /** Den po posilování nebo po něčem náročném odpočívá celé tělo; plavání a kruh unaví i horní polovinu. */
    private fun tooFresh(): Boolean =
        tired.any { it.sport !in LEG_SPORTS } ||
            (recent + tired.filter { it.strain == Strain.HARD }).any { now - it.endMs < DailyTraining.MODERATE_RECOVERY_H * HOUR_MS }

    /** Kdy už budou odpočaté všechny svaly; dřívější termín by závisel na tom, co si člověk vybere. */
    private fun strengthFrom(): Long =
        (recent.map { it.endMs + DailyTraining.HARD_RECOVERY_H * HOUR_MS } + tired.map(rules::regularFrom)).max()

    private fun target(level: TrainingLevel, sport: Sport) = TrainingTarget.of(sessions, level, now, sport)
        .let { t -> if (short) t.copy(minutes = t.minutes?.coerceAtMost(TrainingTarget.MIN_SUGGESTED)) else t }

    private fun times(sport: Sport) = sessions.count { it.sport == sport }

    private companion object {
        /** Kolikrát za [DailyTraining.HISTORY_DAYS] dní stačí, aby pohyb nebyl nový. */
        const val FAMILIAR = 3
        const val WALK_MIN = 30
        const val M_PER_KM = 1000.0
        const val S_PER_MIN = 60

        /** Opatrné volné tempo, dokud ho neznáme z vlastních běhů (7:00 na kilometr). */
        const val UNKNOWN_PACE_S = 420.0

        /** Kolik dnešek musí snést, aby běh z plánu prošel celý. */
        val NEEDS = mapOf(
            RunKind.EASY to TrainingLevel.LIGHT, RunKind.LONG to TrainingLevel.REGULAR,
            RunKind.FAST to TrainingLevel.HARD, RunKind.RACE to TrainingLevel.REGULAR,
        )
        val OTHER_HALF = mapOf(BodyPart.LEGS to StrengthFocus.UPPER, BodyPart.UPPER to StrengthFocus.LEGS)
        val LEG_SPORTS = setOf(Sport.RUNNING, Sport.CYCLING, Sport.WALKING, Sport.HIKING)
        val SPORTS = mapOf(
            TrainingChoice.RUN to Sport.RUNNING, TrainingChoice.RIDE to Sport.CYCLING, TrainingChoice.STRENGTH to Sport.STRENGTH,
            TrainingChoice.CARDIO to Sport.OTHER, TrainingChoice.SWIM to Sport.SWIMMING, TrainingChoice.WALK to Sport.WALKING, TrainingChoice.MOBILITY to Sport.OTHER,
            TrainingChoice.REST to Sport.OTHER,
        )

        fun choiceOf(sport: Sport): TrainingChoice = when (sport) {
            Sport.HIKING -> TrainingChoice.WALK
            else -> SPORTS.entries.first { it.value == sport }.key
        }
    }
}
