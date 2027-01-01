package app.pulse4.android.data

import androidx.room.execSQL
import androidx.room.useWriterConnection
import app.pulse4.domain.MetricType
import app.pulse4.withings.HcKind

/**
 * Totéž měření hodinek Withings může přijít dvakrát: přímo přes Bluetooth a později z účtu. Který řádek se započítá,
 * rozhodne databáze hned při zápisu (stejně jako [HealthConnectPrecedence]), ať přijde první kterýkoli:
 * - kroky: vyšší stav dne, protože účet bývá pozadu a hodinky nemusí mít celý den,
 * - spánek, klidový tep a dech: účet, jakmile danou noc má (přidává skóre a konečné fáze),
 * - tep: průběh z hodinek místo jediného denního průměru z účtu,
 * - kyslík v krvi: průběh z hodinek, pokud pokrývá čas měření z účtu.
 */
internal object WithingsWatchPrecedence {
    private const val ACCOUNT = "WITHINGS_API"
    private const val WATCH = "WITHINGS_DIRECT"
    private val sleep = HcKind.SLEEP.types.joinToString { "'${it.name}'" }
    private val nightly = listOf(MetricType.RESTING_HEART_RATE, MetricType.RESPIRATION).joinToString { "'${it.name}'" }

    /** Řádek [alias] s denním průměrem tepu z účtu; tep naměřený váhou při vážení se neskrývá. */
    private fun dayAverage(alias: String) = "$alias.provider = '$ACCOUNT' AND $alias.type = 'HEART_RATE' AND $alias.origin LIKE 'withings:activity%'"

    private fun within(point: String, window: String) =
        "$point.startUtcMs BETWEEN $window.startUtcMs - 60000 AND COALESCE($window.endUtcMs, $window.startUtcMs) + 60000"

    /** Přebíjí řádek z účtu `a` řádek z hodinek `w` téhož dne? Jinak platí opak, pokud si vůbec odporují. */
    private val accountWins = "((a.type = 'STEPS' AND w.type = 'STEPS' AND a.value >= w.value) OR " +
        "(a.type = 'SLEEP_DURATION' AND w.type IN ($sleep)) OR (a.type IN ($nightly) AND w.type = a.type))"
    private val watchWins = "((a.type = 'STEPS' AND w.type = 'STEPS' AND a.value < w.value) OR (${dayAverage("a")} AND w.type = 'HEART_RATE') OR " +
        "(a.type = 'SPO2' AND w.type = 'SPO2' AND ${within("a", "w")}))"

    /** [mine] je právě zapsaný řádek, [other] druhý zdroj; [iWin] a [otherWins] jsou podmínky nad `a` a `w`. */
    private fun trigger(name: String, mine: String, other: String, provider: String, otherProvider: String, iWin: String, otherWins: String): String {
        fun pairs(rule: String) = "FROM observation $mine JOIN observation $other ON $other.localDate = $mine.localDate AND $other.provider = '$otherProvider' " +
            "AND $other.deleted = 0 WHERE $mine.id = NEW.id AND $rule"
        return "CREATE TRIGGER IF NOT EXISTS withings_watch_v1_$name AFTER INSERT ON observation " +
            "WHEN NEW.provider = '$provider' AND NEW.deleted = 0 AND NEW.localDate IS NOT NULL BEGIN " +
            "UPDATE observation SET deleted = 1 WHERE id IN (SELECT $other.id ${pairs(iWin)}); " +
            "UPDATE observation SET deleted = 1 WHERE id = NEW.id AND EXISTS (SELECT 1 ${pairs(otherWins)}); END"
    }

    suspend fun install(db: AppDatabase) {
        HealthConnectPrecedence.install(db)
        db.useWriterConnection { conn ->
            conn.execSQL(trigger("account", "a", "w", ACCOUNT, WATCH, iWin = accountWins, otherWins = watchWins))
            conn.execSQL(trigger("watch", "w", "a", WATCH, ACCOUNT, iWin = watchWins, otherWins = accountWins))
        }
    }
}
