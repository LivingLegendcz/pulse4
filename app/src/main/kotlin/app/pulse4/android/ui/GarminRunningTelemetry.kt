@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.analytics.BestEffort
import app.pulse4.analytics.RunningDynamicsModel
import app.pulse4.android.R
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.tr
import app.pulse4.physio.HrMaxReference
import app.pulse4.ui.Channel
import app.pulse4.ui.TrainingEffectText

enum class TelemetryTopic {
    TRAINING_EFFECT,
    STAMINA,
    PERFORMANCE_CONDITION,
    CADENCE,
    STRIDE_LENGTH,
    GROUND_CONTACT_TIME,
    GROUND_CONTACT_BALANCE,
    VERTICAL_OSCILLATION,
    VERTICAL_RATIO,
    RELATIVE_EFFORT,
    GAP,
    BEST_EFFORTS,
    HEART_RATE,
    SPEED,
    ELEVATION,
    POWER,
    HR_ZONES,
    POWER_ZONES,
    RUNNING_DYNAMICS,
    LAPS
}

data class TelemetryInfoContent(
    val title: String,
    val subtitle: String,
    val description: String,
    val benchmark: String? = null,
    val howToUse: String? = null,
)

fun getTelemetryTopicContent(topic: TelemetryTopic): TelemetryInfoContent = when (topic) {
    TelemetryTopic.TRAINING_EFFECT -> TelemetryInfoContent(
        title = tr("Tréninkový přínos (Training Effect)", "Training Effect"),
        subtitle = tr("Co trénink rozvíjel: vytrvalost a rychlost", "What the workout developed: endurance and speed"),
        description = tr(
            "Jak silně trénink zapůsobil na vaši kondici, na stupnici 0 až 5.\n\n• Aerobní: vytrvalost a schopnost dlouho pracovat s tuky jako palivem.\n• Anaerobní: rychlost, výbušná síla a výkon při zakyselení svalů.\n\nSvítící bod v mapě ukazuje, co z toho trénink rozvíjel víc.",
            "How strongly the workout affected your fitness, on a scale from 0 to 5.\n\n• Aerobic: endurance and the ability to burn fat as fuel for a long time.\n• Anaerobic: speed, explosive strength and performance with acidic muscles.\n\nThe glowing dot in the map shows which of the two the workout developed more.",
        ),
        benchmark = tr(
            "• 1,0–1,9: regenerace\n• 2,0–2,9: udržení a stavba základní vytrvalosti\n• 3,0–3,9: zlepšení tempa a VO2 Max\n• 4,0–4,9: výrazný podnět, třeba závod nebo intervaly\n• 5,0: přepětí, potřebuje delší odpočinek",
            "• 1.0–1.9: recovery\n• 2.0–2.9: maintaining and building base endurance\n• 3.0–3.9: improving tempo and VO2 Max\n• 4.0–4.9: strong stimulus, such as a race or intervals\n• 5.0: overreaching, needs a longer rest",
        ),
        howToUse = tr(
            "Asi 80 % tréninku má být lehký aerobní základ (2,0–3,0). Zbytek doplňte ostrými intervaly.",
            "About 80 % of your training should be an easy aerobic base (2.0–3.0). Fill the rest with hard intervals.",
        )
    )
    TelemetryTopic.STAMINA -> TelemetryInfoContent(
        title = tr("Garmin Stamina (Výdrž)", "Garmin Stamina"),
        subtitle = tr("Kolik energie máte právě teď a kolik celkem", "How much energy you have right now and in total"),
        description = tr(
            "Odhad hodinek, jak během aktivity ubývá energie.\n\n# Okamžitá výdrž\nKolik síly máte právě teď na zrychlení. V zónách Z4 a Z5 rychle klesá, v klusu nebo chůzi se vrací.\n\n# Potenciální výdrž\nKolik energie vám celkem zbývá. Klesá pomalu s délkou aktivity a během běhu se nevrátí.",
            "The watch's estimate of how your energy is used up during the activity.\n\n# Current stamina\nHow much you have right now for a surge. It drops quickly in zones Z4 and Z5 and comes back when you jog or walk.\n\n# Potential stamina\nHow much energy you have left in total. It falls slowly with the length of the activity and does not come back during the run.",
        ),
        benchmark = tr(
            "• 100 %: odpočatý start\n• 50 %: polovina celkové energie\n• 0 % okamžité: už nejde zrychlit\n• 0 % potenciální: úplné vyčerpání",
            "• 100 %: a rested start\n• 50 %: half of your total energy\n• 0 % current: you cannot speed up any more\n• 0 % potential: complete exhaustion",
        ),
        howToUse = tr(
            "V půlmaratonu a maratonu držte tempo tak, aby okamžitá výdrž klesla výrazně pod potenciální až v závěru.",
            "In a half marathon or marathon hold a pace at which current stamina falls well below potential only near the end.",
        )
    )
    TelemetryTopic.PERFORMANCE_CONDITION -> TelemetryInfoContent(
        title = tr("Aktuální forma (Performance Condition)", "Current form (Performance Condition)"),
        subtitle = tr("Jak se vám dnes běží proti obvyklému stavu (-5 až +5)", "How you are running today compared with usual (-5 to +5)"),
        description = tr(
            "Objeví se po prvních 6 až 10 minutách běhu.\n\nHodinky srovnají vaše tempo a tep s tím, co je u vás dlouhodobě obvyklé.",
            "It appears after the first 6 to 10 minutes of running.\n\nThe watch compares your pace and heart rate with what is usual for you in the long term.",
        ),
        benchmark = tr(
            "• +4 až +5: špičkový den, tep je mnohem nižší než obvykle\n• +1 až +3: dobrá forma\n• 0: obvyklý výkon\n• −1 až −3: lehká únava, málo pití nebo horko\n• −4 až −5: tep je mnohem vyšší než obvykle (únava, horko, nemoc)",
            "• +4 to +5: a peak day, heart rate is far below usual\n• +1 to +3: good form\n• 0: usual performance\n• −1 to −3: slight fatigue, dehydration or heat\n• −4 to −5: heart rate is far above usual (fatigue, heat, illness)",
        ),
        howToUse = tr(
            "Hodnotu počítají hodinky Garmin pro daný běh. Jedna hodnota z jednoho běhu nevypovídá o dlouhodobém stavu ani o přetrénování.",
            "The value is calculated by the Garmin watch for this run. One value from one run says nothing about your long-term condition or overtraining.",
        )
    )
    TelemetryTopic.CADENCE -> TelemetryInfoContent(
        title = tr("Kadence (Frekvence kroků)", "Cadence (step rate)"),
        subtitle = tr("Počet kroků za minutu (spm)", "Steps per minute (spm)"),
        description = tr(
            "Kadence udává celkový počet kroků obou nohou za minutu. Rychlejší frekvence kroků s kratším dopadem šetří klouby a snižuje brzdné síly při došlapu.",
            "Cadence is the total number of steps of both feet per minute. A quicker step rate with a shorter landing spares the joints and reduces braking forces at footstrike.",
        ),
        benchmark = tr(
            "• Pod 153: nízká (červená), krok bývá zbytečně dlouhý\n• 153–163: mírná (oranžová)\n• 164–173: dobrá (zelená), běžná u rekreačních běžců\n• 174–183: výborná (modrá)\n• Nad 183: špičková (fialová), rychlé tempo a sprint",
            "• Below 153: low (red), the stride tends to be too long\n• 153–163: moderate (orange)\n• 164–173: good (green), typical for recreational runners\n• 174–183: excellent (blue)\n• Above 183: top (purple), fast pace and sprint",
        ),
        howToUse = tr(
            "Cílem pro většinu běžců je držet frekvenci mezi 165 až 180 spm i při pomalejším regeneračním tempu.",
            "Most runners should aim to keep their cadence between 165 and 180 spm even at an easier recovery pace.",
        )
    )
    TelemetryTopic.STRIDE_LENGTH -> TelemetryInfoContent(
        title = tr("Délka kroku", "Stride length"),
        subtitle = tr("Vzdálenost mezi dvěma po sobě jdoucími došlapy (m / cm)", "Distance between two consecutive footstrikes (m / cm)"),
        description = tr(
            "Roste s rychlostí běhu.\n\nDelší krok má vzniknout silným odrazem dozadu, ne vykopnutím nohy dopředu.",
            "It grows with running speed.\n\nA longer stride should come from a strong push backwards, not from reaching the foot forward.",
        ),
        benchmark = tr(
            "• Klus / jogging: 0.85 – 1.15 m\n• Vytrvalostní tempo: 1.15 – 1.45 m\n• Rychlé intervaly a závody: 1.45 – 1.85 m",
            "• Jogging: 0.85 – 1.15 m\n• Endurance pace: 1.15 – 1.45 m\n• Fast intervals and races: 1.45 – 1.85 m",
        ),
        howToUse = tr(
            "Zrychlujte vyšší kadencí a silnějším odrazem. Natahování kroku dopředu vede k bolestem holení a kolen.",
            "Speed up with a higher cadence and a stronger push-off. Reaching forward leads to shin and knee pain.",
        )
    )
    TelemetryTopic.GROUND_CONTACT_TIME -> TelemetryInfoContent(
        title = tr("Doba kontaktu se zemí", "Ground contact time"),
        subtitle = tr("Čas v milisekundách (ms), po který noha spočívá na zemi", "Time in milliseconds (ms) the foot spends on the ground"),
        description = tr(
            "Kratší doba kontaktu se zemí znamená vyšší elasticitu šlach, lepší návratnost energie a vyšší běžeckou rychlost.",
            "A shorter ground contact time means more elastic tendons, better energy return and a higher running speed.",
        ),
        benchmark = tr(
            "• Nad 305 ms: dlouhý (červená), chůze a pomalý běh\n• 273–305 ms: průměrný (oranžová)\n• 241–272 ms: dobrý (zelená), běžní vytrvalci\n• 208–240 ms: výborný (modrá), zkušení běžci\n• Pod 208 ms: špičkový (fialová), elitní atleti",
            "• Above 305 ms: long (red), walking and slow running\n• 273–305 ms: average (orange)\n• 241–272 ms: good (green), regular endurance runners\n• 208–240 ms: excellent (blue), experienced runners\n• Below 208 ms: top (purple), elite athletes",
        ),
        howToUse = tr(
            "Plyometrický trénink, švihadlo a běžecká abeceda pomáhají zkrátit dobu kontaktu a zlepšit pružnost achilovek.",
            "Plyometric training, a skipping rope and running drills help shorten contact time and make the Achilles tendons springier.",
        )
    )
    TelemetryTopic.GROUND_CONTACT_BALANCE -> TelemetryInfoContent(
        title = tr("Vyváženost kontaktu se zemí L/P", "Ground contact balance L/R"),
        subtitle = tr("Symetrie doby došlapu levé a pravé nohy v %", "Symmetry of left and right foot contact time in %"),
        description = tr(
            "Ukazuje, jak rovnoměrně zatěžujete obě nohy.\n\nVelký rozdíl může znamenat svalovou nerovnováhu, šikmou cestu nebo začínající zranění.",
            "Shows how evenly you load both legs.\n\nA large difference can mean a muscle imbalance, a sloping road or a starting injury.",
        ),
        benchmark = tr(
            "• 49,3–50,7 %: vyrovnaný došlap (zelená)\n• 48,0–49,2 % nebo 50,8–52,0 %: mírný rozdíl (oranžová)\n• Pod 48 % nebo nad 52 %: výrazný rozdíl (červená)",
            "• 49.3–50.7 %: even footstrike (green)\n• 48.0–49.2 % or 50.8–52.0 %: slight difference (orange)\n• Below 48 % or above 52 %: marked difference (red)",
        ),
        howToUse = tr(
            "Pokud se asymetrie soustavně odchyluje na jednu stranu, zaměřte se na posílení slabší nohy a střed těla (core).",
            "If the asymmetry keeps leaning to one side, focus on strengthening the weaker leg and your core.",
        )
    )
    TelemetryTopic.VERTICAL_OSCILLATION -> TelemetryInfoContent(
        title = tr("Pohyb nahoru a dolů (vertikální oscilace)", "Up and down movement (vertical oscillation)"),
        subtitle = tr("O kolik centimetrů se při každém kroku zvednete", "How many centimetres you rise with each step"),
        description = tr(
            "Měří, o kolik centimetrů se vaše těžiště zvedne při odrazu. Příliš vysoká oscilace znamená plýtvání energií do výšky namísto pohybu vpřed.",
            "Measures how many centimetres your centre of gravity rises at push-off. Too much oscillation means energy wasted on going up instead of forward.",
        ),
        benchmark = tr(
            "Pásma Garminu pro snímač na hrudi:\n• < 6.4 cm: fialová\n• 6.4–8.1 cm: modrá\n• 8.2–9.7 cm: zelená\n• 9.8–11.5 cm: oranžová\n• > 11.5 cm: červená",
            "Garmin ranges for a chest sensor:\n• < 6.4 cm: purple\n• 6.4–8.1 cm: blue\n• 8.2–9.7 cm: green\n• 9.8–11.5 cm: orange\n• > 11.5 cm: red",
        ),
        howToUse = tr(
            "Zvýšení kadence a náklon celého těla od kotníků dopředu automaticky snižují vertikální oscilaci.",
            "A higher cadence and leaning the whole body forward from the ankles reduce vertical oscillation automatically.",
        )
    )
    TelemetryTopic.VERTICAL_RATIO -> TelemetryInfoContent(
        title = tr("Poměr výšky a délky kroku (vertikální poměr)", "Height to stride length ratio (vertical ratio)"),
        subtitle = tr("Kolik procent délky kroku jde nahoru místo dopředu", "What percentage of your stride goes up instead of forward"),
        description = tr(
            "Ukazuje procento energie investované do výšky vůči získané vzdálenosti. Čím nižší poměr, tím hospodárnější a ekonomičtější je váš běžecký krok.",
            "Shows the percentage of energy put into height relative to the distance gained. The lower the ratio, the more economical your running stride.",
        ),
        benchmark = tr(
            "• Pod 6,1 %: špičková úspornost (fialová)\n• 6,1–7,4 %: výborná (modrá)\n• 7,5–8,6 %: dobrá (zelená)\n• 8,7–10,1 %: slabší (oranžová)\n• Nad 10,1 %: neúsporný pohyb (červená)",
            "• Below 6.1 %: top economy (purple)\n• 6.1–7.4 %: excellent (blue)\n• 7.5–8.6 %: good (green)\n• 8.7–10.1 %: weaker (orange)\n• Above 10.1 %: uneconomical movement (red)",
        ),
        howToUse = tr(
            "Vertikální poměr pod 7 % je známkou vysoce efektivního přenosu síly dopředu.",
            "A vertical ratio below 7 % is a sign of highly efficient force transfer forward.",
        )
    )
    TelemetryTopic.RELATIVE_EFFORT -> TelemetryInfoContent(
        title = tr("Kardio zátěž (body Pulse4)", "Cardio load (Pulse4 points)"),
        subtitle = tr("Celková zátěž srdce podle času v tepových zónách", "Total load on the heart based on time in heart rate zones"),
        description = tr(
            "Minuty v tepových zónách převedené na body a sečtené. Pomáhá srovnat krátký ostrý trénink s dlouhým pomalým.\n\n# Body za minutu\n• Z1: 0,5\n• Z2: 1\n• Z3: 2,2\n• Z4: 4,8\n• Z5: 8,5\n\n# Odkud se bere čas v zónách\nZ Garminu. Když chybí, jde o odhad z maximálního tepu a karta to uvede. Bez zón i maximálního tepu se body neukážou.\n\n# S čím ho nesrovnávat\nBody určila Pulse4. Tréninková zátěž Garminu ani Strava Relative Effort mají jinou stupnici a nejde o ověřené fyziologické skóre.",
            "Minutes in heart rate zones turned into points and added up. It helps compare a short hard workout with a long slow one.\n\n# Points per minute\n• Z1: 0.5\n• Z2: 1\n• Z3: 2.2\n• Z4: 4.8\n• Z5: 8.5\n\n# Where the time in zones comes from\nFrom Garmin. If it is missing, it is an estimate from your maximum heart rate and the card says so. Without zones and a maximum heart rate there are no points.\n\n# What not to compare it with\nPulse4 set the points. Garmin's training load and Strava Relative Effort use other scales, and this is not a validated physiological score.",
        ),
        benchmark = tr(
            "• 0–30: málo bodů\n• 31–75: středně\n• 76–150: hodně\n• Nad 150: velmi mnoho\n\nHranice jsou orientační.",
            "• 0–30: few points\n• 31–75: medium\n• 76–150: many\n• Above 150: very many\n\nThe limits are approximate.",
        ),
        howToUse = tr("Hodí se k porovnání vlastních aktivit mezi sebou.", "Useful for comparing your own activities with each other.")
    )
    TelemetryTopic.GAP -> TelemetryInfoContent(
        title = tr("GAP (Tempo upravené o sklon)", "GAP (Grade Adjusted Pace)"),
        subtitle = tr("Jakým tempem byste se stejnou námahou běželi po rovině", "What pace the same effort would give you on flat ground"),
        description = tr(
            "Tempo, jakým byste se stejnou námahou běželi po rovině. Do kopce stojí běh víc energie, z mírného kopce méně.\n\n# Odkud se bere\nU aktivit z Garminu je to hodnota hodinek. Jinak ji odhaduje aplikace ze sklonu trasy, jen u běhu.\n\n# Jak odhad počítáme\n• Sklon: z výšky vyhlazené přes 40 m trasy, platí do ±45 %.\n• Náročnost: rovnice Minetti a kol., 2002.\n• C = 155,4·i⁵ − 30,4·i⁴ − 43,3·i³ + 46,3·i² + 19,5·i + 3,6, kde i je sklon.",
            "The pace you would run on flat ground with the same effort. Uphill running costs more energy, a gentle downhill less.\n\n# Where it comes from\nFor Garmin activities it is the watch value. Otherwise the app estimates it from the grade of the route, for running only.\n\n# How we estimate it\n• Grade: from elevation smoothed over 40 m of the route, valid to ±45 %.\n• Energy cost: the equation of Minetti et al., 2002.\n• C = 155.4·i⁵ − 30.4·i⁴ − 43.3·i³ + 46.3·i² + 19.5·i + 3.6, where i is the grade.",
        ),
        benchmark = tr(
            "• Do kopce: GAP je rychlejší než skutečné tempo, třeba 6:00/km odpovídá 4:45/km po rovině\n• Z kopce: GAP je pomalejší než skutečné tempo",
            "• Uphill: GAP is faster than the actual pace, for example 6:00/km equals 4:45/km on the flat\n• Downhill: GAP is slower than the actual pace",
        ),
        howToUse = tr(
            "V kopcovitém terénu se řiďte GAPem nebo tepem, nikoliv reálným tempem, abyste nepřepálili úvod.",
            "In hilly terrain follow GAP or heart rate, not the actual pace, so that you do not start too fast.",
        )
    )
    TelemetryTopic.BEST_EFFORTS -> TelemetryInfoContent(
        title = tr("Nejlepší úseky (Best Efforts)", "Best efforts"),
        subtitle = tr("Vaše nejrychlejší úseky nalezené v trase", "Your fastest segments found in the route"),
        description = tr(
            "Nejrychlejší souvislé úseky nalezené v záznamu trasy.\n\n• Vzdálenosti: 400 m, 1 km, 1 míle a 5 km.\n• Převýšení: u každého úseku vidíte i rozdíl výšky.",
            "The fastest continuous segments found in the route recording.\n\n• Distances: 400 m, 1 km, 1 mile and 5 km.\n• Elevation: each segment also shows its height difference.",
        ),
        benchmark = tr("Ohodnocení nejlepších úseků: #1 400 m, #2 1 km, #3 1 míle, #4 5 km.", "Ranking of best efforts: #1 400 m, #2 1 km, #3 1 mile, #4 5 km."),
        howToUse = tr(
            "Porovnávejte nejlepší úseky mezi tréninky pro sledování rychlostního progresu i v rámci dlouhých běhů.",
            "Compare best efforts between workouts to follow your speed progress even within long runs.",
        )
    )
    TelemetryTopic.HEART_RATE -> TelemetryInfoContent(
        title = tr("Srdeční tep", "Heart rate"),
        subtitle = tr("Tepová frekvence v úderech za minutu (bpm)", "Heart rate in beats per minute (bpm)"),
        description = tr(
            "Základní ukazatel, jak moc se namáháte.\n\nZóny Z1 až Z5 ukazují, jestli tělo pracuje v klidném tempu, nebo už naplno.",
            "The basic indicator of how hard you are working.\n\nZones Z1 to Z5 show whether your body works at an easy pace or at full effort.",
        ),
        benchmark = tr(
            "• Z1: <60% HRmax (regenerace)\n• Z2: 60–70% HRmax (základní vytrvalost)\n• Z3: 70–80% HRmax (aerobní tempo)\n• Z4: 80–90% HRmax (laktátový práh)\n• Z5: >90% HRmax (VO2 Max a anaerobie)",
            "• Z1: <60% HRmax (recovery)\n• Z2: 60–70% HRmax (base endurance)\n• Z3: 70–80% HRmax (aerobic tempo)\n• Z4: 80–90% HRmax (lactate threshold)\n• Z5: >90% HRmax (VO2 Max and anaerobic)",
        )
    )
    TelemetryTopic.SPEED -> TelemetryInfoContent(
        title = tr("Tempo a Rychlost", "Pace and speed"),
        subtitle = if (fmt.isImperial) tr("Minuty na míli (min/mi) a mph", "Minutes per mile (min/mi) and mph") else tr("Minuty na kilometr (min/km) a km/h", "Minutes per kilometre (min/km) and km/h"),
        description = tr(
            "Tempo udává čas potřebný k uběhnutí jednoho kilometru. Plynulé rovnoměrné tempo bez prudkých výkyvů šetří svalový glykogen.",
            "Pace is the time needed to run one kilometre. A smooth, even pace without sharp swings saves muscle glycogen.",
        )
    )
    TelemetryTopic.ELEVATION -> TelemetryInfoContent(
        title = tr("Nadmořská výška", "Elevation"),
        subtitle = if (fmt.isImperial) tr("Výškový profil trasy ve stopách (ft)", "Elevation profile of the route in feet (ft)") else tr("Výškový profil trasy v metrech", "Elevation profile of the route in metres"),
        description = tr(
            "Zobrazuje stoupání a klesání v průběhu trasy zaznamenané barometrem nebo GPS. Pomáhá vysvětlit výkyvy v tepu a tempu.",
            "Shows ascent and descent along the route recorded by a barometer or GPS. Helps explain swings in heart rate and pace.",
        )
    )
    TelemetryTopic.POWER -> TelemetryInfoContent(
        title = tr("Běžecký výkon (Running Power)", "Running power"),
        subtitle = tr("Mechanický výkon ve wattech (W)", "Mechanical power in watts (W)"),
        description = tr(
            "Výkon ukazuje námahu hned, tep se za ní opožďuje. Počítá s rychlostí i sklonem.\n\nHodí se k rovnoměrnému rozložení sil v kopcích.",
            "Power shows effort right away, heart rate lags behind it. It takes speed and grade into account.\n\nIt is useful for spreading your effort evenly on hills.",
        )
    )
    TelemetryTopic.HR_ZONES -> TelemetryInfoContent(
        title = tr("Čas v tepových zónách (Z1–Z5)", "Time in heart rate zones (Z1–Z5)"),
        subtitle = tr("Zóny z Garminu, jinak odhad aplikace z maximálního tepu", "Zones from Garmin, otherwise the app's estimate from maximum heart rate"),
        description = tr(
            "Kolik času jste strávili v jednotlivých zónách, podle procent maximálního tepu.\n\n• Z1, 50–60 %: zahřátí a regenerace\n• Z2, 60–70 %: základní vytrvalost\n• Z3, 70–80 %: tempový běh\n• Z4, 80–90 %: práh, rychle a ještě udržitelně\n• Z5, nad 90 %: maximální úsilí\n\n# Odkud se zóny berou\nZ Garminu, podle nastavení ve vašem účtu nebo hodinkách.\n\n# Když je Garmin nedodal\nJe to odhad z tepu aktivity a vašeho maximálního tepu. Karta má pak v nadpisu „odhad“ a říká, z jakého maxima vychází.\n\n# Maximální tep\nBere se ten z Nastavení, jinak 208 − 0,7 × věk. Skutečné maximum se běžně liší o 10 i více tepů.",
            "How much time you spent in each zone, by percentage of maximum heart rate.\n\n• Z1, 50–60 %: warm-up and recovery\n• Z2, 60–70 %: base endurance\n• Z3, 70–80 %: tempo running\n• Z4, 80–90 %: threshold, fast but still sustainable\n• Z5, above 90 %: maximum effort\n\n# Where the zones come from\nFrom Garmin, as set in your account or watch.\n\n# When Garmin did not supply them\nIt is an estimate from the activity's heart rate and your maximum heart rate. The card then says “estimate” in its title and names the maximum it uses.\n\n# Maximum heart rate\nThe one from Settings, otherwise 208 − 0.7 × age. The true maximum often differs by 10 beats or more.",
        ),
        benchmark = tr(
            "Podle pravidla 80/20 má 75–80 % tréninku za rok proběhnout v zónách Z1 a Z2.",
            "By the 80/20 rule, 75–80 % of your yearly training should be in zones Z1 and Z2.",
        ),
        howToUse = tr(
            "Pokud máte v regeneračním běhu příliš mnoho času v Z3 a Z4, zpomalte tempo pro lepší regeneraci.",
            "If a recovery run has too much time in Z3 and Z4, slow down to recover better.",
        )
    )
    TelemetryTopic.POWER_ZONES -> TelemetryInfoContent(
        title = tr("Čas ve výkonových zónách (Watty Z1–Z5)", "Time in power zones (Watts Z1–Z5)"),
        subtitle = tr("Námaha ve wattech, která se na rozdíl od tepu nezpožďuje", "Effort in watts, which does not lag like heart rate"),
        description = tr(
            "Námaha ve wattech podle výkonového modelu Garminu.\n\nTep reaguje o 30–60 sekund později. Výkon ukáže začátek kopce nebo přepálené tempo hned.",
            "Effort in watts, based on Garmin's power model.\n\nHeart rate reacts 30–60 seconds later. Power shows the start of a climb or going out too fast right away.",
        ),
        benchmark = tr(
            "• Z1: Aktivní regenerace (<55 % FTP)\n• Z2: Vytrvalostní výkon (56–75 % FTP)\n• Z3: Tempový výkon (76–90 % FTP)\n• Z4: Prahový výkon (91–105 % FTP)\n• Z5: Anaerobní kapacita (>106 % FTP)",
            "• Z1: Active recovery (<55 % FTP)\n• Z2: Endurance power (56–75 % FTP)\n• Z3: Tempo power (76–90 % FTP)\n• Z4: Threshold power (91–105 % FTP)\n• Z5: Anaerobic capacity (>106 % FTP)",
        )
    )
    TelemetryTopic.RUNNING_DYNAMICS -> TelemetryInfoContent(
        title = tr("Technika běhu (Garmin Running Dynamics)", "Running form (Garmin Running Dynamics)"),
        subtitle = tr("Jak běžíte: krok, dopad a úspornost", "How you run: stride, landing and economy"),
        description = tr(
            "Měří hrudní pás nebo hodinky. Ukazuje, jak úsporně běžíte a jestli nepřetěžujete jednu stranu.\n\n• Kadence: počet kroků za minutu\n• Délka kroku: jak daleko se posunete\n• Kontakt se zemí: jak dlouho noha stojí\n• Vyváženost: poměr levé a pravé nohy\n• Pohyb nahoru a dolů: energie, která nejde dopředu",
            "Measured by a chest strap or watch. It shows how economically you run and whether you overload one side.\n\n• Cadence: steps per minute\n• Stride length: how far each step takes you\n• Ground contact: how long the foot stays down\n• Balance: the ratio of the left and right leg\n• Up and down movement: energy that does not go forward",
        ),
        benchmark = tr(
            "• Kadence: 170–180 kroků za minutu\n• Kontakt se zemí: pod 240 ms\n• Vertikální poměr: pod 7,5 %\n• Vyváženost: 49,5–50,5 %",
            "• Cadence: 170–180 steps per minute\n• Ground contact: below 240 ms\n• Vertical ratio: below 7.5 %\n• Balance: 49.5–50.5 %",
        )
    )
    TelemetryTopic.LAPS -> TelemetryInfoContent(
        title = tr("Mezičasy a kola (Laps & Splits)", "Laps and splits"),
        subtitle = tr("Analýza kilometrových úseků a tempové stability", "Analysis of kilometre segments and pace stability"),
        description = tr(
            "Přehled po kilometrech, kolech z hodinek a úsecích běhu a chůze.\n\nDobře rozložený běh má druhou polovinu o něco rychlejší než první.",
            "An overview by kilometre, watch lap and run or walk segment.\n\nA well-paced run has a second half slightly faster than the first.",
        ),
        howToUse = tr(
            "Sledujte odchylky tempa a tepu mezi jednotlivými koly pro odhalení nástupu únavy v závěru trasy.",
            "Watch pace and heart rate differences between laps to spot fatigue setting in at the end of the route.",
        )
    )
}

fun Channel.toTelemetryTopic(): TelemetryTopic? = when (this) {
    Channel.HEART_RATE -> TelemetryTopic.HEART_RATE
    Channel.SPEED -> TelemetryTopic.SPEED
    Channel.ELEVATION -> TelemetryTopic.ELEVATION
    Channel.CADENCE -> TelemetryTopic.CADENCE
    Channel.POWER -> TelemetryTopic.POWER
    Channel.STRIDE_LENGTH -> TelemetryTopic.STRIDE_LENGTH
    Channel.GROUND_CONTACT_TIME -> TelemetryTopic.GROUND_CONTACT_TIME
    Channel.GROUND_CONTACT_BALANCE -> TelemetryTopic.GROUND_CONTACT_BALANCE
    Channel.VERTICAL_OSCILLATION -> TelemetryTopic.VERTICAL_OSCILLATION
    Channel.VERTICAL_RATIO -> TelemetryTopic.VERTICAL_RATIO
    Channel.STAMINA -> TelemetryTopic.STAMINA
    Channel.PERFORMANCE_CONDITION -> TelemetryTopic.PERFORMANCE_CONDITION
}

/**
 * Round (i) badge. The visible badge is always 24 dp; [touchTarget] enlarges only the tappable area
 * (charts use 32 dp, see [ChartInfoButton]).
 */
@Composable
fun InfoBadgeButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = tr("Informace", "Information"),
    touchTarget: Dp = 24.dp,
) {
    Box(
        modifier = modifier
            .size(touchTarget)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(Color(0xFF1E293B)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = contentDescription,
                tint = Color(0xFF38BDF8),
                modifier = Modifier.size(15.dp)
            )
        }
    }
}

@Composable
fun TelemetryInfoDialog(
    content: TelemetryInfoContent,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_rozumim), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
            }
        },
        title = {
            Text(content.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(content.subtitle, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = Color(0xFF38BDF8))
                Text(content.description, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                content.benchmark?.let { bm ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.Assessment,
                                    contentDescription = null,
                                    tint = Color(0xFFF59E0B),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.ui_referencni_hodnoty_a_zony), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFF59E0B))
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(bm, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                        }
                    }
                }
                content.howToUse?.let { htu ->
                    Row(verticalAlignment = Alignment.Top) {
                        Icon(
                            imageVector = Icons.Outlined.Lightbulb,
                            contentDescription = null,
                            tint = Color(0xFF10B981),
                            modifier = Modifier.size(16.dp).padding(top = 2.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Column {
                            Text(tr("Jak s tím pracovat", "How to use it"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color(0xFF10B981))
                            Text(htu, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                        }
                    }
                }
            }
        },
        containerColor = Color(0xFF0F172A),
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
fun TelemetryInfoDialog(
    topic: TelemetryTopic,
    onDismiss: () -> Unit
) {
    TelemetryInfoDialog(content = getTelemetryTopicContent(topic), onDismiss = onDismiss)
}

/**
 * Garmin styl: Vyváženost kontaktu se zemí L/P
 * Dvoubarevná lišta (Levá noha světle modrá #38BDF8 vs. Pravá noha zelená #34D399),
 * 50% středová ryska a odznak symetrie / asymetrie (bez ikonek, s barevným bodem).
 */
@Composable
fun GarminGroundContactBalanceMeter(
    balanceLeftPct: Double,
    modifier: Modifier = Modifier,
    onInfoClick: (() -> Unit)? = null
) {
    val left = balanceLeftPct.coerceIn(35.0, 65.0)
    val right = 100.0 - left
    val diff = kotlin.math.abs(left - 50.0)
    val (statusLabel, statusColor) = when {
        diff <= 0.7 -> tr("Symetrický došlap", "Symmetric footstrike") to Color(0xFF10B981)
        diff <= 1.8 -> tr(
            "Mírná odchylka (${if (left > 50) "převažuje L" else "převažuje P"})",
            "Slight deviation (${if (left > 50) "left dominates" else "right dominates"})",
        ) to Color(0xFFF59E0B)
        else -> tr(
            "Asymetrie (${if (left > 50) "přetížení L" else "přetížení P"})",
            "Asymmetry (${if (left > 50) "left overloaded" else "right overloaded"})",
        ) to Color(0xFFEF4444)
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xCC060C16)),
        border = BorderStroke(
            1.dp,
            Brush.horizontalGradient(listOf(Color(0xFF38BDF8).copy(alpha = 0.45f), Color(0xFF34D399).copy(alpha = 0.45f)))
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.cardArtwork(CardArt.Run).padding(14.dp)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF38BDF8))
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(stringResource(R.string.ui_vyvazenost_kontaktu_se_zemi_l_p),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    if (onInfoClick != null) {
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = onInfoClick)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = statusColor.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, statusColor.copy(alpha = 0.45f))
                ) {
                    Row(
                        Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(statusColor))
                        Text(
                            statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = statusColor,
                            fontSize = 10.sp
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr("Levá ${activeFmt.number(left, 1)} %", "Left ${activeFmt.number(left, 1)} %"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFF38BDF8)
                )
                Text(
                    tr("Pravá ${activeFmt.number(right, 1)} %", "Right ${activeFmt.number(right, 1)} %"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFF34D399)
                )
            }
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(0xFF0A111D))
            ) {
                Row(Modifier.fillMaxSize()) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .weight((left / 100.0).toFloat())
                            .background(Color(0xFF38BDF8))
                    )
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .weight((right / 100.0).toFloat())
                            .background(Color(0xFF34D399))
                    )
                }
                // Středová ryska (50% rovnováha)
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(Color.White.copy(alpha = 0.9f))
                )
            }
        }
    }
}

/**
 * Komplexní Garmin Training Effect karta ve stylu Oura Horizon & Firstbeat Analytics:
 * - Atmosférické pozadí s fotografickou scénou a skleněnou 2D Maticí tréninkového efektu
 * - Svítící pulzující bod (Dot) lokalizující přesný dopad tréninku na kardiovaskulární systém
 * - Dva samostatné barevně segmentované ukazatele (Bary) pro Aerobní i Anaerobní efekt
 * - Skleněný dok zátěže (Training Load, Body Battery, Intenzivní minuty)
 */
@Composable
fun GarminTrainingEffectCard(
    aerobic: Double,
    anaerobic: Double,
    label: String?,
    aerobicMsg: String?,
    anaerobicMsg: String?,
    trainingLoad: Double? = null,
    bodyBatteryImpact: Int? = null,
    moderateMinutes: Int? = null,
    vigorousMinutes: Int? = null,
    modifier: Modifier = Modifier,
) {
    var showInfo by remember { mutableStateOf(false) }
    if (showInfo) {
        TelemetryInfoDialog(
            content = getTelemetryTopicContent(TelemetryTopic.TRAINING_EFFECT),
            onDismiss = { showInfo = false }
        )
    }

    val aeClamped = aerobic.coerceIn(0.0, 5.0)
    val anClamped = anaerobic.coerceIn(0.0, 5.0)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            1.2.dp,
            Brush.horizontalGradient(
                listOf(Color(0xFF38BDF8).copy(alpha = 0.55f), Color(0xFF10B981).copy(alpha = 0.45f), Color(0xFFA855F7).copy(alpha = 0.4f))
            )
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_motif_body_battery,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.68f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0xB3050911),
                        0.5f to Color(0xCC060B14),
                        1.0f to Color(0xF2050911)
                    )
                )
            }
            Column(Modifier.padding(16.dp)) {
                // Záhlaví karty
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF38BDF8))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_garmin_firstbeat_treninkovy_efekt),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF38BDF8),
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = { showInfo = true })
                    }
                    val effectTitle = formatTrainingEffectLabel(label)
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0xFF10B981).copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.5f))
                    ) {
                        Text(
                            effectTitle,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF34D399),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.5.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // SEKCE 1: 2D MATICE TRÉNINKOVÉHO EFEKTU (4 bary dole × 3 bary vpravo)
                Text(stringResource(R.string.ui_t_2d_matice_vlivu_na_vykonnost_aerobni),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFCBD5E1),
                    fontSize = 10.sp,
                    letterSpacing = 0.6.sp
                )
                Spacer(Modifier.height(8.dp))

                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(165.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xCC060B14))
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(16.dp))
                        .padding(10.dp)
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        val w = size.width
                        val h = size.height

                        // 4 sloupce (Aerobní: 1-2 Regenerace, 2-3 Základ, 3-4 Tempo, 4-5 Práh)
                        val colW = w / 4f
                        // 3 řádky (Anaerobní: 0-1 Žádný, 1-3 Udržování, 3-5 Kapacita/Rychlost)
                        val rowH = h / 3f

                        // Mřížka
                        for (c in 0..4) {
                            val gx = c * colW
                            drawLine(Color(0xFF1E293B), Offset(gx, 0f), Offset(gx, h), strokeWidth = 1.2f)
                        }
                        for (r in 0..3) {
                            val gy = r * rowH
                            drawLine(Color(0xFF1E293B), Offset(0f, gy), Offset(w, gy), strokeWidth = 1.2f)
                        }

                        // Zvýraznění aktivní buňky podkladu
                        val activeCol = ((aeClamped - 1.0) / 1.0).toInt().coerceIn(0, 3)
                        val activeRow = when {
                            anClamped >= 3.0 -> 0 // Horní řádek = Kapacita
                            anClamped >= 1.0 -> 1 // Prostřední = Udržování
                            else -> 2             // Spodní = Bez anaerobního
                        }
                        val cellRect = Rect(
                            activeCol * colW + 2f,
                            activeRow * rowH + 2f,
                            (activeCol + 1) * colW - 2f,
                            (activeRow + 1) * rowH - 2f
                        )
                        drawRoundRect(
                            Color(0xFF38BDF8).copy(alpha = 0.14f),
                            Offset(cellRect.left, cellRect.top),
                            Size(cellRect.width, cellRect.height),
                            CornerRadius(6f, 6f)
                        )

                        // Souřadnice puntíku (Dot):
                        val dotX = (((aeClamped - 1.0) / 4.0).coerceIn(0.04, 0.96) * w).toFloat()
                        val dotY = ((1.0 - (anClamped / 5.0).coerceIn(0.04, 0.96)) * h).toFloat()

                        // Zaměřovací rysky k aktivnímu bodu
                        drawLine(
                            Color(0xFF38BDF8).copy(alpha = 0.25f),
                            Offset(dotX, 0f),
                            Offset(dotX, h),
                            strokeWidth = 1.dp.toPx()
                        )
                        drawLine(
                            Color(0xFFA855F7).copy(alpha = 0.25f),
                            Offset(0f, dotY),
                            Offset(w, dotY),
                            strokeWidth = 1.dp.toPx()
                        )

                        // Neonová koróna
                        drawCircle(
                            Color(0xFF38BDF8).copy(alpha = 0.28f),
                            radius = 18f,
                            center = Offset(dotX, dotY)
                        )
                        drawCircle(
                            Color(0xFF0284C7),
                            radius = 9.5f,
                            center = Offset(dotX, dotY)
                        )
                        drawCircle(
                            Color(0xFF38BDF8),
                            radius = 6f,
                            center = Offset(dotX, dotY)
                        )
                        drawCircle(
                            Color.White,
                            radius = 3.2f,
                            center = Offset(dotX, dotY)
                        )
                    }

                    // Popisky matice
                    Column(Modifier.matchParentSize(), verticalArrangement = Arrangement.SpaceBetween) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.ui_anaerobni_kapacita_3_0), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFC084FC))
                            Text(stringResource(R.string.ui_sprint_vo2_max), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFFB7185))
                        }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.ui_udrzovani_anaerobni_baze_1_02_9), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFF94A3B8))
                            Text(stringResource(R.string.ui_laktatovy_prah), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFFBBF24))
                        }
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.ui_bez_anaerobniho_efektu_1_0), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = MutedText)
                            Text(stringResource(R.string.ui_dlouhy_beh_vytrvalost), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFF34D399))
                        }
                    }
                }

                // Osa X dole – 4 segmenty
                FlowRow(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.ui_t_1_0_regenerace), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFF38BDF8))
                    Text(stringResource(R.string.ui_t_2_0_zaklad), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFF10B981))
                    Text(stringResource(R.string.ui_t_3_0_tempo), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFF59E0B))
                    Text(stringResource(R.string.ui_t_4_05_0_prah), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFEF4444))
                }

                // SEKCE 2: DVA SAMOSTATNÉ HORIZONTÁLNÍ BARY (AEROBNÍ & ANAEROBNÍ) S PUNTÍKEM
                GarminSegmentedGaugeBar(
                    title = tr("Vliv na vytrvalost", "Effect on endurance"),
                    score = aeClamped,
                    message = TrainingEffectText.message(aerobicMsg) ?: formatAerobicMessage(aeClamped),
                    primaryColor = Color(0xFF10B981)
                )

                Spacer(Modifier.height(12.dp))

                GarminSegmentedGaugeBar(
                    title = tr("Vliv na rychlost a sílu", "Effect on speed and power"),
                    score = anClamped,
                    message = TrainingEffectText.message(anaerobicMsg) ?: formatAnaerobicMessage(anClamped),
                    primaryColor = Color(0xFFA855F7)
                )

                // SEKCE 3: SKLENĚNÝ DOK ZÁTĚŽE (TRÉNINKOVÁ ZÁTĚŽ, BODY BATTERY A MINUTY)
                Spacer(Modifier.height(14.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xCC060C16),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.09f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FitColumns(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Column {
                            Text(
                                trainingLoad?.let { "%.0f".format(it) } ?: "—",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF38BDF8)
                            )
                            Text(stringResource(R.string.ui_treninkova_zatez), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                        }
                        Column {
                            Text(
                                bodyBatteryImpact?.let { "${if (it > 0) "+$it" else "$it"} BB" } ?: "—",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFFFBBF24)
                            )
                            Text(stringResource(R.string.ui_dopad_body_battery), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                        }
                        Column {
                            val mod = moderateMinutes ?: 0
                            val vig = vigorousMinutes ?: 0
                            val total = mod + vig * 2
                            Text(
                                if (total > 0) "$total min" else "—",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF34D399)
                            )
                            Text(stringResource(R.string.ui_intenzivni_minuty), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                        }
                    }
                }
                TrainingEffectText.intensityNote(moderateMinutes ?: 0, vigorousMinutes ?: 0)?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
    }
}

/**
 * Segmentovaný horizontální progress bar Garmin s ukazatelem (Dot) a slovním hodnocením.
 */
@Composable
private fun GarminSegmentedGaugeBar(
    title: String,
    score: Double,
    message: String,
    primaryColor: Color,
    modifier: Modifier = Modifier,
) {
    val tierLabel = when {
        score < 1.0 -> tr("Bez přínosu", "No benefit")
        score < 2.0 -> tr("Regenerace", "Recovery")
        score < 3.0 -> tr("Udržování", "Maintaining")
        score < 4.0 -> tr("Zlepšování", "Improving")
        score < 5.0 -> tr("Výrazné zlepšování", "Highly improving")
        else -> tr("Přepětí", "Overreaching")
    }

    Column(modifier.fillMaxWidth()) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = Color.White)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tierLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = primaryColor,
                    modifier = Modifier.padding(end = 6.dp)
                )
                Text(
                    "%.1f / 5.0".format(score),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = primaryColor
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        // 5 segmentů s ukazatelem (Dot)
        Box(
            Modifier
                .fillMaxWidth()
                .height(14.dp)
        ) {
            Canvas(Modifier.matchParentSize()) {
                val segCount = 5
                val gap = 3.dp.toPx()
                val totalGap = gap * (segCount - 1)
                val segW = (size.width - totalGap) / segCount
                val segH = 7.dp.toPx()
                val barTop = (size.height - segH) / 2f

                val colors = listOf(
                    Color(0xFF475569), // 0-1 Žádný
                    Color(0xFF38BDF8), // 1-2 Regenerace
                    Color(0xFF10B981), // 2-3 Udržování
                    Color(0xFFF59E0B), // 3-4 Zlepšování
                    Color(0xFFEF4444)  // 4-5 Přepětí
                )

                for (i in 0 until segCount) {
                    val left = i * (segW + gap)
                    val col = if (score >= i) colors[i] else colors[i].copy(alpha = 0.25f)
                    drawRoundRect(
                        col,
                        Offset(left, barTop),
                        Size(segW, segH),
                        CornerRadius(3f, 3f)
                    )
                }

                // Ukazatel (Dot) na pozici skóre
                val dotFrac = (score / 5.0).coerceIn(0.02, 0.98)
                val dotX = (dotFrac * size.width).toFloat()
                val dotY = size.height / 2f

                drawCircle(Color.White, radius = 5.5f, center = Offset(dotX, dotY))
                drawCircle(primaryColor, radius = 3.5f, center = Offset(dotX, dotY))
            }
        }

        Text(
            message,
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFFCBD5E1),
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

/**
 * Garmin Stamina Hero karta (Skutečná výdrž vs Potenciální výdrž) s atmosférickým pozadím.
 */
@Composable
fun GarminStaminaCard(
    currentStaminaPct: Double,
    potentialStaminaPct: Double,
    distanceM: Double? = null,
    durationS: Double? = null,
    modifier: Modifier = Modifier,
) {
    var showInfo by remember { mutableStateOf(false) }
    if (showInfo) {
        TelemetryInfoDialog(
            content = getTelemetryTopicContent(TelemetryTopic.STAMINA),
            onDismiss = { showInfo = false }
        )
    }

    val curClamped = currentStaminaPct.coerceIn(0.0, 100.0)
    val potClamped = potentialStaminaPct.coerceIn(curClamped, 100.0)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            1.2.dp,
            Brush.horizontalGradient(listOf(Color(0xFF0EA5E9).copy(alpha = 0.6f), Color(0xFFF59E0B).copy(alpha = 0.45f)))
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_motif_hrv_autonomic,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.68f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0xB3050911),
                        1.0f to Color(0xEE050911)
                    )
                )
            }
            Column(Modifier.padding(16.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF0EA5E9))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_garmin_stamina_energeticka_rezerva),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF38BDF8),
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = { showInfo = true })
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0xCC060C16),
                        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.4f))
                    ) {
                        Text(
                            tr("Vyčerpáno ${(100.0 - curClamped).toInt()} %", "Used up ${(100.0 - curClamped).toInt()} %"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFE2E8F0),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF38BDF8)))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "${curClamped.toInt()} %",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Black,
                                color = Color(0xFF38BDF8)
                            )
                        }
                        Text(stringResource(R.string.ui_okamzita_vydrz_aktualni), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color.White)
                        Text(stringResource(R.string.ui_energie_pro_tempo_a_sprinty), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFFFBBF24)))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "${potClamped.toInt()} %",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Black,
                                color = Color(0xFFFBBF24)
                            )
                        }
                        Text(stringResource(R.string.ui_potencialni_vydrz_celkova), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color.White)
                        Text(stringResource(R.string.ui_dlouhodoby_glykogenovy_strop), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Dvojitý ukazatel kapacity
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(14.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color(0xCC060C16))
                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(7.dp))
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth((potClamped / 100.0).toFloat())
                            .height(14.dp)
                            .background(Color(0xFFF59E0B).copy(alpha = 0.55f))
                    )
                    Box(
                        Modifier
                            .fillMaxWidth((curClamped / 100.0).toFloat())
                            .height(14.dp)
                            .background(
                                Brush.horizontalGradient(listOf(Color(0xFF0284C7), Color(0xFF38BDF8)))
                            )
                    )
                }

                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.ui_skutecna_vydrz_klesa_pri_intenzite_nad),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFCBD5E1)
                )
            }
        }
    }
}

/**
 * Garmin Zhodnocení výkonu / kondice (Performance Condition Hero Card) s atmosférickým pozadím.
 */
@Composable
fun GarminPerformanceConditionCard(
    condition: Int,
    modifier: Modifier = Modifier,
) {
    var showInfo by remember { mutableStateOf(false) }
    if (showInfo) {
        TelemetryInfoDialog(
            content = getTelemetryTopicContent(TelemetryTopic.PERFORMANCE_CONDITION),
            onDismiss = { showInfo = false }
        )
    }

    val condClamped = condition.coerceIn(-5, 5)
    val (label, desc, col) = when {
        condClamped >= 4 -> Triple(tr("Vynikající (+${condClamped})", "Excellent (+$condClamped)"), tr(
            "Vaše srdeční frekvence je výrazně nižší než obvykle. Jste ve špičkové běžecké formě.",
            "Your heart rate is well below usual. You are in top running form.",
        ), Color(0xFFC084FC))
        condClamped >= 1 -> Triple(tr("Dobrý (+${condClamped})", "Good (+$condClamped)"), tr(
            "Běžecká ekonomika je nad vaším standardem. Tělo pracuje efektivně a šetří glykogen.",
            "Your running economy is above your standard. The body works efficiently and saves glycogen.",
        ), Color(0xFF34D399))
        condClamped == 0 -> Triple(tr("Výchozí (0)", "Baseline (0)"), tr(
            "Výkon a srdeční tep přesně odpovídají vaší dlouhodobé základní kondici VO2 Max.",
            "Performance and heart rate match your long-term VO2 Max fitness exactly.",
        ), Color(0xFF38BDF8))
        condClamped >= -2 -> Triple(tr("Mírná únava (${condClamped})", "Slight fatigue ($condClamped)"), tr(
            "Srdeční frekvence je mírně zvýšená. Může se projevovat dehydratace nebo teplé počasí.",
            "Heart rate is slightly raised. Dehydration or warm weather may be the cause.",
        ), Color(0xFFFBBF24))
        else -> Triple(tr("Výrazně pod obvyklou úrovní (${condClamped})", "Well below your usual level ($condClamped)"), tr(
            "Tep je při daném tempu výrazně vyšší než obvykle. Příčinou může být únava, horko nebo dehydratace.",
            "Heart rate at this pace is well above usual. Fatigue, heat or dehydration may be the cause.",
        ), Color(0xFFFB7185))
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.2.dp, col.copy(alpha = 0.5f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_motif_sleep_night,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.65f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0xB3050911),
                        1.0f to Color(0xEE050911)
                    )
                )
            }
            Column(Modifier.padding(16.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(col)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_garmin_zhodnoceni_kondice),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = col,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = { showInfo = true })
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = col.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, col.copy(alpha = 0.5f))
                    ) {
                        Text(
                            if (condClamped > 0) "+$condClamped" else "$condClamped",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Black,
                            color = col,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))
                Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(desc, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1), modifier = Modifier.padding(top = 2.dp))

                Spacer(Modifier.height(10.dp))

                // Stupnice od -5 do +5 s nulou uprostřed
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(0xCC060C16))
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        val midX = size.width / 2f
                        drawLine(Color.White.copy(alpha = 0.6f), Offset(midX, 0f), Offset(midX, size.height), strokeWidth = 2f)

                        val frac = (condClamped / 5.0).coerceIn(-1.0, 1.0)
                        val barW = (midX * kotlin.math.abs(frac)).toFloat()
                        if (frac >= 0) {
                            drawRect(col, Offset(midX, 0f), Size(barW, size.height))
                        } else {
                            drawRect(col, Offset(midX - barW, 0f), Size(barW, size.height))
                        }
                    }
                }
                FlowRow(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 3.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.ui_t_5_unava), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFFB7185))
                    Text(stringResource(R.string.ui_t_0_norma_vo2_max), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFF94A3B8))
                    Text(stringResource(R.string.ui_t_5_spicka), style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, color = Color(0xFFC084FC))
                }
            }
        }
    }
}

/**
 * Kardiovaskulární relativní úsilí (Suffer Score / Relativní zátěž srdce) s atmosférickým EKG pozadím.
 */
@Composable
fun RelativeEffortCard(
    score: Int,
    hrZonesTimesS: List<Double>,
    totalTimeS: Double,
    modifier: Modifier = Modifier,
    /** Zóny nejsou z hodinek, ale odhad z tohoto maxima tepu (F-06); karta to musí říct. */
    zonesEstimate: HrMaxReference? = null,
) {
    var showInfo by remember { mutableStateOf(false) }
    if (showInfo) {
        TelemetryInfoDialog(
            content = getTelemetryTopicContent(TelemetryTopic.RELATIVE_EFFORT),
            onDismiss = { showInfo = false }
        )
    }

    val title = RunningDynamicsModel.stravaRelativeEffortDescription(score)
    val accentOrange = Color(0xFFF97316)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            1.2.dp,
            Brush.horizontalGradient(listOf(accentOrange.copy(alpha = 0.6f), Color(0xFFFB7185).copy(alpha = 0.4f)))
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_motif_heart_pulse,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.68f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0xB3050911),
                        1.0f to Color(0xEE050911)
                    )
                )
            }
            Column(Modifier.padding(16.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(accentOrange)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_kardio_zatez_odhad_pulse4),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = accentOrange,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = { showInfo = true })
                    }
                    Text(
                        "$score",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Black,
                        color = accentOrange
                    )
                }

                Spacer(Modifier.height(6.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text(
                    if (zonesEstimate == null) stringResource(R.string.effort_from_device) else stringResource(R.string.effort_points),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFCBD5E1),
                    modifier = Modifier.padding(top = 2.dp),
                )
                if (zonesEstimate != null) HrZonesEstimateNote(zonesEstimate, HrEstimatePlace.EFFORT_CARD)

                Spacer(Modifier.height(12.dp))

                // Rozpad minut v zónách Z1–Z5 ve skleněném doku
                if (hrZonesTimesS.size >= 5) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xCC060C16),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp, horizontal = 8.dp),
                            horizontalArrangement = Arrangement.SpaceAround
                        ) {
                            val zoneLabels = listOf("Z1", "Z2", "Z3", "Z4", "Z5")
                            val zoneColors = listOf(Color(0xFF94A3B8), Color(0xFF38BDF8), Color(0xFF10B981), Color(0xFFF59E0B), Color(0xFFEF4444))
                            for (i in 0 until 5) {
                                val minVal = (hrZonesTimesS.getOrElse(i) { 0.0 } / 60.0).toInt()
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Box(Modifier.size(6.dp).clip(CircleShape).background(zoneColors[i]))
                                        Text(zoneLabels[i], style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold, color = zoneColors[i])
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text("$minVal min", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.White)
                                    Text("× ${fmt.number(RunningDynamicsModel.ZONE_POINTS[i], 1)}", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Odhadované nejlepší výkony (Best Efforts: 400 m, 1 km, 1 míle, 5 km) s atmosférickým pozadím a bez ikonek.
 */
@Composable
fun BestEffortsCard(
    bestEfforts: List<BestEffort>,
    modifier: Modifier = Modifier,
) {
    if (bestEfforts.isEmpty()) return

    var showInfo by remember { mutableStateOf(false) }
    if (showInfo) {
        TelemetryInfoDialog(
            content = getTelemetryTopicContent(TelemetryTopic.BEST_EFFORTS),
            onDismiss = { showInfo = false }
        )
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            1.2.dp,
            Brush.horizontalGradient(listOf(Color(0xFFF59E0B).copy(alpha = 0.55f), Color(0xFF38BDF8).copy(alpha = 0.35f)))
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_motif_running_stride,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.62f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0xBF050911),
                        1.0f to Color(0xF2050911)
                    )
                )
            }
            Column(Modifier.padding(16.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFF59E0B))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_atleticke_milniky_best_efforts),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFFBBF24),
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = { showInfo = true })
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0xCC060C16),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.45f))
                    ) {
                        Text(
                            tr("${bestEfforts.size} nejlepší úseky", "${bestEfforts.size} best efforts"),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFDE68A),
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                bestEfforts.forEachIndexed { idx, be ->
                    val timeFmt = "%02d:%02d".format((be.timeS / 60).toInt(), kotlin.math.round(be.timeS % 60).toInt().coerceAtMost(59))
                    val paceFmt = fmt.pace(be.paceSPerKm)
                    val (badgeBg, badgeFg) = when (idx) {
                        0 -> Color(0xFFF59E0B).copy(alpha = 0.22f) to Color(0xFFFBBF24)
                        1 -> Color(0xFF94A3B8).copy(alpha = 0.22f) to Color(0xFFE2E8F0)
                        2 -> Color(0xFFD97706).copy(alpha = 0.22f) to Color(0xFFFDBA74)
                        else -> Color(0xFF38BDF8).copy(alpha = 0.18f) to Color(0xFF38BDF8)
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xB8060C16),
                        border = BorderStroke(1.dp, badgeFg.copy(alpha = 0.28f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.5.dp)
                    ) {
                        FlowRow(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(badgeBg)
                                        .border(1.dp, badgeFg.copy(alpha = 0.5f), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        "#${idx + 1}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = badgeFg,
                                        fontSize = 11.sp
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(be.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                    val eleSuffix = be.elevationChangeM?.let {
                                        tr(
                                            " · převýšení ${if (it >= 0) "+" else ""}${activeFmt.elevation(it)}",
                                            " · elevation ${if (it >= 0) "+" else ""}${activeFmt.elevation(it)}",
                                        )
                                    } ?: ""
                                    Text(
                                        tr("na ${activeFmt.km(be.startKm * 1000.0)}$eleSuffix", "by ${activeFmt.km(be.startKm * 1000.0)}$eleSuffix"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(timeFmt, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = badgeFg)
                                Text(paceFmt, style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * GAP (Grade Adjusted Pace / Tempo upravené o sklon dle Minettiho modelu) s horským atmosférickým pozadím.
 */
@Composable
fun GapCard(
    realPaceSPerKm: Double?,
    gapPaceSPerKm: Double?,
    ascentM: Double?,
    modifier: Modifier = Modifier,
    fromDevice: Boolean = false,
) {
    if (realPaceSPerKm == null || gapPaceSPerKm == null) return

    var showInfo by remember { mutableStateOf(false) }
    if (showInfo) {
        TelemetryInfoDialog(
            content = getTelemetryTopicContent(TelemetryTopic.GAP),
            onDismiss = { showInfo = false }
        )
    }

    fun fmtP(p: Double): String = fmt.pace(p)

    // Rozdíl v jednotkách tempa uživatele (s/km nebo s/mi) a z týchž zaokrouhlených temp, která karta ukazuje (H1-14).
    val deltaStr = fmt.paceDelta(realPaceSPerKm, gapPaceSPerKm)

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            1.2.dp,
            Brush.horizontalGradient(listOf(Color(0xFF10B981).copy(alpha = 0.55f), Color(0xFFF59E0B).copy(alpha = 0.4f)))
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_alpine_trail_hero,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.65f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0xBF050911),
                        1.0f to Color(0xF2050911)
                    )
                )
            }
            Column(Modifier.padding(16.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF10B981))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_gap_tempo_upravene_o_sklon),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF34D399),
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.width(6.dp))
                        InfoBadgeButton(onClick = { showInfo = true })
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0xFF10B981).copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.5f))
                    ) {
                        Text(
                            deltaStr,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF34D399),
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xB8060C16),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FlowRow(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(
                                fmtP(gapPaceSPerKm),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Black,
                                color = Color(0xFF34D399)
                            )
                            Text(stringResource(R.string.ui_gap_tempo_ekvivalent_roviny), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                fmtP(realPaceSPerKm),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Black,
                                color = Color.White
                            )
                            Text(stringResource(R.string.ui_realne_tempo_v_terenu), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                val ascStr = ascentM?.let { "+${fmt.elevation(it)}" } ?: tr("převýšení", "elevation gain")
                Text(
                    if (fromDevice) stringResource(R.string.physio_gap_note_device, fmtP(gapPaceSPerKm))
                    else stringResource(R.string.physio_gap_note_model, ascStr, fmtP(gapPaceSPerKm)),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFCBD5E1)
                )
            }
        }
    }
}

private fun formatAerobicMessage(ae: Double): String = when {
    ae < 1.0 -> tr("Vytrvalost tenhle trénink téměř neovlivnil.", "This workout hardly affected your endurance.")
    ae < 2.0 -> tr("Lehká zátěž, pomáhá svalům se zotavit.", "Light load, helps muscles recover.")
    ae < 3.0 -> tr("Udržuje vaši vytrvalost a kondici.", "Maintains your endurance and fitness.")
    ae < 4.0 -> tr("Výrazně zlepšuje základní vytrvalost.", "Clearly improves base endurance.")
    ae < 5.0 -> tr("Náročný trénink: zvyšuje tempo, které vydržíte dlouho, i VO2 Max.", "Hard workout: raises both the pace you can hold for long and your VO2 Max.")
    else -> tr("Velmi vysoká zátěž, dopřejte si dost odpočinku.", "Very high load, get enough rest.")
}

private fun formatAnaerobicMessage(an: Double): String = when {
    an < 1.0 -> tr("Rovnoměrné tempo bez prudkých zrychlení, rychlost se nerozvíjela.", "Even pace without sharp surges, speed was not developed.")
    an < 2.0 -> tr("Mírný vliv krátkých stoupání nebo zrychlení.", "A slight effect of short climbs or surges.")
    an < 3.0 -> tr("Udržuje vaši rychlost a sílu.", "Maintains your speed and power.")
    an < 4.0 -> tr("Zlepšuje schopnost vydržet vysokou intenzitu.", "Improves the ability to sustain high intensity.")
    else -> tr("Velmi výrazně rozvíjí rychlost a sílu (sprinty).", "Develops speed and power very strongly (sprints).")
}

private class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}
