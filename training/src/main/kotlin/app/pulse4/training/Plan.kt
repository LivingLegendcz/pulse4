package app.pulse4.training

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.PlanRight
import java.security.MessageDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ScheduledWorkout(val id: String, val workout: Workout, val athleteId: String, val date: String)

/** Neměnná verze plánu. Každá změna vytváří novou; stará se nikdy nepřepisuje. */
@Serializable
data class PlanRevision(
    val planId: String,
    val ownerId: String,
    val revision: Long,
    val parent: Long?,
    val authorId: String,
    val createdAtMs: Long,
    val workouts: List<ScheduledWorkout>,
    /** ID jednotek, kterých se tato revize dotkla (pro odhalení překryvu při konfliktu). */
    val touchedIds: Set<String> = emptySet(),
    /**
     * Návrh spolupracovníka, ze kterého revize vznikla; `null` u úprav vlastníka. Podle něj vlastník autorovi návrhu
     * odpoví „přijato v revizi N“ ([PlanPublication]). Starší verze aplikace pole neznají a přeskočí ho.
     */
    val proposalId: String? = null,
) {
    val contentHash: String get() = MessageDigest.getInstance("SHA-256")
        .digest(workouts.sortedBy { it.id }.joinToString("|") { "${it.id}:${it.date}:${it.workout.signature()}" }.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

@Serializable
sealed interface PlanOp {
    val targetId: String
    @Serializable @SerialName("add") data class Add(val workout: ScheduledWorkout) : PlanOp { override val targetId get() = workout.id }
    @Serializable @SerialName("remove") data class Remove(override val targetId: String) : PlanOp
    @Serializable @SerialName("replace") data class Replace(val workout: ScheduledWorkout) : PlanOp { override val targetId get() = workout.id }
}

@Serializable
data class ChangeProposal(
    val id: String,
    val planId: String,
    val baseRevision: Long,
    val authorId: String,
    val ops: List<PlanOp>,
    val createdAtMs: Long,
    val note: String? = null,
)

@Serializable
enum class ProposalStatus { PENDING, ACCEPTED, REJECTED, CONFLICT }

@Serializable
data class ConflictDiff(
    val headRevision: Long,
    val touchedByProposal: Set<String>,
    val touchedSinceBase: Set<String>,
) {
    val overlap: Set<String> get() = touchedByProposal intersect touchedSinceBase
}

@Serializable
data class ProposalDecision(
    val proposalId: String,
    val planId: String,
    val status: ProposalStatus,
    val newRevision: Long? = null,
    val diff: ConflictDiff? = null,
    val reason: String? = null,
)

/**
 * Proč návrh nebo úprava plánu neprošla. Je to kód, ne věta: text pro uživatele z něj skládá aplikace v jeho jazyce.
 * Autor zamítnutého návrhu ho dostane v odpovědi vlastníka ([ProposalDecision.reason]) jako [name].
 */
enum class PlanRejection {
    /** Plán tu není, nebo tento telefon není jeho vlastník. */
    UNKNOWN_PLAN,

    /** Autor nemá právo plán měnit. */
    NO_RIGHT,

    /** Autor právo měl, ale vlastník mu ho mezitím odebral: čekající návrh už přijmout nejde. */
    RIGHT_WITHDRAWN,
    INVALID_ID,
    EMPTY,
    TOO_MANY_OPS,
    INVALID_WORKOUT,
    INVALID_DATE,
    NOTE_TOO_LONG,

    /** Návrh je příliš starý, nebo má čas vytvoření z budoucnosti ([PlanService.MAX_PROPOSAL_AGE_MS]). */
    BAD_TIME,

    /** Autor má příliš mnoho nevyřízených návrhů. */
    TOO_MANY_OPEN,

    /** Plán by po změně spolupracovníka měl víc tréninků, než kolik od ostatních vlastník přijme. */
    PLAN_FULL,

    /** Vlastní úprava se potkala se změnou, která mezitím přišla. */
    PLAN_CHANGED,

    /** Návrh se stejným označením už poslal někdo jiný nebo k jinému plánu. */
    ID_TAKEN,
    UNKNOWN_PROPOSAL,
    ALREADY_DECIDED,

    /** Rozhodovat smí jen vlastník plánu. */
    NOT_OWNER,

    /** Návrh zamítl vlastník. */
    DECLINED,

    /** Změnu na plán nejde použít: trénink, kterého se týká, v plánu není, nebo už v něm je. */
    NOT_APPLICABLE,
    ;

    companion object {
        fun of(name: String?): PlanRejection? = entries.firstOrNull { it.name == name }
    }
}

sealed interface SubmitResult {
    data class Accepted(val revision: PlanRevision) : SubmitResult
    data class Pending(val proposalId: String) : SubmitResult
    data class Conflict(val proposalId: String, val diff: ConflictDiff) : SubmitResult

    data class Rejected(val why: PlanRejection) : SubmitResult {
        /** Autor nemá k plánu právo měnit ho (jinak je návrh neplatný nebo už vyřízený). */
        val notPermitted: Boolean get() = why == PlanRejection.NO_RIGHT || why == PlanRejection.NOT_OWNER
    }
}

/** Stav plánu u vlastníka (autority). */
@Suppress("TooManyFunctions") // revize, návrhy a jejich úklid jednoho plánu patří k sobě; polovina má výchozí chování
interface PlanStore {
    fun head(planId: String): PlanRevision?
    fun revisions(planId: String): List<PlanRevision>
    fun saveRevision(r: PlanRevision)
    fun saveProposal(p: ChangeProposal, status: ProposalStatus)
    fun proposal(id: String): Pair<ChangeProposal, ProposalStatus>?
    /** Aktuální oprávnění autora u vlastníka (z neodvolaných grantů); `null` = žádné. */
    fun rightOf(planId: String, authorId: String): PlanRight?

    /** Návrhy spolupracovníků k plánu se stavem, ze kterého vlastník odvodí odpovědi ([PlanPublication]). */
    fun proposals(planId: String): List<Pair<ChangeProposal, ProposalStatus>> = emptyList()

    /** Plány, které úložiště drží (vlastní i obnovené ze zálohy). */
    fun planIds(): List<String> = emptyList()

    /** Kolik návrhů autora k plánu čeká na rozhodnutí (ochrana před zahlcením vlastníka). */
    fun openProposalCount(planId: String, authorId: String): Int =
        proposals(planId).count { (p, status) -> p.authorId == authorId && (status == ProposalStatus.PENDING || status == ProposalStatus.CONFLICT) }

    /**
     * Uloží návrh ve stavu [status]. [nowMs] je čas této změny stavu (podle něj se vyřízené návrhy po čase mažou,
     * [ProposalRetention]) a [why] důvod zamítnutí, když návrh nezamítl sám vlastník. Úložiště, které si to
     * nepamatuje, uloží jen stav.
     */
    fun record(p: ChangeProposal, status: ProposalStatus, nowMs: Long, why: PlanRejection? = null) = saveProposal(p, status)

    /** Důvody zamítnutí uložené [record] podle ID návrhu; návrh zamítnutý vlastníkem tu není. */
    fun rejections(planId: String): Map<String, PlanRejection> = emptyMap()

    /**
     * Vyřízené návrhy plánu (přijaté a zamítnuté) s časem vyřízení. Návrhu, u kterého čas chybí (uložila ho starší
     * verze), úložiště přidělí [nowMs], aby se od teď uchoval stejně dlouho jako ostatní.
     */
    fun decided(planId: String, nowMs: Long): List<ProposalRetention.Decided> = emptyList()

    /** Smaže návrhy [ids]; volá se jen pro vyřízené návrhy po uplynutí doby uchování. */
    fun deleteProposals(ids: Collection<String>) = Unit
}

/**
 * Jak dlouho vlastník drží vyřízené návrhy spolupracovníků. Čekající návrhy omezuje
 * [PlanService.MAX_OPEN_PER_AUTHOR]; vyřízené by bez úklidu přibývaly napořád (každá změna spolupracovníka s právem
 * „upravovat“ je jeden uložený návrh) a plánovač sdílení by z nich při každém běhu znovu skládal odpovědi.
 */
object ProposalRetention {
    /** Vyřízený návrh se drží tak dlouho, aby odpověď stihla dojít i příjemci, který je dlouho mimo síť. */
    const val KEEP_DECIDED_MS: Long = 30L * 24 * 3600 * 1000

    /** Nejvýš tolik vyřízených návrhů jednoho autora u jednoho plánu, i když jsou mladší než [KEEP_DECIDED_MS]. */
    const val KEEP_DECIDED_PER_AUTHOR = 50

    data class Decided(val id: String, val authorId: String, val decidedAtMs: Long)

    /**
     * ID vyřízených návrhů, které už není potřeba držet: starší než [KEEP_DECIDED_MS] a u každého autora vše nad
     * [KEEP_DECIDED_PER_AUTHOR] nejnovějších. Limit je na autora, aby jeden spolupracovník záplavou svých změn
     * nevytlačil odpovědi, které ještě nedošly ostatním.
     */
    fun expired(decided: List<Decided>, nowMs: Long): List<String> = decided.groupBy { it.authorId }.values.flatMap { own ->
        val newestFirst = own.sortedWith(compareByDescending<Decided> { it.decidedAtMs }.thenBy { it.id })
        // Čas z budoucnosti (posunuté hodiny) se bere jako právě teď, jinak by takový návrh nikdy nevypršel.
        newestFirst.filterIndexed { i, d -> i >= KEEP_DECIDED_PER_AUTHOR || nowMs - minOf(d.decidedAtMs, nowMs) >= KEEP_DECIDED_MS }
    }.map { it.id }.sorted()
}

/**
 * Serializace změn u vlastníka plánu, nikoli složitý distribuovaný editor: vlastník potvrzuje výslednou verzi.
 * Oprávnění se posuzuje v okamžiku zpracování – odvolané právo se starou offline zprávou neobnoví.
 *
 * Služba jen mění stav (revize a návrhy). Co z toho má kdo dostat – novou verzi plánu diváci, odpověď autor návrhu –
 * odvozuje ze stavu [PlanPublication], takže odpověď nezávisí na tom, kudy změna přišla, a nic se neztratí s pamětí
 * procesu (A-02).
 */
@Suppress("TooManyFunctions") // přijetí návrhu, rozhodnutí vlastníka, úklid návrhů a jejich společné kroky
class PlanService(private val store: PlanStore, private val caps: DeviceCapabilities = DeviceCapabilities.default) {

    /**
     * Přijme návrh změny plánu: od spolupracovníka ze sítě, nebo vlastní úpravu vlastníka.
     *
     * @param authority identita telefonu, který návrh zpracovává. Návrhy ze sítě smí přijmout jen vlastník plánu:
     *   plán, který tu jen leží (obnovený ze zálohy jiné identity), nikdo zvenčí měnit nesmí.
     */
    @Suppress("ReturnCount") // každá kontrola návrhu je samostatný důvod odmítnutí
    fun submit(p: ChangeProposal, nowMs: Long, authority: String? = null): SubmitResult {
        val head = store.head(p.planId)?.takeIf { authority == null || it.ownerId == authority } ?: return rejected(PlanRejection.UNKNOWN_PLAN)
        val own = p.authorId == head.ownerId
        val right = if (own) PlanRight.EDIT else store.rightOf(p.planId, p.authorId)
        if (!mayChange(right)) return rejected(PlanRejection.NO_RIGHT)
        // Tentýž návrh doručený podruhé (nová zpráva se stejným návrhem) nic nemění; cizí návrh se stejným ID nic nepřepíše.
        store.proposal(p.id)?.let { (known, status) -> return repeated(p, known, status, head) }
        invalidReason(p, caps)?.let { return rejected(it) }
        if (own) return applyOwn(head, p, nowMs)
        if (!isTimely(p.createdAtMs, nowMs)) return rejected(PlanRejection.BAD_TIME)
        if (store.openProposalCount(p.planId, p.authorId) >= MAX_OPEN_PER_AUTHOR) return rejected(PlanRejection.TOO_MANY_OPEN)

        if (right == PlanRight.PROPOSE) return propose(head, p, nowMs)
        // EDIT: automaticky jen z aktuální verze; jinak viditelný konflikt, nikdy tiché přepsání.
        if (p.baseRevision != head.revision) return conflict(p, head, nowMs)
        return when (val r = apply(head, p, nowMs)) {
            is Applied.Ok -> accept(p, r.revision, nowMs)
            is Applied.Fail -> rejected(r.why)
        }
    }

    /**
     * Návrh s právem „navrhovat“ počká na vlastníka. Návrh z aktuální verze, který na plán vůbec nejde použít,
     * se odmítne hned: autor se to dozví z odmítnutí zprávy a vlastníkovi nezůstane návrh, který nejde přijmout.
     */
    private fun propose(head: PlanRevision, p: ChangeProposal, nowMs: Long): SubmitResult {
        val unusable = if (p.baseRevision == head.revision) apply(head, p, nowMs) as? Applied.Fail else null
        if (unusable != null) return rejected(unusable.why)
        store.record(p, ProposalStatus.PENDING, nowMs)
        return SubmitResult.Pending(p.id)
    }

    /**
     * Úprava vlastníka se jako návrh neukládá. Když mezitím vznikla novější verze (přijatý návrh), přenese se na ni,
     * pokud se nedotýká stejných jednotek; jinak se odmítne a vlastník ji udělá znovu nad aktuálním plánem.
     */
    private fun applyOwn(head: PlanRevision, p: ChangeProposal, nowMs: Long): SubmitResult {
        if (p.baseRevision != head.revision && conflictDiff(p, head, store.revisions(p.planId)).overlap.isNotEmpty()) {
            return rejected(PlanRejection.PLAN_CHANGED)
        }
        return when (val r = apply(head, p, nowMs)) {
            is Applied.Ok -> { store.saveRevision(r.revision); SubmitResult.Accepted(r.revision) }
            is Applied.Fail -> rejected(r.why)
        }
    }

    private fun repeated(p: ChangeProposal, known: ChangeProposal, status: ProposalStatus, head: PlanRevision): SubmitResult = when {
        known.authorId != p.authorId || known.planId != p.planId -> rejected(PlanRejection.ID_TAKEN)
        status == ProposalStatus.PENDING -> SubmitResult.Pending(known.id)
        status == ProposalStatus.CONFLICT -> SubmitResult.Conflict(known.id, diffOf(known, head))
        status == ProposalStatus.ACCEPTED ->
            SubmitResult.Accepted(store.revisions(known.planId).lastOrNull { it.proposalId == known.id } ?: head)
        else -> rejected(PlanRejection.ALREADY_DECIDED)
    }

    /**
     * Vlastník rozhoduje o čekajícím návrhu. Návrh z jiné než aktuální verze se nikdy neaplikuje tiše. Právo autora
     * se posuzuje znovu v okamžiku rozhodnutí: návrh člověka, kterému vlastník mezitím právo odebral (odvolané
     * sdílení, odebrání z kruhu), přijmout nejde a tím pokusem se zamítne. Zamítne se i návrh, který na plán nejde
     * použít, aby nezůstal viset bez možnosti ho vyřídit.
     */
    @Suppress("ReturnCount") // každá kontrola rozhodnutí je samostatný důvod odmítnutí
    fun decide(proposalId: String, accept: Boolean, nowMs: Long, ownerId: String): SubmitResult {
        val (p, status) = store.proposal(proposalId) ?: return rejected(PlanRejection.UNKNOWN_PROPOSAL)
        if (status != ProposalStatus.PENDING && status != ProposalStatus.CONFLICT) return rejected(PlanRejection.ALREADY_DECIDED)
        val head = store.head(p.planId) ?: return rejected(PlanRejection.UNKNOWN_PLAN)
        if (head.ownerId != ownerId) return rejected(PlanRejection.NOT_OWNER)
        if (!accept) { store.record(p, ProposalStatus.REJECTED, nowMs); return rejected(PlanRejection.DECLINED) }
        if (!mayChange(store.rightOf(p.planId, p.authorId))) return reject(p, PlanRejection.RIGHT_WITHDRAWN, nowMs)
        if (p.baseRevision != head.revision) {
            val diff = diffOf(p, head)
            // Bez překryvu lze návrh bezpečně přenést na aktuální verzi, ale jen na výslovný pokyn vlastníka.
            if (diff.overlap.isNotEmpty()) { store.record(p, ProposalStatus.CONFLICT, nowMs); return SubmitResult.Conflict(p.id, diff) }
        }
        return when (val r = apply(head, p, nowMs, ownerId)) {
            is Applied.Ok -> accept(p, r.revision, nowMs)
            is Applied.Fail -> reject(p, r.why, nowMs)
        }
    }

    /** Co [upkeep] s návrhy plánu udělal. */
    data class Upkeep(
        /** Čekající návrhy zamítnuté proto, že autor právo měnit plán ztratil. */
        val withdrawn: List<String>,
        /** Vyřízené návrhy smazané po době uchování; volající k nim smaže i evidenci odeslaných odpovědí. */
        val deleted: List<String>,
    )

    /**
     * Úklid návrhů plánu [planId], který patří [ownerId]:
     *  - čekající návrhy (i ty v konfliktu) autorů, kteří podle [rightOf] už plán měnit nesmějí, se zamítnou
     *    s důvodem [PlanRejection.RIGHT_WITHDRAWN]. Návrh tak po odvolání sdílení nebo odebrání z kruhu nezůstane
     *    vlastníkovi k přijetí a autor dostane odpověď;
     *  - vyřízené návrhy starší než [ProposalRetention] se smažou.
     *
     * Volá ho plánovač sdílení před tím, než ze stavu odvodí odpovědi; běží celý v jedné transakci úložiště.
     */
    fun upkeep(planId: String, ownerId: String, nowMs: Long, rightOf: (authorId: String) -> PlanRight? = { store.rightOf(planId, it) }): Upkeep {
        if (store.head(planId)?.ownerId != ownerId) return Upkeep(emptyList(), emptyList())
        val open = store.proposals(planId).filter { (p, status) ->
            p.authorId != ownerId && (status == ProposalStatus.PENDING || status == ProposalStatus.CONFLICT)
        }
        val withdrawn = open.map { it.first }.filter { !mayChange(rightOf(it.authorId)) }
        withdrawn.forEach { store.record(it, ProposalStatus.REJECTED, nowMs, PlanRejection.RIGHT_WITHDRAWN) }
        val expired = ProposalRetention.expired(store.decided(planId, nowMs), nowMs)
        if (expired.isNotEmpty()) store.deleteProposals(expired)
        return Upkeep(withdrawn.map { it.id }, expired)
    }

    fun diffOf(p: ChangeProposal, head: PlanRevision): ConflictDiff = conflictDiff(p, head, store.revisions(p.planId))

    private fun rejected(why: PlanRejection) = SubmitResult.Rejected(why)

    private fun mayChange(right: PlanRight?) = right == PlanRight.PROPOSE || right == PlanRight.EDIT

    private fun accept(p: ChangeProposal, revision: PlanRevision, nowMs: Long): SubmitResult.Accepted {
        store.saveRevision(revision)
        store.record(p, ProposalStatus.ACCEPTED, nowMs)
        return SubmitResult.Accepted(revision)
    }

    private fun reject(p: ChangeProposal, why: PlanRejection, nowMs: Long): SubmitResult.Rejected {
        store.record(p, ProposalStatus.REJECTED, nowMs, why)
        return rejected(why)
    }

    private fun conflict(p: ChangeProposal, head: PlanRevision, nowMs: Long): SubmitResult.Conflict {
        store.record(p, ProposalStatus.CONFLICT, nowMs)
        return SubmitResult.Conflict(p.id, diffOf(p, head))
    }

    private sealed interface Applied {
        data class Ok(val revision: PlanRevision) : Applied
        data class Fail(val why: PlanRejection) : Applied
    }

    /**
     * Nová revize po použití návrhu. U změny od spolupracovníka se údaje o tom, komu trénink patří, neberou z návrhu:
     * nový trénink patří vlastníkovi plánu a upravený si ponechá, co měl. Spolupracovník tak do plánu (a do kopií
     * u ostatních diváků) nevloží cizí identitu ani jiné označení tréninku, než pod jakým ho plán vede.
     */
    @Suppress("ReturnCount") // každá nepoužitelná změna je samostatný důvod
    private fun apply(head: PlanRevision, p: ChangeProposal, nowMs: Long, authorOverride: String? = null): Applied {
        val foreign = p.authorId != head.ownerId
        val byId = LinkedHashMap(head.workouts.associateBy { it.id })
        for (op in p.ops) when (op) {
            is PlanOp.Add -> {
                if (op.workout.id in byId) return Applied.Fail(PlanRejection.NOT_APPLICABLE)
                byId[op.workout.id] = if (foreign) op.workout.ownedBy(head.ownerId) else op.workout
            }
            is PlanOp.Replace -> {
                val old = byId[op.workout.id] ?: return Applied.Fail(PlanRejection.NOT_APPLICABLE)
                byId[op.workout.id] = if (foreign) op.workout.keepingIdentityOf(old) else op.workout
            }
            is PlanOp.Remove -> if (byId.remove(op.targetId) == null) return Applied.Fail(PlanRejection.NOT_APPLICABLE)
        }
        if (foreign && byId.size > MAX_WORKOUTS_FROM_OTHERS && byId.size > head.workouts.size) return Applied.Fail(PlanRejection.PLAN_FULL)
        return Applied.Ok(PlanRevision(
            planId = head.planId, ownerId = head.ownerId, revision = head.revision + 1, parent = head.revision,
            authorId = authorOverride ?: p.authorId, createdAtMs = nowMs, workouts = byId.values.toList(),
            touchedIds = p.ops.map { it.targetId }.toSet(),
            proposalId = p.id.takeIf { foreign },
        ))
    }

    private fun ScheduledWorkout.ownedBy(owner: String) = copy(athleteId = owner, workout = workout.copy(id = id, ownerId = owner))

    private fun ScheduledWorkout.keepingIdentityOf(old: ScheduledWorkout) =
        copy(athleteId = old.athleteId, workout = workout.copy(id = old.workout.id, ownerId = old.workout.ownerId))

    companion object {
        /** Nejvýš tolik změn v jednom návrhu. */
        const val MAX_OPS = 200

        /** Nejvýš tolik znaků poznámky u návrhu. */
        const val MAX_NOTE_LENGTH = 500

        /**
         * Změna od spolupracovníka nesmí plán zvětšit nad tolik tréninků. Vlastníka limit neomezuje; chrání ho před
         * tím, aby mu někdo s právem „upravovat“ plán (a s ním každou uloženou revizi a kopii u diváků) nafoukl.
         */
        const val MAX_WORKOUTS_FROM_OTHERS = 1000

        private const val ISO_DATE_LENGTH = 10
        private const val DAY_MS = 24L * 3600 * 1000

        /**
         * Starší návrh od spolupracovníka se už nepřijme. Vyřízené návrhy vlastník po čase maže ([ProposalRetention])
         * a příjem si doručené zprávy pamatuje jen omezenou dobu (180 dní); bez tohoto limitu by stará zpráva
         * s návrhem, kterou někdo doručí znovu, vypadala jako nový návrh téhož autora. Limit spolu
         * s [MAX_PROPOSAL_AHEAD_MS] proto musí být kratší než doba, po kterou se doručené zprávy pamatují.
         */
        const val MAX_PROPOSAL_AGE_MS = 150 * DAY_MS

        /** O kolik smí být čas vytvoření návrhu napřed proti hodinám vlastníka (rozdíl hodin dvou telefonů). */
        const val MAX_PROPOSAL_AHEAD_MS = DAY_MS

        /** Je návrh vytvořený v [createdAtMs] v okamžiku [nowMs] ještě k přijetí? Čas je součást podepsané zprávy. */
        fun isTimely(createdAtMs: Long, nowMs: Long): Boolean =
            createdAtMs <= nowMs + MAX_PROPOSAL_AHEAD_MS && nowMs - createdAtMs <= MAX_PROPOSAL_AGE_MS

        /**
         * Proč návrh nejde vůbec zpracovat; `null` = je v pořádku. Struktura se kontroluje vůči výchozí revizi až při
         * použití. Stejnou kontrolu dělá autor před odesláním, aby se o chybě dozvěděl hned, a ne až z odmítnutí;
         * rozhodující je ale kontrola u vlastníka, protože zprávu může poslat i upravená aplikace.
         */
        fun invalidReason(p: ChangeProposal, caps: DeviceCapabilities = DeviceCapabilities.default): PlanRejection? = when {
            !PlanPublication.isValidId(p.id) || p.ops.any { !PlanPublication.isValidId(it.targetId) } -> PlanRejection.INVALID_ID
            p.ops.isEmpty() -> PlanRejection.EMPTY
            p.ops.size > MAX_OPS -> PlanRejection.TOO_MANY_OPS
            (p.note?.length ?: 0) > MAX_NOTE_LENGTH -> PlanRejection.NOTE_TOO_LONG
            else -> p.ops.mapNotNull { (it as? PlanOp.Add)?.workout ?: (it as? PlanOp.Replace)?.workout }
                .firstNotNullOfOrNull { unitProblem(it, caps) }
        }

        private fun unitProblem(unit: ScheduledWorkout, caps: DeviceCapabilities): PlanRejection? = when {
            !isIsoDate(unit.date) -> PlanRejection.INVALID_DATE
            WorkoutValidator.validate(unit.workout, caps).isNotEmpty() -> PlanRejection.INVALID_WORKOUT
            else -> null
        }

        /** Den ve tvaru `RRRR-MM-DD`: jiný tvar by se u diváků řadil a zobrazoval jinak a nejde ho exportovat. */
        fun isIsoDate(date: String): Boolean =
            date.length == ISO_DATE_LENGTH && runCatchingCancellable { java.time.LocalDate.parse(date) }.isSuccess

        /** Nejvýš tolik nevyřízených návrhů jednoho spolupracovníka k jednomu plánu. */
        const val MAX_OPEN_PER_AUTHOR = 30

        /**
         * Které jednotky návrh mění a kterých se od jeho výchozí verze dotkly jiné změny. Starší revize se z úložiště
         * mažou ([PlanHistory]); když mezi výchozí verzí návrhu a hlavou nějaká chybí, nevíme, co se v ní změnilo,
         * a bereme jako změněné vše, čeho se návrh týká: takový návrh se nikdy nepřenese tiše.
         */
        fun conflictDiff(p: ChangeProposal, head: PlanRevision, revisions: List<PlanRevision>): ConflictDiff {
            val proposed = p.ops.mapTo(LinkedHashSet()) { it.targetId }
            val later = revisions.filter { it.revision > p.baseRevision && it.revision <= head.revision }
            val since = later.flatMapTo(LinkedHashSet()) { it.touchedIds }
            // Výchozí verze novější než hlava (plán obnovený ze starší zálohy) je stejně neznámá jako smazaná historie.
            val complete = p.baseRevision == head.revision ||
                (p.baseRevision in 0 until head.revision && later.mapTo(HashSet()) { it.revision }.size.toLong() == head.revision - p.baseRevision)
            return ConflictDiff(head.revision, proposed, if (complete) since else since + proposed)
        }
    }
}

/** Kolik revizí plánu se uchovává. Každá revize nese celý plán, takže bez omezení by úložiště rostlo kvadraticky. */
object PlanHistory {
    const val KEEP_REVISIONS = 20

    /** Nejstarší revize, která se po uložení [head] ještě uchová; starší se smějí smazat. */
    fun oldestKept(head: Long): Long = head - KEEP_REVISIONS + 1
}

@Suppress("TooManyFunctions") // úplná implementace [PlanStore] pro testy
class InMemoryPlanStore(initial: PlanRevision, private val rights: MutableMap<Pair<String, String>, PlanRight> = mutableMapOf()) : PlanStore {
    private val revs = mutableListOf(initial)
    private val proposals = LinkedHashMap<String, Pair<ChangeProposal, ProposalStatus>>()
    private val reasons = HashMap<String, PlanRejection>()
    private val changedAt = HashMap<String, Long>()
    override fun head(planId: String) = revs.lastOrNull { it.planId == planId }
    override fun revisions(planId: String) = revs.filter { it.planId == planId }
    override fun saveRevision(r: PlanRevision) { revs += r }
    override fun saveProposal(p: ChangeProposal, status: ProposalStatus) {
        proposals[p.id] = p to status
        reasons -= p.id
        changedAt -= p.id
    }
    override fun proposal(id: String) = proposals[id]
    override fun rightOf(planId: String, authorId: String) = rights[planId to authorId]
    override fun proposals(planId: String) = proposals.values.filter { it.first.planId == planId }
    override fun planIds() = revs.map { it.planId }.distinct()
    override fun record(p: ChangeProposal, status: ProposalStatus, nowMs: Long, why: PlanRejection?) {
        saveProposal(p, status)
        if (why != null && status == ProposalStatus.REJECTED) reasons[p.id] = why
        changedAt[p.id] = nowMs
    }
    override fun rejections(planId: String) = reasons.filterKeys { proposals[it]?.first?.planId == planId }
    override fun decided(planId: String, nowMs: Long) = proposals(planId)
        .filter { (_, status) -> status == ProposalStatus.ACCEPTED || status == ProposalStatus.REJECTED }
        .map { (p, _) -> ProposalRetention.Decided(p.id, p.authorId, changedAt.getOrPut(p.id) { nowMs }) }
    override fun deleteProposals(ids: Collection<String>) {
        ids.forEach { proposals -= it; reasons -= it; changedAt -= it }
    }
    fun grant(planId: String, who: String, r: PlanRight) { rights[planId to who] = r }
    fun revoke(planId: String, who: String) { rights.remove(planId to who) }
}
