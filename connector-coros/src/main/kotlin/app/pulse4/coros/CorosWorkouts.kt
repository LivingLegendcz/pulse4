package app.pulse4.coros

import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.TargetSpec
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Proč trénink do Corosu poslat nejde. Coros by ho nepřijal, nebo by v hodinkách vypadal jinak. */
enum class CorosWorkoutIssue { SPORT, TARGET, EMPTY, DATE }

enum class CorosSent {
    ADDED,

    /** V kalendáři ten den už je, podruhé se neposílá. */
    ALREADY_THERE,

    /** Spojení se přerušilo a z kalendáře se nedá poznat, jestli trénink došel. Nesmí se poslat sám znovu. */
    UNKNOWN,
}

/** Trénink Pulse4 jako jeden trénink v kalendáři Corosu, odkud ho aplikace Coros předá hodinkám. */
object CorosWorkouts {
    /** Coros plánuje ode dneška na 90 dnů. */
    const val DAYS_AHEAD = 90L
    private const val MAX_REPEATS = 20
    private const val MAX_NAME = 100
    private const val PREFIX = "P4: "
    private val DAY = DateTimeFormatter.BASIC_ISO_DATE
    private val SPORTS = mapOf(Sport.RUNNING to 1, Sport.CYCLING to 2)
    private const val BY_DISTANCE = 1
    private const val BY_TIME = 2
    private const val UNTIL_BUTTON = 4
    private const val HEART_RATE = 1
    private const val PACE = 2

    fun nameIn(workout: Workout): String = (PREFIX + workout.name.trim()).take(MAX_NAME)

    @Suppress("ComplexCondition")
    fun issues(workout: Workout, date: LocalDate, today: LocalDate): Set<CorosWorkoutIssue> = buildSet {
        val steps = workout.nodes.flatMap { if (it is WorkoutNode.Repeat) it.steps else listOf(it as WorkoutNode.Step) }
        if (workout.sport !in SPORTS) add(CorosWorkoutIssue.SPORT)
        if (steps.isEmpty()) add(CorosWorkoutIssue.EMPTY)
        // Kódy pro výkon a kadenci nejsou nikde popsané; tempo dává smysl jen u běhu.
        if (steps.any { it.target is TargetSpec.Power || it.target is TargetSpec.Cadence || (it.target is TargetSpec.Pace && workout.sport != Sport.RUNNING) }) add(CorosWorkoutIssue.TARGET)
        if (date < today || date > today.plusDays(DAYS_AHEAD)) add(CorosWorkoutIssue.DATE)
    }

    fun course(workout: Workout): JsonObject = buildJsonObject {
        put("sportType", SPORTS.getValue(workout.sport))
        put("courseName", nameIn(workout))
        put("courseDescription", "Pulse4")
        put("sections", buildJsonArray {
            workout.nodes.forEach { node ->
                when (node) {
                    is WorkoutNode.Step -> add(section(node))
                    is WorkoutNode.Repeat -> repeats(node.count).forEach { count ->
                        add(buildJsonObject {
                            put("intervalGroup", true)
                            put("repeats", count)
                            put("sets", buildJsonArray { node.steps.forEach { add(section(it)) } })
                        })
                    }
                }
            }
        })
    }

    /** Skupina má v Corosu nejvýš 20 opakování; delší se rozdělí tak, aby žádná neměla jen jedno. */
    internal fun repeats(count: Int): List<Int> {
        val groups = (count + MAX_REPEATS - 1) / MAX_REPEATS
        return List(groups) { count / groups + if (it < count % groups) 1 else 0 }
    }

    @Suppress("MagicNumber") // kódy úseků Corosu
    private fun section(step: WorkoutNode.Step): JsonObject = buildJsonObject {
        put("sectionType", when (step.stepType) { StepType.WARMUP -> 1; StepType.WORK -> 2; StepType.RECOVERY, StepType.REST -> 3; StepType.COOLDOWN -> 4 })
        when (val d = step.duration) {
            is DurationSpec.Time -> { put("targetType", BY_TIME); put("targetValue", d.seconds) }
            is DurationSpec.Distance -> { put("targetType", BY_DISTANCE); put("targetValue", d.meters) }
            DurationSpec.LapButton -> put("targetType", UNTIL_BUTTON)
        }
        when (val t = step.target) {
            is TargetSpec.HeartRate -> intensity(HEART_RATE, t.minBpm, t.maxBpm)
            is TargetSpec.Pace -> intensity(PACE, t.minSecPerKm, t.maxSecPerKm)
            else -> Unit
        }
    }

    private fun JsonObjectBuilder.intensity(type: Int, from: Int, to: Int) {
        put("intensityType", type)
        put("intensityValueStart", from)
        put("intensityValueEnd", to)
    }

    /** Před voláním ověřte [issues]. Trénink se stejným názvem se na stejný den nepřidá dvakrát; smazat ho umí jen aplikace Coros. */
    fun send(client: CorosClient, workout: Workout, date: LocalDate): CorosSent {
        if (scheduled(client, workout, date)) return CorosSent.ALREADY_THERE
        return try {
            client.call(CorosTool.ADD_WORKOUT, buildJsonObject { put("date", DAY.format(date)); put("course", course(workout)) })
            CorosSent.ADDED
        } catch (e: CorosRefusedException) {
            throw e
        } catch (e: CorosSignedOutException) {
            throw e
        } catch (_: IOException) {
            val arrived = try {
                scheduled(client, workout, date)
            } catch (_: IOException) {
                false
            }
            if (arrived) CorosSent.ADDED else CorosSent.UNKNOWN
        }
    }

    private fun scheduled(client: CorosClient, workout: Workout, date: LocalDate): Boolean {
        val day = DAY.format(date)
        val name = Regex("""(?<![\p{L}\d])${Regex.escape(nameIn(workout))}(?![\p{L}\d])""")
        return name.containsMatchIn(client.call(CorosTool.SCHEDULE, buildJsonObject { put("startDate", day); put("endDate", day) }))
    }
}
