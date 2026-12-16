package app.pulse4.ui

import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.ChartSeries

/**
 * Sdílené grafy jako body na vlastní časové ose. Každá řada je u odesílatele zředěná zvlášť, takže i-tý bod jedné řady
 * nepatří k i-tému bodu jiné. Bod vznikne pro každý čas, který se v některé řadě vyskytuje, a nese jen hodnoty, které
 * v tom čase opravdu byly naměřené. Poloha a vzdálenost se nedoplňují: sdílená trasa časy nemá.
 */
object SharedActivityTrack {
    fun fromCharts(charts: List<ChartSeries>?): List<TrackPoint> {
        val byTime = sortedMapOf<Long, TrackPoint>()
        for (series in charts.orEmpty()) {
            for ((tMs, value) in series.points) {
                val base = byTime[tMs] ?: TrackPoint(tMs = tMs)
                byTime[tMs] = withValue(base, series.name, value)
            }
        }
        return byTime.values.toList()
    }

    @Suppress("CyclomaticComplexMethod")
    private fun withValue(p: TrackPoint, name: String, v: Double): TrackPoint = when (name) {
        "heartRate" -> p.copy(heartRate = v.toInt())
        "speed" -> p.copy(speedMps = v)
        "elevation" -> p.copy(elevationM = v)
        "cadence" -> p.copy(cadence = v.toInt())
        "power" -> p.copy(powerW = v.toInt())
        "strideLength" -> p.copy(strideLengthM = v)
        "verticalOscillation" -> p.copy(verticalOscillationCm = v)
        "groundContactTime" -> p.copy(groundContactTimeMs = v)
        "verticalRatio" -> p.copy(verticalRatioPct = v)
        "stamina" -> p.copy(staminaPct = v)
        "performanceCondition" -> p.copy(performanceCondition = v.toInt())
        else -> p
    }
}
