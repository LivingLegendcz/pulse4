package app.pulse4.android.brand

import android.content.Context
import android.content.Intent
import android.net.Uri
import app.pulse4.android.net.readBytesBounded
import app.pulse4.android.net.secureHttpClient
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandProblem
import app.pulse4.coros.CorosDriver
import app.pulse4.coros.CorosHttp
import app.pulse4.coros.CorosRequest
import app.pulse4.coros.CorosResponse
import app.pulse4.coros.CorosSent
import app.pulse4.coros.CorosWorkoutIssue
import app.pulse4.coros.CorosWorkouts
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import app.pulse4.training.Workout
import java.time.LocalDate
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val TAG = "Coros"

internal fun corosDriver(context: Context) = CorosDriver(
    OkCoros(),
    open = { url -> context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
    page = {
        """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Pulse4</title>
        <body style="font:20px sans-serif;background:#080e18;color:#fff;padding:2em"><p>""" +
            tr("Hotovo. Vraťte se do Pulse4, připojení se dokončí tam.", "Done. Return to Pulse4, the connection finishes there.") + "</p>"
    },
    log = { PLog.i(TAG) { it } },
)

/** Účet je připojený a přihlášení platí. */
internal val BrandSourceService.signedIn: Boolean get() = state().let { it.source != null && it.problem != BrandProblem.SIGN_IN }

/** Pošle trénink do kalendáře Coros. Vrací, jestli tam je, a co k tomu říct uživateli. */
internal suspend fun BrandSourceService.sendWorkout(workout: Workout, day: LocalDate, today: LocalDate): Pair<Boolean, String?> {
    val issue = CorosWorkouts.issues(workout, day, today).minOrNull()
    if (issue != null) return false to issue.text()
    return try {
        when ((driver as CorosDriver).send(memory, workout, day)) {
            CorosSent.ADDED -> true to null
            CorosSent.ALREADY_THERE -> true to tr(
                "V kalendáři Coros už byl, podruhé se neposlal. Pokud jste ho změnili, smažte ho v aplikaci Coros a pošlete znovu.",
                "It was already in the COROS calendar and was not sent twice. If you changed it, delete it in the COROS app and send it again.",
            )
            CorosSent.UNKNOWN -> false to tr(
                "Spojení se přerušilo. Podívejte se do kalendáře v aplikaci Coros, jestli tam trénink je, a teprve potom ho pošlete znovu.",
                "The connection dropped. Check the calendar in the COROS app for the workout before you send it again.",
            )
        }
    } catch (e: BrandException) {
        PLog.w(TAG) { "workout not sent: ${e.problem} ${e.message}" }
        false to if (e.problem == BrandProblem.SIGN_IN) tr("Přihlášení ke Corosu už neplatí. Připojte účet znovu v Nastavení.", "The COROS sign-in is no longer valid. Connect the account again in Settings.")
        else tr("Coros teď neodpovídá nebo trénink nepřijal. Zkuste to později.", "COROS is not responding or did not accept the workout. Try again later.")
    }
}

private fun CorosWorkoutIssue.text() = when (this) {
    CorosWorkoutIssue.SPORT -> tr("Do kalendáře Coros jde takhle poslat jen běh a kolo.", "Only running and cycling workouts can be sent to the COROS calendar this way.")
    CorosWorkoutIssue.TARGET -> tr("Coros takhle přijme jen cíl podle tepu, u běhu i podle tempa.", "COROS only accepts heart rate targets this way, and pace targets for running.")
    CorosWorkoutIssue.EMPTY -> tr("Trénink nemá žádný krok.", "The workout has no steps.")
    CorosWorkoutIssue.DATE -> tr("Coros přijme trénink nejvýš 90 dní dopředu.", "COROS accepts workouts at most 90 days ahead.")
}

private class OkCoros(private val client: OkHttpClient = secureHttpClient()) : CorosHttp {
    override fun send(request: CorosRequest): CorosResponse {
        val body = request.body?.toByteArray()?.toRequestBody(request.contentType?.toMediaType())
        val call = Request.Builder().url(request.url).method(request.method, body).apply { request.headers.forEach { (k, v) -> header(k, v) } }.build()
        return client.newCall(call).execute().use { CorosResponse(it.code, it.headers.toMap(), it.body.readBytesBounded(MAX_BYTES)) }
    }

    private companion object {
        /** Nejdelší aktivity mají jednotky megabajtů. */
        const val MAX_BYTES = 32 * 1024 * 1024
    }
}
