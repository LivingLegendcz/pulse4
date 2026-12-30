package app.pulse4.analytics

import app.pulse4.domain.Sport

/** V čem je zátěž aktivity spočítaná; seřazeno od nejpřesnějšího. Srovnávat jde jen čísla ze stejného výpočtu. */
enum class LoadUnit {
    /** Minuty v pěti tepových zónách vážené 1–5 (Edwards). Zóny jsou z hodinek, tedy podle tepu daného člověka. */
    ZONES,
    /** Tréninková zátěž, kterou k aktivitě spočítaly hodinky. */
    DEVICE,
    /** Délka a průměrný tep mezi klidovým a maximálním tepem daného člověka (Banister, TRIMP). */
    HEART_RATE,
    /** Jen délka; srovnává se pouze v rámci stejného sportu. */
    TIME,
}

/**
 * Zátěž aktivity proti vlastním ostatním aktivitám za posledních 60 dní. Stejná hodina běhu je pro někoho běžný den
 * a pro jiného výkon, proto hranice „víc než obvykle“ leží v horní pětině vlastních aktivit, ne u pevného čísla.
 *
 * Samotné pořadí nestačí: kdo běhá jen zvolna, má taky svou horní pětinu. Aktivita se proto posune o stupeň teprve
 * tehdy, když je proti střední vlastní aktivitě větší aspoň o čtvrtinu ([CLEARLY_MORE]), a stupeň sám vychází z toho,
 * jak intenzivní byla ([SessionEffort]). Podíly jsou naše pravidla, ne výsledek studie.
 */
object PersonalLoad {
    const val MIN_HISTORY = 8
    private const val MAX_OLDER = 20
    private const val HIGH_PART = 0.8
    private const val LOW_PART = 0.2
    private const val CLEARLY_MORE = 1.25
    private const val FAR_MORE = 2.5
    private const val CLEARLY_LESS = 0.6
    private const val MIN_RAISED_MIN = 45.0
    private const val MIN_RAISED_WALK_MIN = 90.0
    private const val VERY_LONG_MIN = 240.0

    /** [older] jsou aktivity starší než 60 dní (nejvýš rok): poslouží, jen když jich je v posledních 60 dnech málo. */
    internal fun rate(sessions: List<RatedSession>, older: List<RatedSession>): List<RatedSession> = sessions.map { s ->
        val others = sessions.filter { it !== s }
        against(s, others).takeIf { it.shareOfUsual != null || older.isEmpty() }
            ?: against(s, others + older.sortedByDescending { it.startMs }.take(MAX_OLDER))
    }

    private fun against(s: RatedSession, others: List<RatedSession>): RatedSession = LoadUnit.entries.firstNotNullOfOrNull { unit ->
        val own = s.loads[unit]
        val usual = if (own == null) emptyList() else comparable(s, others, unit)
        if (own == null || usual.size < MIN_HISTORY) null else rated(s, own, usual.sorted())
    } ?: s

    /** Krátké procházky by obvyklou zátěž stáhly dolů; počítají se jen tomu, kdo skoro nic jiného nedělá. */
    private fun comparable(s: RatedSession, others: List<RatedSession>, unit: LoadUnit): List<Double> {
        val pool = if (unit == LoadUnit.TIME) others.filter { it.sport == s.sport } else others
        return pool.filter { it.sport != Sport.WALKING }.mapNotNull { it.loads[unit] }.takeIf { it.size >= MIN_HISTORY }
            ?: pool.mapNotNull { it.loads[unit] }
    }

    private fun rated(s: RatedSession, own: Double, usual: List<Double>): RatedSession {
        val share = own / Baseline.percentile(usual, 0.5)
        val longEnough = s.minutes >= if (s.sport == Sport.WALKING) MIN_RAISED_WALK_MIN else MIN_RAISED_MIN
        val more = longEnough && share >= CLEARLY_MORE && own > Baseline.percentile(usual, HIGH_PART)
        val less = share <= CLEARLY_LESS && own < Baseline.percentile(usual, LOW_PART)
        return s.copy(strain = if (s.ownRating) s.intensity else strain(s, more, less, share), shareOfUsual = share)
    }

    private fun strain(s: RatedSession, more: Boolean, less: Boolean, share: Double): Strain = when {
        more && (share >= FAR_MORE || s.intensity != Strain.LIGHT) -> Strain.HARD
        more || s.minutes >= VERY_LONG_MIN -> maxOf(s.intensity, Strain.MODERATE)
        // Krátká, ale ostrá aktivita zůstává náročná a síla potřebuje pauzu i po krátkém tréninku.
        less && s.intensity == Strain.MODERATE && s.sport != Sport.STRENGTH -> Strain.LIGHT
        else -> s.intensity
    }
}
