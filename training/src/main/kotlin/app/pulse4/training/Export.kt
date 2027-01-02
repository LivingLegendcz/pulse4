package app.pulse4.training

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.provider.ProviderError
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.Serializable

/** @property note poznámka k tréninku; nese značku, podle které export svůj trénink pozná */
data class RemoteWorkout(val id: String, val name: String, val signature: String, val note: String = "")
data class RemoteScheduled(val calendarId: String, val workoutId: String, val date: String)

/** Zápis do Garminu; implementuje neoficiální konektor (nebo budoucí oficiální Training API). */
interface GarminWorkoutApi {
    /** Seznam tréninků v knihovně k dohledání po nejasném zápisu; podpis ani poznámka v položkách být nemusí. */
    fun listWorkouts(): List<RemoteWorkout>
    /** Trénink včetně podpisu struktury (srovnatelného s [Workout.signature]); `null`, když v Garminu neexistuje. */
    fun getWorkout(id: String): RemoteWorkout?
    /** Vytvoří (existingId == null) nebo aktualizuje. [marker] jde do poznámky, aby šel trénink po nejasném timeoutu dohledat. */
    fun upsertWorkout(w: Workout, marker: String, existingId: String?): String
    fun listCalendar(date: String): List<RemoteScheduled>
    fun schedule(workoutId: String, date: String): String

    /** Smaže trénink z knihovny i z kalendáře; když už tam není, nic se neděje. */
    fun deleteWorkout(id: String)

    /**
     * Odebere položku kalendáře (trénink se v plánu přesunul na jiný den). Konektor, který to neumí, vyhodí
     * [UnsupportedOperationException]: starou položku pak uživatel smaže v Garmin Connect sám a export mu řekne kterou.
     */
    fun unschedule(calendarId: String): Unit = throw UnsupportedOperationException(tr("Konektor neumí odebrat položku kalendáře", "The connector cannot remove a calendar entry"))
    /** Požádá o odeslání do zařízení. Konektor, který to neumí, vyhodí [UnsupportedOperationException]; není to chyba exportu. */
    fun requestDeviceSync()
}

@Serializable
enum class ExportStep { VALIDATE, UPSERT, VERIFY_STORED, SCHEDULE, REQUEST_DEVICE }
@Serializable
enum class StepState { PENDING, DONE, FAILED, UNCERTAIN }

/** Co lze o stavu skutečně doložit; „přijetí hodinkami ověřeno“ jen s důkazem. */
enum class ExportLevel { LOCAL_ONLY, IN_GARMIN_CONNECT, SCHEDULED, DEVICE_REQUESTED, DEVICE_VERIFIED }

@Serializable
data class ExportRecord(
    val exportId: String,
    val planId: String,
    val revision: Long,
    val scheduledWorkoutId: String,
    val date: String,
    val garminWorkoutId: String? = null,
    val garminCalendarId: String? = null,
    /** Podpis, který jsme do Garminu zapsali; liší-li se podpis na straně Garminu, jde o externí změnu. */
    val exportedSignature: String? = null,
    val steps: Map<ExportStep, StepState> = ExportStep.entries.associateWith { StepState.PENDING },
    val message: String? = null,
    val deviceVerifiedEvidence: String? = null,
    /**
     * Vytvoření tréninku už bylo aspoň jednou odesláno. Dokud není známé [garminWorkoutId], mohl trénink v Garminu
     * vzniknout bez našeho vědomí (pád procesu mezi odpovědí a uložením), proto se před dalším vytvořením hledá značka.
     */
    val createAttempted: Boolean = false,
    /**
     * Dny, na které byl trénink v kalendáři Garmin Connect naplánovaný, než se v plánu přesunul. Položka tam mohla
     * zůstat: export ji po naplánování na nový den zkusí odebrat a den, kde se to nepovedlo, tu nechá, aby uživatel
     * věděl, co smazat ručně. Záznam ze starší verze pole nemá (prázdný seznam).
     */
    val staleDates: List<String> = emptyList(),
    /** Druh, pod kterým je trénink v účtu; `null` u záznamů ze starších verzí, ty posílaly vždy jeho vlastní. */
    val sentAs: WorkoutKind? = null,
    /** Totéž pro trénink předaný přes Bluetooth. */
    val deliveredAs: WorkoutKind? = null,
    /** Den, na který je trénink v kalendáři Coros. Po přesunu v plánu tam zůstává, smazat ho umí jen aplikace Coros. */
    val corosDate: String? = null,
) {
    /** Je v účtu pod stejným druhem, jaký má [w] mít v hodinkách teď? */
    fun fits(w: Workout): Boolean = (sentAs ?: w.kind) == w.watchKind

    /** Stav pro trénink, jak je v plánu teď: pro jiný den nebo jinou aktivitu v hodinkách to, co už se poslalo, neplatí. */
    fun current(sw: ScheduledWorkout): ExportRecord = movedTo(sw.date).let { r ->
        val w = sw.workout
        r.copy(
            steps = if (r.fits(w) || r.blocked) r.steps else ExportStep.entries.associateWith { StepState.PENDING },
            deviceVerifiedEvidence = r.deviceVerifiedEvidence.takeIf { (r.deliveredAs ?: w.kind) == w.watchKind },
        )
    }

    val blocked: Boolean get() = steps.values.any { it == StepState.UNCERTAIN }
    val level: ExportLevel get() = when {
        deviceVerifiedEvidence != null -> ExportLevel.DEVICE_VERIFIED
        steps[ExportStep.REQUEST_DEVICE] == StepState.DONE -> ExportLevel.DEVICE_REQUESTED
        steps[ExportStep.SCHEDULE] == StepState.DONE -> ExportLevel.SCHEDULED
        steps[ExportStep.UPSERT] == StepState.DONE && steps[ExportStep.VERIFY_STORED] == StepState.DONE -> ExportLevel.IN_GARMIN_CONNECT
        else -> ExportLevel.LOCAL_ONLY
    }
    /** Kdy hodinky trénink převzaly přes Bluetooth. */
    val deliveredAtMs: Long? get() = deviceVerifiedEvidence?.removePrefix(BLUETOOTH)?.toLongOrNull()
    val marker: String get() = "[p4-${exportId.take(6)}]"

    /**
     * Může mít trénink v kalendáři Garmin Connect položku na dni [date]? Ano, když známe její ID, nebo když se
     * plánování aspoň zkusilo (selhalo nebo skončilo nejistě) a položka tak mohla vzniknout bez našeho vědomí.
     */
    val mayHaveCalendarEntry: Boolean
        get() = garminCalendarId != null || (garminWorkoutId != null && steps[ExportStep.SCHEDULE] != StepState.PENDING)
    fun with(step: ExportStep, s: StepState, msg: String? = message) = copy(steps = steps + (step to s), message = msg)

    /**
     * Záznam pro trénink, který je v plánu na dni [newDate]. Když se den změnil, položka kalendáře z původního dne
     * už neplatí: kalendář i požadavek na zařízení se udělají znovu a původní den se zapamatuje k úklidu
     * ([staleDates]). Dřív se uložené ID položky přeneslo i na nový den a trénink se tam nikdy nenaplánoval.
     */
    fun movedTo(newDate: String): ExportRecord {
        if (newDate == date) return this
        return copy(
            date = newDate,
            garminCalendarId = null,
            staleDates = (if (mayHaveCalendarEntry) staleDates + date else staleDates).distinct().filter { it != newDate },
            steps = steps + (ExportStep.SCHEDULE to StepState.PENDING) + (ExportStep.REQUEST_DEVICE to StepState.PENDING),
            deviceVerifiedEvidence = null,
            message = null,
        )
    }

    companion object {
        /** Začátek [deviceVerifiedEvidence], za kterým je čas předání. */
        const val BLUETOOTH = "bluetooth "
    }
}

sealed interface ExportOutcome {
    val record: ExportRecord
    data class Finished(override val record: ExportRecord) : ExportOutcome
    /** Zastaveno: nejednoznačný výsledek. Žádná další mutace, dokud se výsledek neporovná. */
    data class NeedsVerification(override val record: ExportRecord) : ExportOutcome
    /** Trénink v Garminu byl změněn mimo aplikaci: porovnat, nepřepisovat automaticky. */
    data class ExternalChange(override val record: ExportRecord, val remote: RemoteWorkout) : ExportOutcome
    data class Failed(override val record: ExportRecord) : ExportOutcome
}

/**
 * Export je fronta kroků: validace → vytvoření/aktualizace → kontrola uloženého objektu → kalendář → požadavek na zařízení.
 * Bez idempotency klíče poskytovatele nelze předstírat exactly-once zápis: po timeoutu se nejdřív dohledá výsledek.
 *
 * [save] dostane záznam před prvním vzdáleným voláním a po každém kroku, takže po pádu procesu nebo nečekané chybě
 * zůstane uloženo, co už v Garminu vzniklo (ID tréninku, položka kalendáře) a podle čeho to dohledat (značka v poznámce).
 * Selže-li uložení ještě před prvním zápisem do Garminu, export se nezahájí.
 */
@Suppress("TooManyFunctions") // jedna malá funkce na krok exportu a na dohledání nejasného výsledku
class ExportRunner(
    private val api: GarminWorkoutApi,
    private val caps: DeviceCapabilities = DeviceCapabilities.default,
    private val save: (ExportRecord) -> Unit = {},
) {
    /** Průběžný stav jednoho běhu; každá změna se hned ukládá. */
    private inner class Progress(var r: ExportRecord) {
        fun set(next: ExportRecord): ExportRecord {
            r = next
            save(next)
            return next
        }
    }

    fun run(start: ExportRecord, w: Workout, forceOverwriteExternal: Boolean = false): ExportOutcome {
        val p = Progress(start)
        val out = try {
            steps(p, w, forceOverwriteExternal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderError) {
            ExportOutcome.Failed(p.r.copy(message = e.message))
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            // Např. nečekaný tvar odpovědi: poslední známý stav se uloží, aby další pokus nezaložil druhý trénink.
            // Jen technický detail; větu kolem něj skládá obrazovka v jazyce aplikace.
            ExportOutcome.Failed(p.r.copy(message = e.message ?: e.javaClass.simpleName))
        }
        save(out.record)
        return out
    }

    private fun steps(p: Progress, w: Workout, forceOverwriteExternal: Boolean): ExportOutcome {
        val stopped = stillUncertain(p, w)
            ?: validate(p, w)
            ?: upsert(p, w, forceOverwriteExternal)
            ?: verifyStored(p, w)
            ?: schedule(p)
        if (stopped != null) return stopped
        cleanStale(p)
        return requestDevice(p)
    }

    /** Nejednoznačný výsledek z minula: nejdřív ho jen čtením porovnat; dokud to nejde, žádná další mutace. */
    private fun stillUncertain(p: Progress, w: Workout): ExportOutcome? =
        if (p.r.blocked && !resolveUncertain(p, w)) ExportOutcome.NeedsVerification(p.r) else null

    /** 1) validace; záznam je uložen dřív, než se v Garminu cokoli změní. */
    private fun validate(p: Progress, w: Workout): ExportOutcome? {
        val problem = WorkoutValidator.validate(w, caps).firstOrNull()?.message
            ?: tr("Garmin Connect nemá typ tréninku pro tento sport", "Garmin Connect has no workout type for this sport").takeUnless { GarminWorkoutMapper.supports(w) }
        if (problem != null) return ExportOutcome.Failed(p.r.with(ExportStep.VALIDATE, StepState.FAILED, problem))
        p.set(p.r.with(ExportStep.VALIDATE, StepState.DONE, null))
        return null
    }

    /** 2) vytvoření / aktualizace; přeskočí se, když je v Garminu už tato verze tréninku. */
    private fun upsert(p: Progress, w: Workout, forceOverwriteExternal: Boolean): ExportOutcome? =
        if (p.r.steps[ExportStep.UPSERT] == StepState.DONE && p.r.exportedSignature == w.signature()) {
            null
        } else {
            externalChange(p, forceOverwriteExternal) ?: adoptByMarker(p, w) ?: dropOtherKind(p, w) ?: write(p, w)
        }

    /** Druh hotového tréninku Garmin změnit neumí: pro jinou aktivitu v hodinkách se starý smaže a založí se nový. */
    private fun dropOtherKind(p: Progress, w: Workout): ExportOutcome? {
        val id = p.r.garminWorkoutId?.takeUnless { p.r.fits(w) } ?: return null
        return try {
            api.deleteWorkout(id)
            p.set(
                p.r.copy(garminWorkoutId = null, garminCalendarId = null, exportedSignature = null, createAttempted = false, staleDates = emptyList())
                    .with(ExportStep.UPSERT, StepState.PENDING).with(ExportStep.VERIFY_STORED, StepState.PENDING).with(ExportStep.SCHEDULE, StepState.PENDING),
            )
            null
        } catch (e: ProviderError) {
            ExportOutcome.Failed(
                p.r.with(ExportStep.UPSERT, StepState.FAILED, tr(
                    "Dřívější podobu tréninku se nepodařilo z Garmin Connect smazat: ${e.message}",
                    "The earlier version of the workout could not be deleted from Garmin Connect: ${e.message}",
                )),
            )
        }
    }

    private fun externalChange(p: Progress, forceOverwriteExternal: Boolean): ExportOutcome? {
        val knownId = p.r.garminWorkoutId?.takeUnless { forceOverwriteExternal }
        val remote = knownId?.let { id -> runCatchingCancellable { api.getWorkout(id) }.getOrNull() }
        val changed = remote != null && p.r.exportedSignature != null && remote.signature != p.r.exportedSignature
        return if (remote != null && changed) ExportOutcome.ExternalChange(p.r, remote) else null
    }

    /** Dřívější pokus mohl trénink založit, aniž se stihlo uložit jeho ID: před dalším vytvořením dohledat podle značky. */
    private fun adoptByMarker(p: Progress, w: Workout): ExportOutcome? {
        if (p.r.garminWorkoutId != null || !p.r.createAttempted) return null
        return try {
            val found = stored(p.r.marker, w)
            if (found.size > 1) {
                ExportOutcome.NeedsVerification(
                    p.r.with(ExportStep.UPSERT, StepState.UNCERTAIN, tr(
                        "V Garminu je více tréninků se značkou ${p.r.marker}",
                        "There are several workouts in Garmin with the mark ${p.r.marker}",
                    )),
                )
            } else {
                found.singleOrNull()?.let { p.set(p.r.copy(garminWorkoutId = it.id)) }
                null
            }
        } catch (e: ProviderError) {
            ExportOutcome.Failed(
                p.r.with(ExportStep.UPSERT, StepState.FAILED, tr(
                    "Nelze ověřit, zda trénink v Garminu už existuje: ${e.message}",
                    "Cannot verify whether the workout already exists in Garmin: ${e.message}",
                )),
            )
        }
    }

    /**
     * Tréninky, které v Garminu založil tenhle export. Do verze 0.2.23 byla značka v názvu, teď je v poznámce; seznam ji
     * nést nemusí, proto se u stejnojmenných tréninků čte i detail. Kdyby Garmin poznámku neuložil, platí za založený
     * stejnojmenný trénink se stejnými kroky a bez poznámky: druhý takový by byl jen navíc.
     */
    private fun stored(marker: String, w: Workout): List<RemoteWorkout> {
        val all = api.listWorkouts()
        val named = all.filter { marker in it.name || marker in it.note }
        if (named.isNotEmpty()) return named
        // Verze 0.2.24 až 0.2.26 psaly název bez začátku „P4: “.
        val names = setOf(GarminWorkoutMapper.nameInGarmin(w), w.name.trim().take(GarminWorkoutMapper.MAX_NAME_LENGTH).trimEnd())
        val alike = all.filter { it.name in names }.mapNotNull { api.getWorkout(it.id) }
        return alike.filter { marker in it.note }.ifEmpty { alike.filter { it.note.isBlank() && it.signature == w.signature() }.take(1) }
    }

    private fun write(p: Progress, w: Workout): ExportOutcome? {
        if (p.r.garminWorkoutId == null) p.set(p.r.copy(createAttempted = true, sentAs = w.watchKind))
        return try {
            val id = api.upsertWorkout(w, p.r.marker, p.r.garminWorkoutId)
            p.set(p.r.copy(garminWorkoutId = id, exportedSignature = w.signature()).with(ExportStep.UPSERT, StepState.DONE, null))
            null
        } catch (e: ProviderError.Timeout) {
            afterUpsertTimeout(p, w)
        } catch (e: ProviderError) {
            ExportOutcome.Failed(p.r.with(ExportStep.UPSERT, StepState.FAILED, e.message))
        }
    }

    /** 3) kontrola uloženého objektu */
    private fun verifyStored(p: Progress, w: Workout): ExportOutcome? = try {
        val remote = api.getWorkout(requireNotNull(p.r.garminWorkoutId))
        when {
            // Trénink v Garminu už není (smazán mimo aplikaci): staré ID by blokovalo každý další export.
            // Se smazaným tréninkem zmizely i jeho položky v kalendáři; staré dny už nejde podle čeho dohledat.
            remote == null -> ExportOutcome.Failed(
                p.r.copy(garminWorkoutId = null, garminCalendarId = null, exportedSignature = null, createAttempted = true, staleDates = emptyList())
                    .with(ExportStep.UPSERT, StepState.PENDING)
                    .with(ExportStep.SCHEDULE, StepState.PENDING)
                    .with(ExportStep.VERIFY_STORED, StepState.FAILED, tr(
                        "Trénink v Garmin Connect nebyl nalezen; exportujte jej znovu",
                        "The workout was not found in Garmin Connect; export it again",
                    )),
            )
            remote.signature != w.signature() ->
                ExportOutcome.Failed(p.r.with(ExportStep.VERIFY_STORED, StepState.FAILED, tr("Uložený trénink neodpovídá odeslanému", "The saved workout does not match the one sent")))
            else -> {
                p.set(p.r.with(ExportStep.VERIFY_STORED, StepState.DONE, null))
                null
            }
        }
    } catch (e: ProviderError) {
        ExportOutcome.Failed(p.r.with(ExportStep.VERIFY_STORED, StepState.FAILED, e.message))
    }

    /**
     * 4) kalendář. Nejdřív se podívá, co na daném dni už je, aby nevznikl duplikát. Uložená položka platí, jen dokud
     * v kalendáři opravdu je (uživatel ji mohl v Garmin Connect smazat); jinak se přijme jediná položka tohoto
     * tréninku, nebo se naplánuje nová.
     */
    private fun schedule(p: Progress): ExportOutcome? = try {
        val workoutId = requireNotNull(p.r.garminWorkoutId)
        val existing = api.listCalendar(p.r.date).filter { it.workoutId == workoutId }
        val kept = existing.firstOrNull { it.calendarId == p.r.garminCalendarId } ?: existing.singleOrNull()
        if (kept == null && existing.size > 1) {
            ExportOutcome.NeedsVerification(p.r.with(ExportStep.SCHEDULE, StepState.UNCERTAIN, tr("V kalendáři je více položek", "There are several entries in the calendar")))
        } else {
            val calendarId = kept?.calendarId ?: api.schedule(workoutId, p.r.date)
            p.set(p.r.copy(garminCalendarId = calendarId).with(ExportStep.SCHEDULE, StepState.DONE, null))
            null
        }
    } catch (e: ProviderError.Timeout) {
        afterScheduleTimeout(p)
    } catch (e: ProviderError) {
        ExportOutcome.Failed(p.r.with(ExportStep.SCHEDULE, StepState.FAILED, e.message))
    }

    /**
     * Úklid po přesunutí tréninku: jeho položky na dřívějších dnech ([ExportRecord.staleDates]). Export nikdy
     * nezastaví, trénink už je naplánovaný na novém dni. Den, kde položku odebrat nejde (konektor to neumí, Garmin
     * neodpovídá), v záznamu zůstane a další export ho zkontroluje znovu; den, kde už nic není, se zapomene.
     */
    private fun cleanStale(p: Progress) {
        val workoutId = p.r.garminWorkoutId
        if (p.r.staleDates.isEmpty() || workoutId == null) return
        val left = p.r.staleDates.filter { day -> day != p.r.date && !clearDay(workoutId, day) }
        if (left != p.r.staleDates) p.set(p.r.copy(staleDates = left))
    }

    /**
     * `true`, když na dni [day] už žádná položka tréninku [workoutId] není. Úklid export nezastaví, ať selže jakkoli:
     * chyba služby, konektor, který odebrání neumí, i nečekaný tvar odpovědi nechají den v záznamu k příští kontrole.
     */
    private fun clearDay(workoutId: String, day: String): Boolean = try {
        api.listCalendar(day).filter { it.workoutId == workoutId }.forEach { api.unschedule(it.calendarId) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("SwallowedException") e: ProviderError) {
        false
    } catch (@Suppress("SwallowedException", "TooGenericExceptionCaught") e: RuntimeException) {
        false
    }

    /** 5) požadavek na zařízení (idempotentní; neznamená přijetí hodinkami) */
    private fun requestDevice(p: Progress): ExportOutcome = try {
        api.requestDeviceSync()
        ExportOutcome.Finished(p.r.with(ExportStep.REQUEST_DEVICE, StepState.DONE, null))
    } catch (@Suppress("SwallowedException") e: ProviderError) {
        onlyScheduled(p)
    } catch (@Suppress("SwallowedException") e: UnsupportedOperationException) {
        onlyScheduled(p)
    }

    private fun onlyScheduled(p: Progress): ExportOutcome {
        // Požadavek na zařízení neprošel, nebo ho konektor neumí. Trénink je uložený a naplánovaný, takže export je hotový na úrovni
        // „naplánováno“; do hodinek jej přenese jejich příští synchronizace s Garmin Connect. Není to chyba.
        return ExportOutcome.Finished(p.r.with(ExportStep.REQUEST_DEVICE, StepState.PENDING, DEVICE_SYNC_HINT))
    }

    /**
     * Záznam s nejednoznačným krokem: zkusí výsledek dohledat pouhým čtením. Vrací `true`, když je stav znovu
     * jednoznačný a export může pokračovat; `false`, když dohledat nejde (pak se nic dalšího nemění).
     */
    private fun resolveUncertain(p: Progress, w: Workout): Boolean = try {
        if (p.r.steps[ExportStep.UPSERT] == StepState.UNCERTAIN) resolveUpsert(p, w)
        if (p.r.steps[ExportStep.SCHEDULE] == StepState.UNCERTAIN) resolveSchedule(p)
        !p.r.blocked
    } catch (e: ProviderError) {
        false
    }

    private fun resolveUpsert(p: Progress, w: Workout) {
        val knownId = p.r.garminWorkoutId
        if (knownId != null) {
            // Aktualizace se buď propsala, nebo ne; v obou případech je stav znovu jednoznačný.
            val applied = api.getWorkout(knownId)?.signature == w.signature()
            p.set(
                if (applied) p.r.copy(exportedSignature = w.signature()).with(ExportStep.UPSERT, StepState.DONE, null)
                else p.r.with(ExportStep.UPSERT, StepState.PENDING, null),
            )
        } else {
            val found = stored(p.r.marker, w)
            when (found.size) {
                0 -> p.set(p.r.copy(createAttempted = false).with(ExportStep.UPSERT, StepState.PENDING, null))
                1 -> p.set(p.r.copy(garminWorkoutId = found.single().id).with(ExportStep.UPSERT, StepState.PENDING, null))
                else -> Unit // více tréninků se stejnou značkou: zůstává nejednoznačné
            }
        }
    }

    private fun resolveSchedule(p: Progress) {
        val found = api.listCalendar(p.r.date).filter { it.workoutId == p.r.garminWorkoutId }
        when (found.size) {
            0 -> p.set(p.r.with(ExportStep.SCHEDULE, StepState.PENDING, null))
            1 -> p.set(p.r.copy(garminCalendarId = found.single().calendarId).with(ExportStep.SCHEDULE, StepState.DONE, null))
            else -> Unit // více položek: zůstává nejednoznačné
        }
    }

    /** Po timeoutu zápisu tréninku: `null`, když se výsledek podařilo dohledat a export může pokračovat. */
    private fun afterUpsertTimeout(p: Progress, w: Workout): ExportOutcome? {
        val r = p.r
        val found = try { stored(r.marker, w) } catch (e: ProviderError) {
            return ExportOutcome.NeedsVerification(r.with(ExportStep.UPSERT, StepState.UNCERTAIN, tr("Timeout a výsledek nelze dohledat", "Timeout and the result cannot be found")))
        }
        return when {
            // Aktualizace existujícího objektu: ID už známe, jen výsledek nelze potvrdit.
            r.garminWorkoutId != null -> {
                val remote = runCatchingCancellable { api.getWorkout(r.garminWorkoutId) }.getOrNull()
                if (remote != null && remote.signature == w.signature()) {
                    p.set(r.copy(exportedSignature = w.signature()).with(ExportStep.UPSERT, StepState.DONE, null))
                    null
                } else {
                    ExportOutcome.NeedsVerification(r.with(ExportStep.UPSERT, StepState.UNCERTAIN, tr("Aktualizace po timeoutu nepotvrzena", "Update after a timeout not confirmed")))
                }
            }
            found.size == 1 -> {
                p.set(r.copy(garminWorkoutId = found.single().id, exportedSignature = w.signature()).with(ExportStep.UPSERT, StepState.DONE, null))
                null
            }
            found.isEmpty() -> ExportOutcome.Failed(r.with(ExportStep.UPSERT, StepState.FAILED, tr(
                "Timeout; trénink v Garminu nevznikl, opakování je bezpečné",
                "Timeout; the workout was not created in Garmin, repeating is safe",
            )))
            else -> ExportOutcome.NeedsVerification(r.with(ExportStep.UPSERT, StepState.UNCERTAIN, tr(
                "Po timeoutu nalezeno více shodných tréninků",
                "Several matching workouts were found after the timeout",
            )))
        }
    }

    /** Po timeoutu plánování: `null`, když položka v kalendáři vznikla (přijme se, žádné druhé naplánování). */
    private fun afterScheduleTimeout(p: Progress): ExportOutcome? {
        val r = p.r
        val found = try { api.listCalendar(r.date).filter { it.workoutId == r.garminWorkoutId } } catch (e: ProviderError) {
            return ExportOutcome.NeedsVerification(r.with(ExportStep.SCHEDULE, StepState.UNCERTAIN, tr("Timeout a kalendář nelze zkontrolovat", "Timeout and the calendar cannot be checked")))
        }
        return when (found.size) {
            1 -> {
                p.set(r.copy(garminCalendarId = found.single().calendarId).with(ExportStep.SCHEDULE, StepState.DONE, null))
                null
            }
            0 -> ExportOutcome.Failed(r.with(ExportStep.SCHEDULE, StepState.FAILED, tr(
                "Timeout; položka v kalendáři nevznikla, opakování je bezpečné",
                "Timeout; the calendar entry was not created, repeating is safe",
            )))
            else -> ExportOutcome.NeedsVerification(r.with(ExportStep.SCHEDULE, StepState.UNCERTAIN, tr("Po timeoutu nalezeno více položek", "Several entries were found after the timeout")))
        }
    }

    companion object {
        /** Informace u hotového exportu, když konektor neumí požádat o odeslání do hodinek. */
        val DEVICE_SYNC_HINT get() = tr(
            "Trénink je v kalendáři Garmin Connect. Do hodinek se přenese při jejich příští synchronizaci s Garmin Connect.",
            "The workout is in the Garmin Connect calendar. It reaches the watch at its next sync with Garmin Connect.",
        )
    }
}

