package app.pulse4.android.di

import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.isPlanOnly
import app.pulse4.ui.PlanShareEditor
import java.time.LocalDate
import java.util.UUID

/**
 * Sdílení vlastního tréninkového plánu (H2-04). Každé sdílení je samostatný grant s právem k plánu, uložený běžnou
 * cestou grantů ([ShareService.saveGrantWithPolicy]): dospělý ho uloží hned, nezletilý požádá zákonného zástupce.
 * Kopii plánu pak divákům posílá plánovač sdílení ([PlanPublisher]); zastavení sdílení kopii u příjemce odebere.
 */
class PlanSharing internal constructor(
    private val share: ShareService,
    private val selfIdProvider: () -> String,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    /** Aktivní sdílení plánu [planId]. */
    fun shares(planId: String): List<ShareGrant> = PlanShareEditor.sharesOf(planId, share.grants(), selfIdProvider())

    /** Kdo plán dostává a s jakým právem. */
    fun audience(planId: String): Map<String, PlanRight> = PlanShareEditor.audience(planId, shares(planId), share.groups())

    /** Nové sdílení s vybranými kontakty. Nezletilý dostane [ConsentPendingException]: o sdílení rozhodne zástupce. */
    fun shareWith(planId: String, recipients: Set<String>, right: PlanRight, today: LocalDate, nowMs: Long): Result<ShareGrant> {
        val grant = PlanShareEditor.direct(newId(), selfIdProvider(), planId, recipients, right, today, nowMs)
            ?: return Result.failure(IllegalArgumentException("Vyberte aspoň jeden kontakt."))
        return save(grant, nowMs)
    }

    /** Nové sdílení se všemi potvrzenými členy kruhu [groupId]. */
    fun shareWithCircle(planId: String, groupId: String, right: PlanRight, today: LocalDate, nowMs: Long): Result<ShareGrant> {
        val grant = share.groups()[groupId]?.let { PlanShareEditor.circle(newId(), selfIdProvider(), planId, it, right, today, nowMs) }
            ?: return Result.failure(IllegalStateException("V kruhu není nikdo, s kým by šlo plán sdílet."))
        return save(grant, nowMs)
    }

    /** Jiné právo u existujícího sdílení. Snížení práva projde vždy; zvýšení nezletilému schvaluje zástupce. */
    fun changeRight(grantId: String, planId: String, right: PlanRight, nowMs: Long): Result<ShareGrant> {
        val existing = shares(planId).firstOrNull { it.id == grantId }
            ?: return Result.failure(IllegalArgumentException("Sdílení plánu nenalezeno."))
        return save(PlanShareEditor.withRight(existing, planId, right), nowMs)
    }

    /** Zastaví sdílení: čekající kopie se zruší a příjemce dostane žádost o odebrání své kopie plánu. */
    fun stop(grantId: String, nowMs: Long) {
        val grant = share.grants().firstOrNull { it.id == grantId && it.isPlanOnly } ?: return
        share.revoke(grant.id, nowMs)
        share.flushPlanNotifications(nowMs)
        share.scheduleShare()
    }

    private fun save(grant: ShareGrant, nowMs: Long): Result<ShareGrant> =
        share.saveGrantWithPolicy(grant).onSuccess { share.flushPlanNotifications(nowMs) }
}
