package app.pulse4.ui

import app.pulse4.domain.tr

/**
 * Short, plain-language explanations for the (i) button of charts: what the chart shows in everyday
 * terms without jargon or repeating individual legend lines. Never adds medical thresholds.
 */
enum class ChartKey {
    METRIC_HISTORY_LINE,
    METRICS_CORRELATION,
    METRICS_CORRELATION_NORMALIZED,
    WEIGHT_COMPOSITION_STACKED_AREA,
    BODY_COMPOSITION_BAR,
    SEGMENTAL_TABLE,
    SLEEP_STAGES_BAR,
    ECG_STRIP,
    ACTIVITY_TELEMETRY_CURVES,
    ACTIVITY_COMPARE_CHANNEL,
    ACTIVITY_COMPARE_ROUTES,
    GROUP_COMPARE,
}

data class ChartInfo(
    val key: ChartKey,
    val title: String,
    val intro: String,
    val bullets: List<String> = emptyList(),
) {
    /** Whole dialog as text (tests, accessibility, logs). */
    fun plainText(): String = buildList {
        add(title)
        add(intro)
        bullets.forEach { add("• $it") }
    }.joinToString("\n")
}

/** Per-chart context that adds an optional short note when extra visual elements are drawn. */
data class ChartInfoOptions(
    val hasBand: Boolean = false,
    val hasSecondary: Boolean = false,
    val secondaryLabel: String = "",
    val isScatter: Boolean = false,
)

object ChartInfoTexts {

    val DIALOG_CLOSE get() = tr("Rozumím", "Got it")
    val BUTTON_DESCRIPTION get() = tr("Vysvětlení grafu", "Chart explanation")

    fun build(
        key: ChartKey,
        options: ChartInfoOptions = ChartInfoOptions(),
    ): ChartInfo = when (key) {
        ChartKey.METRIC_HISTORY_LINE -> metricLine(options)
        ChartKey.METRICS_CORRELATION -> ChartInfo(
            key = key,
            title = tr("Porovnání vývoje", "Trends compared"),
            intro = tr(
                "Ukazuje společně vývoj vybraných hodnot v čase, abyste na první pohled viděli, jak se mění spolu (např. když roste váha, jestli přibývají svaly nebo tuk).",
                "Shows how the chosen values develop together over time, so you can see at a glance how they change with each other (for example whether muscle or fat grows when your weight goes up).",
            ),
            bullets = listOf(
                tr(
                    "V režimu Jen tvar změn ukazuje graf jen to, kdy která hodnota roste nebo klesá – ne jejich skutečnou výšku vůči sobě.",
                    "In the Shape of changes only mode the chart shows only when each value rises or falls – not their actual height relative to each other.",
                )
            ),
        )
        ChartKey.METRICS_CORRELATION_NORMALIZED -> ChartInfo(
            key = key,
            title = tr("Porovnání změn (0–100 %)", "Changes compared (0–100 %)"),
            intro = tr(
                "Ukazuje jen směr změn jednotlivých hodnot v čase. Každá křivka je roztažená od svého nejnižšího (0 %) po nejvyšší (100 %) bod, takže můžete porovnat i různé jednotky.",
                "Shows only the direction of change of each value over time. Each curve is stretched from its lowest (0 %) to its highest (100 %) point, so you can compare different units too.",
            ),
        )
        ChartKey.WEIGHT_COMPOSITION_STACKED_AREA -> ChartInfo(
            key = key,
            title = tr("Z čeho se skládá váha", "What your weight is made of"),
            intro = tr(
                "Horní čára ukazuje vaši celkovou váhu v čase a barevné plochy pod ní ukazují podíl svalů a tuku.\n\nDenní výkyvy složení způsobuje hlavně hydratace, sledujte proto změny za týdny.",
                "The top line shows your total weight over time and the coloured areas below it show the share of muscle and fat.\n\nDaily swings in composition are caused mainly by hydration, so follow changes over weeks.",
            ),
            bullets = listOf(
                tr(
                    "Režim Detail změn přiblíží malé výkyvy váhy (výška barev je orientační); režim Od nuly ukazuje skutečný poměr z celé váhy.",
                    "The Detail of changes mode zooms in on small swings in weight (the height of the colours is only indicative); the From zero mode shows the true share of your whole weight.",
                )
            ),
        )
        ChartKey.BODY_COMPOSITION_BAR -> ChartInfo(
            key = key,
            title = tr("Složení těla", "Body composition"),
            intro = tr(
                "Ukazuje, jak velkou část vaší poslední naměřené váhy tvoří svaly, tuk a kosti.",
                "Shows how much of your last measured weight is muscle, fat and bone.",
            ),
        )
        ChartKey.SEGMENTAL_TABLE -> ChartInfo(
            key = key,
            title = tr("3D složení podle částí těla", "3D composition by body part"),
            intro = tr(
                "3D postava se tvaruje podle naměřených svalů, tuku a viscerálního tuku v rukou, trupu a nohou.",
                "The 3D figure is shaped by your measured muscle, fat and visceral fat in the arms, trunk and legs.",
            ),
            bullets = listOf(
                tr(
                    "Tažením ji otočíte o 360°, klepnutím vyberete část těla a posuvníkem si přehrajete proměnu v čase.",
                    "Drag to turn it 360°, tap to choose a body part and use the slider to play the change over time.",
                ),
            ),
        )
        ChartKey.SLEEP_STAGES_BAR -> ChartInfo(
            key = key,
            title = tr("Fáze spánku", "Sleep stages"),
            intro = tr(
                "Ukazuje rozdělení poslední noci na hluboký spánek, snění (REM), lehký spánek a probuzení.",
                "Shows how last night was split into deep sleep, dreaming (REM), light sleep and awakenings.",
            ),
        )
        ChartKey.ECG_STRIP -> ChartInfo(
            key = key,
            title = tr("Orientační EKG křivka", "Illustrative ECG curve"),
            intro = tr(
                "Jde jen o ukázkový obrázek EKG vlny, ne o váš skutečný záznam. Naměřené výsledky jsou uvedeny nad obrázkem.",
                "This is only a sample picture of an ECG wave, not your actual recording. The measured results are shown above the picture.",
            ),
        )
        ChartKey.ACTIVITY_TELEMETRY_CURVES -> ChartInfo(
            key = key,
            title = tr("Průběh aktivity", "Course of the activity"),
            intro = tr(
                "Ukazuje, jak se během aktivity měnily naměřené hodnoty (např. tep nebo tempo) podle času nebo vzdálenosti.",
                "Shows how the measured values (e.g. heart rate or pace) changed during the activity by time or distance.",
            ),
        )
        ChartKey.ACTIVITY_COMPARE_CHANNEL -> ChartInfo(
            key = key,
            title = tr("Porovnání aktivit", "Activity comparison"),
            intro = tr(
                "Porovnává průběh vybrané hodnoty (např. tepu nebo tempa) u více aktivit od startu do cíle.",
                "Compares the course of a chosen value (e.g. heart rate or pace) in several activities from start to finish.",
            ),
        )
        ChartKey.ACTIVITY_COMPARE_ROUTES -> ChartInfo(
            key = key,
            title = tr("Porovnání tras na mapě", "Routes compared on the map"),
            intro = tr("Zobrazuje GPS trasy vybraných aktivit přes sebe na jedné mapě.", "Shows the GPS routes of the chosen activities over each other on one map."),
        )
        ChartKey.GROUP_COMPARE -> ChartInfo(
            key = key,
            title = tr("Porovnání v kruhu", "Comparison in the circle"),
            intro = tr(
                "Porovnává vývoj vybrané hodnoty mezi vámi a ostatními členy kruhu, kteří ji s vámi sdílí.",
                "Compares how a chosen value develops for you and for the other circle members who share it with you.",
            ),
        )
    }

    private fun metricLine(o: ChartInfoOptions): ChartInfo {
        val bullets = buildList {
            if (o.hasBand) {
                add(tr("Světlý pruh na pozadí ukazuje vaše obvyklé rozmezí za toto období.", "The light band in the background shows your usual range for this period."))
            }
            if (o.hasSecondary) {
                val label = o.secondaryLabel.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                add(tr("Druhá čára slouží pro porovnání$label.", "The second line is for comparison${label}."))
            }
            if (o.isScatter) {
                add(tr("Jednotlivé body ukazují naměřené hodnoty.", "The individual points show measured values."))
            }
        }
        return ChartInfo(
            key = ChartKey.METRIC_HISTORY_LINE,
            title = tr("Vývoj v čase", "Trend over time"),
            intro = tr("Ukazuje, jak se hodnota měnila během vybraného období.", "Shows how the value changed during the selected period."),
            bullets = bullets,
        )
    }
}
