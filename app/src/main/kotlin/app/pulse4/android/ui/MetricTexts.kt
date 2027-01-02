package app.pulse4.android.ui

import app.pulse4.domain.MetricType
import app.pulse4.domain.tr

/** Vysvětlení metriky: co číslo znamená, odkud se bere a jak ho číst. Každá část má nejvýš dvě krátké věty. */
internal data class MetricInfo(val what: String, val source: String, val reading: String)

private fun info(what: String, source: String, reading: String) = MetricInfo(what, source, reading)

/** Jediné místo s vysvětlením metrik; typ bez vlastního textu dostane obecný. */
internal fun metricInfo(type: MetricType): MetricInfo =
    heartInfo(type) ?: sleepInfo(type) ?: dayInfo(type) ?: bodyInfo(type) ?: vesselInfo(type) ?: ecgInfo(type) ?: info(
        tr("Hodnota naměřená vaším zařízením.", "A value measured by your device."),
        tr("Přebíráme ji tak, jak ji zařízení uložilo.", "We take it as the device stored it."),
        tr("Sledujte hlavně vlastní dlouhodobý vývoj.", "Follow mainly your own long-term trend."),
    )

private val sleepStage get() = tr(
    "Odhad zařízení podle pohybu a tepu. Přesně fáze spánku změří jen spánková laboratoř.",
    "The device's estimate from movement and heart rate. Only a sleep laboratory measures sleep stages precisely.",
)
private val energyEstimate get() = tr(
    "Odhad zařízení podle tepu, pohybu a údajů o vašem těle.",
    "The device's estimate based on heart rate, movement and your body details.",
)
private val scaleEstimate get() = tr(
    "Odhad váhy: pustí tělem neznatelný proud a měří, jaký klade odpor.",
    "The scale's estimate: it sends an imperceptible current through the body and measures the resistance.",
)
private val ecgSource get() = tr(
    "Ze záznamu EKG, který pořídíte na váze nebo hodinkách. Hodnotu určuje zařízení.",
    "From an ECG recording you take on a scale or a watch. The device determines the value.",
)
private val ecgLimits get() = tr(
    "Aplikace hodnoty sama neposuzuje, nález nebo potíže proberte s lékařem. Záznam nevylučuje nemoc srdce a nenahrazuje lékařské vyšetření.",
    "The app does not assess the values itself, discuss a finding or symptoms with a doctor. The recording does not rule out heart disease and does not replace a medical examination.",
)

private fun heartInfo(type: MetricType): MetricInfo? = when (type) {
    MetricType.HRV -> info(
        tr(
            "Jak moc se v noci liší pauzy mezi údery srdce, v milisekundách. Napovídá, jak si tělo odpočinulo.",
            "How much the pauses between heartbeats vary at night, in milliseconds. It hints at how well your body has rested.",
        ),
        tr("Měří ji zařízení, které máte v noci na sobě.", "Measured by the device you wear at night."),
        tr(
            "Nejlepší je držet se ve svém obvyklém pásmu z posledních 60 dní. Výrazně nižší bývá po náročném dni, při nemoci nebo po alkoholu.",
            "It is best to stay within your usual range from the last 60 days. It tends to be much lower after a hard day, during illness or after alcohol.",
        ),
    )
    MetricType.HRV_MORNING -> info(
        tr(
            "Jak moc se ráno vleže liší pauzy mezi údery srdce. Je to krátký test na 2 až 5 minut.",
            "How much the pauses between heartbeats vary in the morning while lying down. It is a short test of 2 to 5 minutes.",
        ),
        tr("Měříte ji sami s hrudním pásem nebo hodinkami přes Bluetooth.", "You measure it yourself with a chest strap or a watch over Bluetooth."),
        tr(
            "Důležitý je průměr za 7 dní proti vašemu pásmu z posledních 60 dní, jedno ráno je jen orientační. S noční HRV ji přímo nesrovnávejte.",
            "What matters is the 7-day average against your range from the last 60 days, a single morning is only approximate. Do not compare it directly with nightly HRV.",
        ),
    )
    MetricType.HEALTH_SNAPSHOT -> info(
        tr("Dvouminutové měření v klidu. Číslo je průměrný tep během něj.", "A two-minute measurement at rest. The number is the average heart rate during it."),
        tr("Spouštíte ho sami na hodinkách.", "You start it yourself on the watch."),
        tr("Srovnávejte měření ze stejné denní doby a ve stejné poloze.", "Compare measurements taken at the same time of day and in the same position."),
    )
    MetricType.BREATHING_HRV -> info(
        tr(
            "O kolik tepů za minutu se srdce s každým dechem zrychlí a zase zpomalí.",
            "By how many beats per minute your heart speeds up and slows down with each breath.",
        ),
        tr("Z dechového cvičení, při kterém vám hrudní pás nebo hodinky měří tep.", "From a breathing exercise during which a chest strap or a watch measures your heart rate."),
        tr(
            "Srovnávejte jen cvičení se stejným tempem dechu. S ranní ani noční HRV ho nesrovnávejte.",
            "Compare only exercises with the same breathing pace. Do not compare it with morning or nightly HRV.",
        ),
    )
    MetricType.HR_RECOVERY -> info(
        tr("O kolik tepů za minutu klesne tep během první minuty po zátěži.", "How far your heart rate falls in the first minute after effort, in beats per minute."),
        tr("Měříte ho sami s hrudním pásem nebo hodinkami přes Bluetooth.", "You measure it yourself with a chest strap or a watch over Bluetooth."),
        tr(
            "Srovnávejte jen měření po podobně náročné zátěži. Rychlejší pokles než dřív obvykle znamená lepší kondici.",
            "Compare only measurements after a similarly hard effort. A faster fall than before usually means better fitness.",
        ),
    )
    MetricType.RESTING_HEART_RATE -> info(
        tr("Kolikrát za minutu vám srdce tepe v klidu.", "How many times a minute your heart beats at rest."),
        tr(
            "Určuje ho vaše zařízení. Garmin bere nejnižší klidový průměr dne, jiní výrobci ho mohou počítat jinak.",
            "Determined by your device. Garmin takes the lowest resting average of the day, other makers may calculate it differently.",
        ),
        tr(
            "Dlouhodobý pokles obvykle provází lepší kondici. Výrazný vzestup může souviset s únavou, nemocí nebo alkoholem.",
            "A long-term drop usually goes with better fitness. A marked rise may be related to fatigue, illness or alcohol.",
        ),
    )
    MetricType.HEART_RATE -> info(
        tr("Kolikrát za minutu vám srdce tepe.", "How many times a minute your heart beats."),
        tr("Měří ho hodinky během dne, nebo váha při vážení.", "Measured by a watch during the day, or by a scale when you weigh yourself."),
        tr(
            "Mění ho pohyb, stres, káva i teplo. O kondici víc řekne klidový tep.",
            "Movement, stress, coffee and heat all change it. Resting heart rate says more about fitness.",
        ),
    )
    MetricType.SPO2 -> info(
        tr("Kolik procent krevního barviva právě nese kyslík.", "What percentage of the blood's haemoglobin is carrying oxygen."),
        tr("Měří ho zařízení světlem přes kůži, často během spánku.", "The device measures it with light through the skin, often during sleep."),
        tr(
            "U zdravého člověka bývá 95–100 %. Studená ruka, pohyb nebo volný řemínek umí číslo srazit.",
            "In a healthy person it is usually 95–100 %. A cold hand, movement or a loose strap can push the number down.",
        ),
    )
    MetricType.RESPIRATION -> info(
        tr("Kolikrát za minutu se nadechnete, průměr ve spánku nebo v klidu.", "How many breaths you take per minute, averaged during sleep or rest."),
        tr("Odhad zařízení, které nosíte.", "An estimate by the device you wear."),
        tr(
            "Dospělí v klidu dýchají obvykle 12 až 20krát za minutu. Všímejte si, když jste několik dní nad svým obvyklým pásmem.",
            "Adults at rest usually take 12 to 20 breaths per minute. Take note when you stay above your usual range for several days.",
        ),
    )
    MetricType.TEMPERATURE -> info(
        tr("Teplota kůže na zápěstí, ne teplota celého těla.", "Skin temperature on the wrist, not your body temperature."),
        tr("Měří ji hodinky.", "Measured by the watch."),
        tr(
            "Sledujte, jak se liší od vašich obvyklých hodnot, mění ji i okolí a oblečení. Teploměr nenahrazuje.",
            "Look at how it differs from your usual values, surroundings and clothing change it too. It does not replace a thermometer.",
        ),
    )
    else -> null
}

private fun sleepInfo(type: MetricType): MetricInfo? = when (type) {
    MetricType.SLEEP_DURATION -> info(
        tr("Jak dlouho jste v noci spali, bez doby bdění.", "How long you slept at night, without the time awake."),
        tr("Odhad hodinek nebo spánkového senzoru.", "An estimate by a watch or a sleep sensor."),
        tr(
            "Dospělým se doporučuje 7 až 9 hodin. Víc než jedna noc napoví průměr za týden.",
            "Adults are advised to sleep 7 to 9 hours. The weekly average tells more than a single night.",
        ),
    )
    MetricType.SLEEP_SCORE -> info(
        tr("Jedno číslo od 0 do 100, které shrnuje celou noc.", "One number from 0 to 100 that sums up the whole night."),
        tr(
            "Počítá ho výrobce zařízení, hlavně z délky a kvality spánku. Každý výrobce má vlastní postup.",
            "Calculated by the device maker, mainly from the length and quality of sleep. Each maker has its own method.",
        ),
        tr("Vyšší je lepší. Srovnávejte jen noci ze stejného zařízení.", "Higher is better. Compare only nights from the same device."),
    )
    MetricType.SLEEP_DEEP -> info(
        tr("Část noci, kdy se tělo nejvíc obnovuje.", "The part of the night when the body recovers the most."),
        sleepStage,
        tr(
            "Nejvíc ho bývá v první polovině noci a s věkem ho ubývá. Sledujte průměr za delší dobu, ne jednu noc.",
            "Most of it comes in the first half of the night and it decreases with age. Follow a longer average, not a single night.",
        ),
    )
    MetricType.SLEEP_LIGHT -> info(
        tr("Nejdelší část noci, mezi hlubokým a REM spánkem.", "The longest part of the night, between deep and REM sleep."),
        sleepStage,
        tr("Obvykle zabírá asi polovinu noci. Je to normální součást spánku, ne špatný spánek.", "It usually takes up about half the night. It is a normal part of sleep, not bad sleep."),
    )
    MetricType.SLEEP_REM -> info(
        tr("Část noci, kdy se nejvíc zdají sny. Souvisí s pamětí a učením.", "The part of the night when you dream the most. It is linked to memory and learning."),
        sleepStage,
        tr("Nejvíc ho bývá k ránu, takže krátká noc ubere hlavně jeho.", "Most of it comes towards morning, so a short night cuts mainly this stage."),
    )
    MetricType.SLEEP_AWAKE -> info(
        tr("Jak dlouho jste byli během noci vzhůru.", "How long you were awake during the night."),
        sleepStage,
        tr(
            "Krátké bdění je běžné a ráno si ho nemusíte pamatovat. Všímejte si, když je ho několik nocí víc než obvykle.",
            "Short waking is common and you may not remember it. Take note when there is more of it than usual for several nights.",
        ),
    )
    MetricType.SLEEP_AWAKE_COUNT -> info(
        tr("Kolikrát jste se během noci probudili.", "How many times you woke up during the night."),
        sleepStage,
        tr(
            "Několik krátkých probuzení za noc je běžných. Sledujte, jestli jich dlouhodobě nepřibývá.",
            "A few short awakenings a night are common. Watch whether their number grows over time.",
        ),
    )
    MetricType.SLEEP_NAP -> info(
        tr("Spánek přes den, mimo hlavní noc.", "Sleep during the day, outside the main night."),
        tr("Odhad hodinek nebo spánkového senzoru.", "An estimate by a watch or a sleep sensor."),
        tr("Krátké zdřímnutí brzy odpoledne obvykle noční spánek nenaruší.", "A short nap in the early afternoon usually does not disturb night sleep."),
    )
    else -> null
}

private fun dayInfo(type: MetricType): MetricInfo? = when (type) {
    MetricType.BODY_BATTERY -> info(
        tr("Odhad, kolik máte energie, od 0 do 100.", "An estimate of how much energy you have, from 0 to 100."),
        tr(
            "Počítá ho Garmin z HRV, stresu, spánku a pohybu. Jako hodnotu dne ukládáme nejvyšší číslo, obvykle to ranní.",
            "Garmin calculates it from HRV, stress, sleep and activity. As the value of the day we store the highest number, usually the morning one.",
        ),
        tr(
            "76–100 je vysoká, 51–75 střední, 26–50 nízká a 0–25 velmi nízká. Graf srovnává rána, ne to, co vám zbylo večer.",
            "76–100 is high, 51–75 medium, 26–50 low and 0–25 very low. The chart compares mornings, not what you had left in the evening.",
        ),
    )
    MetricType.STRESS -> info(
        tr(
            "Jak moc je tělo v napětí, od 0 do 100. Zvedá ho i nemoc nebo alkohol, nejen psychika.",
            "How tense your body is, from 0 to 100. Illness or alcohol raise it too, not only your mind.",
        ),
        tr("Zařízení ho počítá z toho, jak se liší pauzy mezi údery srdce.", "The device calculates it from how the pauses between heartbeats vary."),
        tr("0–25 je klid, 26–50 nízký stres, 51–75 střední a 76–100 vysoký.", "0–25 is rest, 26–50 low stress, 51–75 medium and 76–100 high."),
    )
    MetricType.STEPS -> info(
        tr("Kolik kroků jste za den udělali.", "How many steps you took during the day."),
        tr("Počítá je zařízení podle pohybu.", "The device counts them from movement."),
        tr(
            "Srovnávejte se hlavně sami se sebou. Kolo, plavání ani posilovnu kroky nevystihnou.",
            "Compare mainly with yourself. Steps do not capture cycling, swimming or the gym.",
        ),
    )
    MetricType.CALORIES -> info(
        tr("Kolik energie jste spálili od půlnoci, v klidu i pohybem.", "How much energy you have burned since midnight, at rest and by moving."),
        energyEstimate,
        tr("Dnešní číslo roste až do půlnoci. Berte ho jako odhad, ne jako přesný účet k jídelníčku.", "Today's number grows until midnight. Take it as an estimate, not as an exact balance for your diet."),
    )
    MetricType.ACTIVE_CALORIES -> info(
        tr("Kolik energie jste od půlnoci spálili pohybem, bez klidového výdeje.", "How much energy you have burned by moving since midnight, without resting burn."),
        energyEstimate,
        tr("Hodí se k porovnání dnů mezi sebou, na kalorii přesné není.", "Good for comparing days with each other, not exact to the calorie."),
    )
    MetricType.DISTANCE -> info(
        tr("Kolik jste od půlnoci ušli a uběhli.", "How far you have walked and run since midnight."),
        tr("Zařízení ji počítá z kroků a délky kroku, u tréninků z GPS.", "The device calculates it from steps and stride length, for workouts from GPS."),
        tr("Bez GPS je to odhad podle délky vašeho kroku.", "Without GPS it is an estimate based on your stride length."),
    )
    MetricType.ASCENT -> info(
        tr("Kolik výškových metrů jste od půlnoci vystoupali.", "How many metres you have climbed since midnight."),
        tr("Podle výškoměru hodinek.", "According to the watch altimeter."),
        tr("Počítá se jen cesta nahoru, klesání ho nesnižuje.", "Only the way up counts, going down does not reduce it."),
    )
    MetricType.ALTITUDE -> info(
        tr("Jak vysoko nad mořem právě jste.", "How high above sea level you are."),
        tr("Podle výškoměru hodinek, který měří tlak vzduchu.", "According to the watch altimeter, which measures air pressure."),
        tr("S počasím se může trochu měnit, i když stojíte na místě.", "It may change a little with the weather even when you stay in one place."),
    )
    MetricType.FLOORS -> info(
        tr("Kolik pater jste od půlnoci vyšli.", "How many floors you have climbed since midnight."),
        tr("Zařízení je počítá z výškoměru, jedno patro jsou asi 3 metry nahoru.", "The device counts them with its altimeter, one floor is about 3 metres up."),
        tr("Jízda výtahem se obvykle nezapočítá, chůze do kopce ano.", "A lift ride usually does not count, walking uphill does."),
    )
    MetricType.INTENSITY_MINUTES -> info(
        tr("Kolik minut jste se od pondělí hýbali svižněji.", "How many minutes you have moved more briskly since Monday."),
        tr("Součet, jak ho ukazuje vaše zařízení. Garmin počítá náročné minuty dvakrát.", "The total as shown by your device. Garmin counts vigorous minutes twice."),
        tr(
            "Dospělým se doporučuje aspoň 150 minut týdně. Číslo během týdne roste a v pondělí začíná od nuly.",
            "Adults are advised to get at least 150 minutes a week. The number grows during the week and starts from zero on Monday.",
        ),
    )
    else -> null
}

private fun bodyInfo(type: MetricType): MetricInfo? = when (type) {
    MetricType.WEIGHT -> info(
        tr("Kolik vážíte.", "How much you weigh."),
        tr(
            "Ze všech připojených zdrojů a z vašich zápisů. Jednotlivá vážení nevyhlazujeme.",
            "From all connected sources and your own entries. Individual weigh-ins are not smoothed.",
        ),
        tr(
            "Mezi dny kolísá podle vody a jídla, důležitý je vývoj za týdny. Nejlépe se srovnává vážení ve stejnou denní dobu.",
            "It varies between days with water and food, the trend over weeks is what matters. Weigh-ins at the same time of day compare best.",
        ),
    )
    MetricType.BODY_FAT -> info(
        tr("Jakou část těla tvoří tuk.", "What part of your body is fat."),
        scaleEstimate,
        tr(
            "Withings uvádí jako běžné podle věku 8–25 % u mužů a 22–36 % u žen. Mezi dny kolísá s vodou v těle.",
            "Withings gives 8–25 % for men and 22–36 % for women as usual, depending on age. It varies between days with body water.",
        ),
    )
    MetricType.MUSCLE_MASS -> info(
        tr("Kolik váží všechny svaly v těle, včetně srdce a svalů vnitřních orgánů.", "How much all muscles in the body weigh, including the heart and the muscles of internal organs."),
        scaleEstimate,
        tr(
            "Mezi dny se mění hlavně kvůli vodě. Skutečný přírůstek nebo úbytek svalů ukáže až vývoj za týdny.",
            "Between days it changes mainly because of water. Real muscle gain or loss shows only over weeks.",
        ),
    )
    MetricType.BODY_WATER -> info(
        tr("Jakou část těla tvoří voda.", "What part of your body is water."),
        scaleEstimate,
        tr(
            "Withings uvádí jako běžné 50–65 % u mužů a 45–60 % u žen. Jestli jste dnes málo pili, z jednoho čísla nepoznáte.",
            "Withings gives 50–65 % for men and 45–60 % for women as usual. A single number will not tell you whether you drank too little today.",
        ),
    )
    MetricType.BONE_MASS -> info(
        tr("Kolik váží samotné kosti, bez vody a tuku.", "How much the bones alone weigh, without water and fat."),
        scaleEstimate,
        tr(
            "Withings uvádí jako běžné 3–5 % váhy u mužů a 2,5–4 % u žen. Hustotu ani pevnost kostí z ní nepoznáte.",
            "Withings gives 3–5 % of body weight for men and 2.5–4 % for women as usual. It does not tell you bone density or strength.",
        ),
    )
    MetricType.FAT_FREE_MASS -> info(
        tr("Všechno v těle kromě tuku: svaly, orgány, kosti i voda.", "Everything in the body except fat: muscles, organs, bones and water."),
        scaleEstimate,
        tr(
            "Když hubnete a tohle číslo drží, ubývá vám hlavně tuk. Mezi dny kolísá s vodou v těle.",
            "If you are losing weight and this number holds, you are losing mainly fat. It varies between days with body water.",
        ),
    )
    MetricType.VISCERAL_FAT -> info(
        tr("Tuk uvnitř břicha kolem orgánů. Není to ten, který nahmatáte pod kůží.", "Fat inside the belly around the organs. It is not the fat you can feel under the skin."),
        scaleEstimate,
        tr(
            "U Withings je to index 0–20: do 5 včetně běžný, nad 5 vysoký. Není to lékařská diagnóza.",
            "For Withings it is an index of 0–20: up to 5 inclusive is normal, above 5 high. It is not a medical diagnosis.",
        ),
    )
    MetricType.BMR -> info(
        tr("Kolik energie tělo za den spálí v úplném klidu, jen na dýchání, oběh a další základní chod.", "How much energy your body burns a day at complete rest, just for breathing, circulation and other basic functions."),
        tr("Nic se neměří přímo. Withings ho odhaduje z váhy, výšky, věku a pohlaví.", "Nothing is measured directly. Withings estimates it from weight, height, age and sex."),
        tr("Pohyb v něm není, ten se počítá navíc. Mění se hlavně s vaší váhou.", "It does not include movement, that comes on top. It changes mainly with your weight."),
    )
    MetricType.METABOLIC_AGE -> info(
        tr("Jakému věku odpovídá to, kolik energie tělo spálí v klidu.", "What age the energy your body burns at rest corresponds to."),
        tr(
            "Nic se neměří přímo. Withings odhadne klidový výdej z váhy, výšky, věku a pohlaví a porovná ho s průměrem vaší věkové skupiny.",
            "Nothing is measured directly. Withings estimates your resting burn from weight, height, age and sex and compares it with the average of your age group.",
        ),
        tr(
            "Číslo kolem vašeho věku nebo nižší je dobré. Vyšší znamená, že v klidu spálíte méně než vrstevníci, není to diagnóza.",
            "A number around your age or lower is good. A higher one means you burn less at rest than your peers, it is not a diagnosis.",
        ),
    )
    else -> null
}

private fun vesselInfo(type: MetricType): MetricInfo? = when (type) {
    MetricType.VASCULAR_AGE -> info(
        tr("Jakému věku odpovídá pružnost vašich tepen. Tužší tepny znamenají vyšší číslo.", "What age the elasticity of your arteries corresponds to. Stiffer arteries mean a higher number."),
        tr(
            "Některé váhy Withings změří, jak rychle doběhne tepová vlna od srdce do chodidel, a porovnají to s lidmi vašeho věku. První výsledek přijde po 5 povedených měřeních.",
            "Some Withings scales measure how fast the pulse wave travels from the heart to the feet and compare it with people of your age. The first result comes after 5 successful measurements.",
        ),
        tr(
            "Číslo kolem vašeho věku nebo nižší je dobré. Važte se naboso a v klidu; při poruše srdečního rytmu nemusí být spolehlivé.",
            "A number around your age or lower is good. Weigh yourself barefoot and stand still; with a heart rhythm disorder it may not be reliable.",
        ),
    )
    MetricType.PULSE_WAVE_VELOCITY -> info(
        tr("Jak rychle běží tepová vlna tepnami, v metrech za sekundu. V tužších tepnách běží rychleji.", "How fast the pulse wave travels through the arteries, in metres per second. It travels faster in stiffer arteries."),
        tr("Měří ji některé váhy Withings, když na nich stojíte naboso. Počítá se z ní cévní věk.", "Measured by some Withings scales when you stand on them barefoot. Vascular age is calculated from it."),
        tr("Nižší číslo znamená pružnější tepny. S věkem přirozeně roste, proto sledujte hlavně vlastní vývoj.", "A lower number means more elastic arteries. It naturally rises with age, so follow mainly your own trend."),
    )
    else -> null
}

private fun ecgInfo(type: MetricType): MetricInfo? = when (type) {
    MetricType.ECG -> tr(
        "Krátký záznam elektrické činnosti srdce. Zařízení z něj určí rytmus a může upozornit na možnou fibrilaci síní (nepravidelný rytmus).",
        "A short recording of the heart's electrical activity. The device determines the rhythm from it and can flag possible atrial fibrillation (an irregular rhythm).",
    )
    MetricType.ECG_HR -> tr("Průměrný tep během záznamu EKG.", "Average heart rate during the ECG recording.")
    MetricType.ECG_QTC -> tr(
        "Jak dlouho trvá srdeční komoře stah a návrat do klidu, přepočtené podle tepu. Udává se v milisekundách.",
        "How long the heart's ventricles take to contract and recover, adjusted for heart rate. It is given in milliseconds.",
    )
    MetricType.ECG_QRS -> tr(
        "Jak dlouho se srdečními komorami šíří signál ke stahu. Udává se v milisekundách.",
        "How long the signal to contract takes to spread through the heart's ventricles. It is given in milliseconds.",
    )
    MetricType.ECG_AFIB -> tr(
        "Jestli zařízení v záznamu našlo známky fibrilace síní, tedy nepravidelného rytmu. Záznam může být i neprůkazný.",
        "Whether the device found signs of atrial fibrillation, an irregular rhythm, in the recording. A recording can also be inconclusive.",
    )
    else -> null
}?.let { info(it, ecgSource, ecgLimits) }
