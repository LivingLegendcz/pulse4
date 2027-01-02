# Garmin přímo z hodinek přes Bluetooth (bez Garmin Connect a cloudu)

Stav: **experimentální, neověřeno na skutečných hodinkách.** Celá cesta je otestovaná proti simulátoru hodinek
napsanému podle stejné specifikace (`FakeGarminWatch`), ale shoda simulátoru se skutečnými hodinkami se teprve musí
potvrdit záznamem provozu (viz níže). Seznam všech protokolových konstant a jejich stav ověření je v
[`garmin-ble-provenance.md`](garmin-ble-provenance.md).

## Co to umí

- Spárování hodinek přes systémový `CompanionDeviceManager` (bez oprávnění k poloze a bez skenování v aplikaci),
  oprávnění „Zařízení v okolí“ (`BLUETOOTH_CONNECT`) na Androidu 12+.
- Spojení přes GATT službu Garmin V2 (multi-link s fallbackem párů `2810/2820` až `2814/2824`),
  automatické přepnutí na spolehlivý transport **MLR (Multi-Link Reliable)** při `reliable != 0`, registraci GFDI,
  handshake (informace o zařízení, konfigurace, `AUTH_NEGOTIATION`, systémové události), odpovědi na žádosti hodinek o čas.
- Přímé čtení přes **USB-C kabel (Android MTP)** v *Nastavení → Zdroje dat → Garmin → Garmin přes USB-C kabel*: čte nové `.fit`
  soubory ze složek `GARMIN/{Activity,Monitor,Sleep,HRVStatus,Metrics,Weight}` bez odpárování od Garmin Connect.
- Výpis adresáře souborů v hodinkách a stažení nových FIT souborů po částech s průběžnou kontrolou CRC, opakováním
  poškozené části a evidencí stažených souborů (soubor se zapíše do evidence až po uložení dat).
- Rozpoznání obsahu FIT souborů podle zpráv (ne podle nezdokumentovaných čísel podtypů):
  - **aktivity** → stávající import FIT (`ImportService.importFit`), stejně jako ruční import,
  - **zdravotní snímky** (dvouminutové měření v klidu) → jedno měření `HEALTH_SNAPSHOT` se všemi čísly snímku. Hodinky je
    posílají jako soubor aktivity se sportem 60, mezi aktivity ale nepatří. Snímky, které starší verze uložila jako
    dvouminutovou aktivitu bez sportu, se po aktualizaci jednou převedou z uložených kopií souborů
    (`GarminDirectService.collectSnapshotsOnce`),
  - **monitoring** → tep (15min průměry), kroky (denní součet z kumulativních čítačů), klidový tep, stres, **Body Battery** (nezdokumentovaná pole Garminu `stress_level` f3 a `record` f143), dech, SpO2,
  - **spánek** → délka, fáze (hluboký, lehký, REM, bdění), počet probuzení, skóre spánku,
  - **HRV** → noční průměr (souhrn z hodinek, jinak průměr pětiminutových hodnot).
- Inspekce FIT souborů (`FitInspector` / `fit/inspekce.txt` v diagnostickém ZIPu i `./gradlew :garmin-ble:inspectFit -Pfit=...`)
  pro rychlé ověření nezdokumentovaných polí na konkrétním firmwaru (Fenix 7, Forerunner 955, Venu 2S).
- Uložení jako `MetricObservation` s `Provider.GARMIN_DIRECT`, deterministická ID (opakovaná synchronizace přepisuje,
  neduplikuje), kroky se slučují pravidlem „vyšší denní stav vyhrává“.
- Surové FIT soubory se ukládají šifrovaně (`noBackupFilesDir/garmin-ble/fit/*.fit.enc`, omezeno na 60 souborů / 32 MB) pro pozdější přepočet.
- Synchronizace po otevření aplikace a na pozadí přes WorkManager každé 2 hodiny (plán přežije restart telefonu), ruční synchronizace v kartě.
- Hodinky se nemění: soubory se po stažení **neoznačují** jako archivované (`FileSyncOptions.archiveAfterDownload = false`).
- **Čtení vedle Garmin Connect** (hodinky zůstávají spárované s Garmin Connect), viz samostatný oddíl níže.
- **USB-C MTP s automatickým otevřením:** po připojení hodinek Garmin (USB VID `0x091E`) kabelem k telefonu Android nabídne
  otevření Pulse4 přímo na záložce *Nastavení → Zdroje dat*.
- V release buildu je experimentální BLE karta i záložka Diagnostika skrytá za přepínač v *Nastavení → Jednotky & Mapy → O aplikaci*. USB-C MTP je dostupné přímo ve *Zdrojích dat*.

## Čtení vedle Garmin Connect

**Co nejde:** druhé stahování. Registrace GFDI na fenixu 7 (2026-12-26, verze 0.2.18) skončila stavem 3 (ALREADY_IN_USE):
soubory vydají hodinky jen jednomu klientovi a Garmin Connect ho drží po celou dobu spojení. pulse4 to proto už nezkouší.

**Co se používá místo toho:**

1. **Odposlech přenosu** (`SharedLinkListener`, `GarminWatchListener`). Telefon má s hodinkami jediné spojení a
   notifikace předává každé aplikaci, která si o ně v telefonu řekla (`setCharacteristicNotification`). pulse4 se
   připojí k existujícímu spojení, zapíše se k charakteristikám `2810` až `2814` a skládá z nich stejné FIT soubory,
   které si právě stahuje Garmin Connect. **Do provozu Garmin Connect nic nezapisuje**: žádné potvrzení ani zápis CCCD. (Výjimka, když Garmin Connect
   připojený není: viz Hledání telefonu vedle Garmin Connect.)
   - Umí GFDI přes ML i MLR (opakované a předběhnuté pakety), připojení uprostřed spojení a novější přenos, kde
     obsah souboru jde vlastním kanálem (služby `0x2018` až `0xE018`), i zabalený. Tak soubory posílá fenix 7
     (2026-12-26): sedm čísel se střídá dokola, tři nulové bajty a za nimi soubor zabalený zlib.
   - Do záznamu provozu nejde obsah spolehlivých kanálů, které nejsou GFDI ani soubor (např. Garmin Pay).
   - Ukládá se jen soubor, který projde kontrolou celého FIT souboru. Ostatní provoz se zahazuje bez čtení.
   - Data přijdou, až si je Garmin Connect vezme (sám, nebo po stažení obrazovky dolů).
   - Po noci mimo dosah čeká na návrat hodinek dál (`LinkKeeper`): nové čekání začne půl vteřiny po odpojení, po
     zapnutí Bluetooth hned, a od spojení do poslechu telefon neusne. Soubor, u kterého pulse4 zmešká začátek,
     už nesloží; karta ho počítá mezi neúplné. Ranní návrat
     po noci mimo dosah je na telefonu ověřený (2026-12-27).
   - Spojení, které se dvacetkrát za sebou hned rozpadne (zařízení bez dat Garminu, trvale slabý signál), se dál zkouší
     po 80 s a telefon mezitím smí spát.
   - Uloží se jen měření z posledních 90 dní a ne z budoucnosti, denní součty mají strop (`WatchDayLimits`). Hodinky se
     špatným časem nebo vadným čítačem tak nepřepíšou uzavřené dny.
   - Vypnutí záznamu provozu a smazání záznamů platí hned, i uprostřed spojení (`SwitchedTrafficLog`).
   - Běží jako služba v popředí s oznámením, zapíná a vypíná ji uživatel na kartě hodinek (viz `BACKGROUND_WORK.md`).
     Zkušební tichý režim dělá totéž bez služby a oznámení; na telefonu ověřený včetně noci (2026-12-28).
   - Bez zapnutého čtení soubory (spánek, HRV, aktivity, průběh dne) z hodinek nechodí, zbývají živé hodnoty po 2 hodinách.
     Verze 0.2.18 si soubory v tomto režimu stahovala sama, po aktualizaci to proto karta i přehled Nastavení
     říkají výslovně. Samo se čtení nezapne: služba s oznámením i tichý režim čekají na volbu uživatele.
2. **Živé hodnoty** (`LiveValueReader`): tep, kroky, Body Battery, dech, kalorie, patra a minuty intenzity mají vlastní služby ML. pulse4 se k nim hlásí
   svým ID klienta, po přečtení kanály zavře a cizích se nedotýká. Spouští se tlačítkem „Přečíst hodnoty teď“,
   po otevření aplikace (nejvýš jednou za 2 minuty; jsou-li hodinky mimo dosah, hned po jejich návratu), po každé zachycené
   synchronizaci Garmin Connect a když hodinky ohlásí nový soubor (až přenos utichne, nejvýš jednou za 10 minut). Pravidelné
   čtení je jen pojistka po 2 hodinách; do verze 0.2.20 se četlo každých 30 minut. Podrobný průběh dne tím nechybí, přijde
   v souborech. Periodická úloha při zapnutém čtení vlastní spojení neotevírá. Když hodinky všechny služby odmítnou stavem 3, řeknou zároveň, na kterém páru
   charakteristik to zkusit; pulse4 to tam zkusí jednou znovu. Týká se to jen živých hodnot: u stahování souborů (GFDI)
   to ověřené není a mohlo by to rušit Garmin Connect, proto to pulse4 nedělá.

   **Údery srdce pro ranní HRV** (`WatchBeatReader`): fenix 7 ve „Vysílat tep“ posílá jen tep bez RR intervalů (hlášení
   uživatele 2026-12-30). Ranní měření proto u hodinek Garmin spárovaných s telefonem čte časy mezi údery ze služby 12
   (`WatchFirstHrSource`), vysílání tepu k tomu zapnuté být nemusí. Když ji hodinky odmítnou, nebo do 30 s nepošlou úder,
   přejde měření na standardní profil tepu a důvod ukáže u výsledku i v Diagnostice. Na fenixu 7
   ověřeno 2027-01-01, jiné modely neověřené. Za časem mezi údery posílají hodinky i čas úderu (`u32`, 4096 za sekundu).
   Nejisté údery hodinky vynechají; kolik jich chybí, se počítá přesně z mezery mezi těmito časy.

3. **Upozornění** vedle Garmin Connect nejdou: fenix 7 druhé relaci odběr nechá vypnutý (5036 `00 00`), ohlášení potvrdí
   a zahodí (zkoušky 2026-12-27 a 28, i s ohlášením všech schopností). Viz další oddíl.

**Stav: na fenixu 7 s telefonem Samsung funguje** (první zkouška 2026-12-26, testovací verze 26): telefon notifikace
předal, pulse4 zachytil celý FIT soubor monitoringu a uložil z něj měření. Spánek a HRV souhlasí s Garmin Connect (2026-12-27), aktivity zatím ověřené
nejsou. Karta rozlišuje „hodinky zatím Garmin Connectu nic neposlaly“ a „hodinky se naposledy ozvaly v …“; druhé platí i pro zprávy bez souborů.

**Co ukazují karty.** Měření se ukládají jako 15minutové průměry a poslední vzorek okna zůstává vedle průměru
(`WatchWindows`). Body Battery, SpO2 a dech proto ukazují stejné poslední měření jako hodinky, s časem. Denní maximum
Body Battery platí, jen když data dne začínají dopoledne; u stresu popisek řekne, odkdy průměr platí. Když tentýž den
hlásí i účet Garmin, denní průměry se berou z něj.

**Vzdálenost, kalorie (celkem a aktivní), patra, nastoupané metry a minuty intenzity** (`RUNNING_TOTALS`) jsou průběžné součty: na den je jeden řádek a platí vyšší
hodnota. Čtou se ze živých služeb a ze souhrnu dne v souboru monitoringu (`WatchDaySummary`). Minuty intenzity jsou
součet za tento týden, tak je hodinky počítají. Nadmořská výška se ukládá po 15 minutách jako tep. Nic z toho se
nesdílí. Hodinky posílají i údaje, které zatím nezobrazujeme, protože jejich význam není jistý nebo nic nepřidají:
zpracovaný stres (zpráva 227, pole 2; není to rychlost Body Battery), úseky sezení (událost 54) a solární dobíjení (318).

Konečný stav dne zapisují hodinky přesně o půlnoci. Záznam z 00:00 proto patří předchozímu dni (`GarminDirectMapper.eachDay`); verze do 0.2.18
ho započetla i novému dni, který pak celý ukazoval včerejší kroky. Uložené dny opraví jednou `rebuildDayCountersOnce` z kopií souborů a doplní z nich i nadmořskou výšku.

**Surová data v aplikaci.** Diagnostika i karta hodinek mají „Prohlédnout surová data“ (`CaptureReadout`): seznam
zachycených souborů a záznamů provozu a u každého přečtené hodnoty, zprávy tak, jak je hodinky poslaly, a bajty.

## Stálé spojení bez Garmin Connect

Volitelné, výchozí vypnuté: na kartě hodinek vypnout „Spolu s Garmin Connect“ a zvolit „Zapnout stálé spojení“. Hodinky
zůstávají v účtu Garmin i v Bluetooth telefonu; aplikaci Garmin Connect se jen vezme oprávnění „Zařízení v okolí“ a Bluetooth
se vypne a zapne, jinak hodinky drží její kanál dál (zkouška 2026-12-28).

Jedna relace GFDI (`GarminDirectSync.stay`, v aplikaci `WatchCompanion`) dělá všechno:

- **Soubory** se stáhnou po spojení, na tlačítko, po otevření aplikace a když hodinky ohlásí nová data (5037, nebo protobuf
  43.12, viz provenance), nejvýš jednou za 5 minut. Které z obou ohlášení hodinky pošlou přímo pulse4, ověřené není.
  Nepovedené stažení spojení neukončí. Druhé spojení se neotevírá: se stejným ID klienta by si navzájem zavřela kanály.
- **Upozornění** (`WatchServices`): předávají se jen aplikace, které uživatel vybere, a jen když v telefonu zvoní nebo vibrují.
  Přístup k upozorněním (`PhoneNotificationService`) zapíná uživatel v nastavení telefonu. Průběhy, přehrávače, stálá oznámení
  a souhrny skupin se neposílají. Smazání platí oběma směry. Co přišlo bez hodinek v dosahu, dorazí po návratu, pokud to není starší
  30 minut. Hovor se ukáže jako obyčejné upozornění, přijmout ho z hodinek nejde. Obsah je jen v paměti: do logu ani do záznamu
  provozu se nezapisuje (`NOTIFICATION_DATA` má v záznamu jen velikost).
- **Hledání telefonu** (5039/5040): telefon zvoní přes naléhavé oznámení hlasitostí budíku (`FindPhone`), dokud ho uživatel
  neodklepne nebo neuplyne doba z hodinek.

**Ověřeno na fenixu 7 (2026-12-28):** upozornění bez Garmin Connect dorazilo i s diakritikou; odběr hodinky zapnuly 37 ms po
odpovědi telefonu. **Neověřeno:** trvalé spojení, mazání oběma směry, hledání telefonu, stažení souborů touto cestou a jestli zhasne
vykřičník u přehledu upozornění. Ten podle fóra Garminu znamená, že hodinky nemají spojenou aplikaci v telefonu.

Bez Garmin Connect nejdou Garmin Pay (přidání karty), aktualizace hodinek a satelitní data. Do účtu Garmin umí data dopravit Pulse4 samo:

### Soubory z hodinek do účtu Garmin

Volba „Posílat data z hodinek“ na stránce Garmin, ve výchozím stavu vypnutá (`WatchToGarmin`, od 2027-01-02). Nahrává původní soubory FIT,
které Pulse4 stáhlo samo (trvalé spojení, jednorázová synchronizace, kabel), na `POST /upload-service/upload`. Co zachytí vedle Garmin
Connect, neposílá, to do účtu dopraví Garmin Connect.

- **Druhy** (`file_id.type`): 4 aktivita, 15/28/32 monitoring, 44 metriky, 49 spánek, 68 HRV. Nastavení, váha a neznámé druhy ne.
- **Bez dvojích záznamů:** Garmin soubor pozná podle sériového čísla a času vytvoření a podruhé ho odmítne (409). Aktivita, která už má
  v Pulse4 číslo z účtu, se neposílá vůbec, ani ta, kterou uživatel smazal.
- **Neúplný soubor se nesmí poslat**, jeho celou verzi by pak Garmin nevzal. Denní soubory proto čekají, až hodinky založí další téhož druhu, až
  zůstanou stejné i při čtení o 30 minut později, nejdéle 24 hodin.
- **419** = hodinky nejsou v účtu, **403/412** = nejspíš chybí souhlas s nahráváním; fronta počká a zkusí to po hodině znovu.

Chování serveru (soubory typu 32, 49 a 68 přes tuto adresu, 409, 419) popisuje projekt `danmarg/fitbit2garmin`, který posílá vlastní
napodobené soubory. **Neověřeno:** nic z toho se skutečným účtem a původními soubory z hodinek, rytmus uzavírání souborů, 403/412, a jestli Garmin
z původních souborů dopočítá skóre spánku, Body Battery a připravenost stejně jako po Garmin Connect.

## Ovládání hodinek z telefonu

Na kartě hodinek v Nastavení, přes stálé spojení, jinak krátkou vlastní relací i vedle Garmin Connect
(`GarminDirectService.control` → `WatchControl`). **Na fenixu ověřeno jen zvonění hodinek (0.2.28, 2027-01-02: funguje, ale je potichu), zbytek oddílu ne.**

- **Najít hodinky** (`WatchFinder`): hodinky se rozezvoní (protobuf 5043, pole 12); žádost určuje jen dobu, ne hlasitost ani tón, proto se po
  55 s opakuje, nejdéle 10 minut. Když vlastní hledání
  odmítnou, zkusí se standardní profil Bluetooth Find Me (služba 0x1802), pokud ho nabízejí. Radar kreslí sílu signálu
  (`SignalRadar`), kterou měří telefon sám, takže funguje i bez zvonění. Ukazuje jen blíž a dál: směr ani metry ze síly signálu
  poznat nejdou a fenix 7 UWB nemá. Barva jde plynule od oranžové po zelenou podle síly signálu a graf drží poslední minutu
  (sloupec za sekundu, po výpadku mezera) s čárou nejsilnějšího signálu celého hledání, jako při směrování antény. Běží jen s otevřenou obrazovkou a ztracené spojení zkouší znovu.
- **Baterie**: přečte se po synchronizaci, po „Přečíst hodnoty teď“ a při ovládání. Údaj starší než 3 hodiny má u sebe čas.
- **Nastavení hodinek** (`WatchSettingsSession`): obrazovky, popisky i hodnoty posílají hodinky, pulse4 je jen kreslí
  (`WatchScreen`). Po každé změně se obrazovka načte znovu, platí tedy, co řeknou hodinky. Akce a mazání se potvrzují. Co umí jen
  hodinky nebo Garmin Connect, je zašedlé. Spojení se po minutě nečinnosti pustí. Do záznamu provozu se píše jen složení obrazovek
  (čísla a druhy položek); celé zprávy jen při zapnutém záznamu Bluetooth.

## Hledání telefonu vedle Garmin Connect

Výzvu „najít telefon“ posílají hodinky jen aplikaci, která s nimi má relaci GFDI. Při čtení vedle Garmin Connect ji pulse4
nemá, proto ho zastoupí, jen když připojený není (`PhoneStandIn`, běží v `GarminWatchListener`):

- 30 s po spojení, když se jiná aplikace neozvala, si pulse4 zkusí na párech, kde naposledy mluvil Garmin Connect, zaregistrovat
  relaci a hned ji zavře. Odmítnutí (stav 3) znamená, že tam jiná aplikace je, jen mlčí. Další pokus je za 15 minut ticha.
- Když jsou volné, drží relaci s vlastním ID na jiném páru a přijímá jen 5039/5040 a ohlášení nových dat. Soubory nestahuje.
- Jakmile uslyší cizí registraci nebo zprávu, kanál zavře. Když Garmin Connect připojený je, zvoní tedy jen on.
- Násilně ukončený Garmin Connect může v hodinkách nechat otevřený kanál. Výzvu na něm nikdo nepotvrdí a hodinky ji opakují; po
  druhém opakování stejného paketu zazvoní pulse4. Kanál zmizí vypnutím Bluetooth nebo odchodem z dosahu.

**Neověřeno na hodinkách:** celé převzetí, chování Garmin Connect při návratu a opakování výzvy bez potvrzení.

## Trénink rovnou do hodinek

Šipka do hodinek v Trénincích (dnešní trénink, naplánované tréninky i stránka jednoho tréninku) pošle trénink na dnešek až 6 dní dopředu přes Bluetooth, bez čekání na synchronizaci Garmin Connect
(`WatchWorkouts` → `GarminDirectService.upload` → `FileUpload`). S připojeným účtem Garmin se trénink zapíše i do něj,
ale až ve chvíli, kdy hodinky odpoví.

- **Co se posílá:** rozvrh (soubor FIT typu 7) a hned za ním všechny tréninky, na které odkazuje (typ 5). Hodinky si den spojí
  jen s tréninkem z téže dávky a každý rozvrh **nahradí celý jejich kalendář**. Proto s dneškem jdou i tréninky na dalších
  6 dní z kalendáře účtu a ty, které už Pulse4 poslalo přímo, dohromady nejvýš 10. Smazat trénink přes Bluetooth nejde.
- **Název:** v hodinkách i v Garmin Connect začíná „P4: “, aby bylo vidět, odkud trénink je.
- **Bez dvojího tréninku:** trénink, který je v účtu, jde v souboru staženém z Garminu, tedy se stejnou totožností, jakou mu
  dá i Garmin Connect. Vlastní soubor (`WatchFit`) se posílá bez účtu, nebo když se soubor z Garminu nepodaří stáhnout.
- **Kudy:** přes stálé spojení, když běží. Jinak krátká vlastní relace; vedle Garmin Connect na páru, který hodinky označí
  za volný. Relace po zápisu zavře své kanály.
- **Výsledek:** karta ho ukáže v barevném rámečku i jedním řádkem, když je sbalená: posílá se, je v hodinkách (kdy), je jen
  v Garmin Connect, nebo neprošel a proč.
- **Když to nevyjde:** bez spojení se do účtu nic nezapíše a aplikace se zeptá, jestli trénink poslat přes Garmin Connect. Když
  přenos selže až po spojení, trénink v účtu už je a karta to řekne. Veřejný
  způsob, jak synchronizaci Garmin Connect spustit z jiné aplikace, jsme nenašli.
- **Co se může ztratit:** plán z Garmin Coach a jiné položky, které v kalendáři tréninků účtu nejsou, zmizí z kalendáře
  v hodinkách do další synchronizace Garmin Connect. Bez připojeného účtu to platí pro všechny tréninky mimo Pulse4.

**Ověřeno na fenixu 7** (31. 12. 2026 a 1. 1. 2027, vedle Garmin Connect): hodinky trénink převzaly, po spuštění běhu ho samy nabídly
a po synchronizaci s Garmin Connect ho mají jednou.

## Nerušit podle telefonu

Volba na stránce Nastavení hodinek (`PhoneModeToWatch`, `PhoneModeMirror`, `WatchQuiet`), ve výchozím stavu vypnutá. Když telefon
začne omezovat upozornění, zapne se Nerušit i na hodinkách, a po skončení režimu se vypne.

- **Co se pozná:** jen to, že telefon upozornění omezuje (`getCurrentInterruptionFilter`, bez oprávnění). Který režim to
  způsobil (Spánek, Řízení…), Android jiným aplikacím neřekne. Režim, který Nerušit nezapíná, se proto nepřenese.
- **Kudy:** nastavení, které popisují samy hodinky (protobuf 42). Místo volby se hledá podle názvu v anglické nabídce a pamatuje se.
  Nastavení režimu spánku se vynechává, protože Nerušit v něm je jen předvolba na noc.
- **Co zapnul uživatel na hodinkách, zůstane.** Telefon vypíná jen to, co sám zapnul, a ruční vypnutí nevrací.
- **Mimo dosah:** změna se vyřídí po návratu hodinek podle toho, co platí v tu chvíli.
- **Podmínka:** zapnuté čtení hodinek. Změnu režimu Android hlásí jen běžící aplikaci.

**Neověřeno na hodinkách:** jestli fenix 7 volbu Nerušit do telefonu nabízí a jak se v nabídce jmenuje, a jestli režim Spánek
telefonů Samsung omezení upozornění zapíná.

## Omezení, která je potřeba vědět

- Samostatné párování nových hodinek: hodinky drží jen jedno spojení s telefonem. Když už v telefonu spárované jsou, odebírat se nemusí
  (viz stálé spojení výše); jinak je nutné je odebrat z Garmin Connect a z Bluetooth nastavení telefonu. Garmin Connect pak nedostává data, hodinky nedostávají aktualizace firmwaru
  ani satelitní data (pomalejší GPS fix). Cloudový konektor pulse4 přestane dostávat nová data.
- Podporovaný je jen transport V2 (multi-link), tj. zhruba modely od roku 2018. Starší transporty aplikace pozná a
  ohlásí, ale neumí je.
- Novější modely mohou vyžadovat ověření („auth negotiation“) nebo jiný synchronizační protokol; pulse4 je zatím
  zdvořile odmítá. Pokud hodinky bez nich odmítnou spolupracovat, ukáže to záznam provozu.
- Podmínky Garminu zpětnou analýzu zakazují; EU softwarová směrnice (čl. 6) ji povoluje pro interoperabilitu. Kód je
  napsaný načisto, bez převzetí kódu jiných projektů (viz provenance). Není to právní rada.

## Zabezpečení

- **Jen spárované a šifrované spojení.** Synchronizace začne až po dokončeném párování (bond). Pokud chybí, aplikace
  o párování požádá a počká na výsledek (90 s). Ve stavu „páruje se“ nebo bez bondu skončí chybou. Bond se ověřuje
  před spojením, po průzkumu služeb (před první výměnou dat) a hlídá se po celou dobu: zrušené párování spojení
  okamžitě ukončí. Android aplikaci neřekne přímo, jestli je linka zašifrovaná. Spoléháme na to, že spojení
  s bondem Android šifruje uloženým klíčem. **Neověřeno na skutečných hodinkách:** ověří to rozbor HCI snoop logu
  (`capture.sh stop` / `decodeCapture` vypíše řádek „# Šifrování: ANO/NE…“ podle událostí Encryption Change
  před prvním paketem Garmin služby).
- **Záznamy provozu se šifrují.** Záznam vzniká jen v paměti (limit ~8 MB) a na disk se uloží zapečetěný klíčem
  z Keystore jako ostatní data (`.gfdilog.enc`). Starší nešifrované záznamy se při prvním čtení zapečetí.
- **Balíček je bez polohy z provozu a bez sériového čísla** (`BundlePrivacy`). Ze záznamu provozu se do balíčku dostane
  čas, směr, velikost, správa kanálů a živé hodnoty; ostatní pakety se zkrátí na hlavičku, protože nesou polohu, údaje
  o hodinkách a obsah souborů. Dekódovaný výpis má jen druhy zpráv. Ve FIT souborech se sériové číslo přepíše nulami
  a součet se spočítá znovu. Trasy GPS v souborech aktivit zůstávají, proto se FIT soubory přikládají jen po zaškrtnutí.
  V telefonu zůstává záznam celý. Z balíčku tedy nejde soubor znovu složit z provozu; k tomu slouží přiložené FIT soubory.
- **Diagnostický ZIP** (rozšifrovaná data) se v telefonu maže hned po uložení, po sdílení do 15 minut a prošlé
  balíčky při každém startu aplikace.
- **Souhlas zákonného zástupce.** Nezletilý čekající na souhlas nesynchronizuje (worker ani ruční spuštění),
  stejně jako ostatní zdroje.
- **Horní meze.** Fronta notifikací Bluetooth (2048), schránka zpráv GFDI (512), rámec COBS (64 KB), soubor (16 MB),
  adresář (1 MB). Zahlcení ukončí spojení místo růstu paměti.

## Architektura

```
:app   GarminDirectCard (Nastavení → Zdroje dat)
       GarminDirectService ── GarminBleSyncWorker (WorkManager, 2 h)
       GarminWatchListener (čtení vedle Garmin Connect) ── BleSessionService
       WatchCompanion (stálé spojení bez Garmin Connect) ── BleSessionService, PhoneNotificationService, FindPhone
       BleGattClient (BluetoothGatt, serializované operace) ── GarminBleLink : GattLink
       CompanionPairing (CompanionDeviceManager)
:garmin-ble (čistý JVM, testovaný)
       MultiLink (handle 0 = správa kanálů) → CobsFrameAssembler + Cobs → GfdiCodec (délka, ID, CRC-16)
       GfdiSession (handshake, automatické odpovědi) → FileSync (adresář, stažení, evidence)
       SharedLinkListener (cizí přenos → FIT soubory), LiveValueReader (živé hodnoty)
       WatchServices (upozornění a hledání telefonu přes trvalou relaci), WatchControl (hledání hodinek, baterie, nastavení)
       GarminDirectSync → FitHealthImporter (:fit-import) → GarminDirectMapper → MetricObservation
       sim/FakeGarminWatch, tools/Capture (btsnoop + .gfdilog → čitelný výpis)
```

## Jak ověřit na vlastních hodinkách (pro uživatele)

### A) Záznam synchronizace s Garmin Connect (referenční chování)

Ještě **před** odpárováním od Garmin Connect je nejcennější zaznamenat, co dělá oficiální aplikace:

1. Na telefonu zapnout Možnosti pro vývojáře a Ladění USB, připojit telefon k počítači.
2. `tools/garmin-ble/capture.sh start`
3. V Garmin Connect spustit synchronizaci hodinek a počkat na dokončení.
4. `tools/garmin-ble/capture.sh stop` → `captures/garmin-*/decoded.txt` obsahuje dekódované zprávy GFDI.

Pokud zapnutí snoop logu přes adb na daném telefonu nejde, zapněte ho ručně v Možnostech pro vývojáře
(„Protokol Bluetooth HCI snoop“ → Povoleno) a vypněte/zapněte Bluetooth.

### B) Záznam synchronizace s pulse4

1. Odebrat hodinky z Garmin Connect a z Bluetooth nastavení telefonu.
2. V pulse4: Nastavení → Diagnostika → zapnout „Zaznamenávat Bluetooth provoz s hodinkami“ (volitelně i „Zaznamenávat log aplikace“).
3. Nastavení → Zdroje dat → Garmin → „Garmin přímo z hodinek“ → Spárovat hodinky → Synchronizovat.
4. Po synchronizaci (úspěšné i neúspěšné): Nastavení → Diagnostika → vybrat, co přibalit
   (provoz BLE, stažené FIT soubory, log aplikace, informace o telefonu/hodinkách) → „Sdílet ZIP“ nebo „Uložit ZIP“.
   Nic se neodesílá automaticky; ZIP vzniká jen na vyžádání a odchází jen tam, kam ho uživatel sám pošle.
5. ZIP obsahuje `README.txt` se seznamem souborů, každý `.gfdilog` má vedle sebe už dekódovaný `.decoded.txt`.
   Ruční rozbor: `tools/garmin-ble/capture.sh decode soubor.gfdilog`.
6. „Smazat diagnostické záznamy“ odstraní logy provozu, log aplikace a vytvořené ZIPy (stažená data ani evidenci synchronizovaných souborů nemaže).

Oba záznamy obsahují zdravotní data a identifikátory hodinek: nesdílet veřejně.

## Testy

```
./gradlew :garmin-ble:test :fit-import:test
```

Testy celé cesty (`SessionTest`) skládají skutečné FIT soubory přes oficiální FIT SDK, pouští je přes simulátor
hodinek s MTU 20 i 244, s poškozenou částí přenosu, s druhou synchronizací (evidence) a ověřují i rozbor vlastního
záznamu provozu. `BtSnoopTest` ověřuje čtení syntetického HCI snoop logu včetně fragmentovaných L2CAP paketů.

## Kontroly na skutečných hodinkách

Tohle simulátor rozhodnout neumí. Každou položku ověřit se zapnutým záznamem provozu (Nastavení → Diagnostika)
a výsledek zapsat do deníku v `docs/garmin-ble-provenance.md`.

| # | Co ověřit | Jak | Co znamená neúspěch |
|---|---|---|---|
| 1 | Hodinky přijmou 13bajtovou žádost REGISTER a CLOSE_ALL | první synchronizace; v záznamu musí být `RegisterResponse` se stavem 0 | karta ohlásí „Hodinky neodpověděly na žádost o registraci GFDI“ |
| 2 | Výběr hodinek: hodinky inzerují 128bitové UUID služby V2 | sken v nRF Connect; hodinky se musí objevit v systémovém výběru při párování | hodinky ve výběru chybí; filtr je třeba změnit na jméno |
| 3 | Který pár charakteristik a druh zápisu model nabízí | řádek „GATT pár“ v záznamu; vlastnosti charakteristiky 282x v nRF Connect | „Garmin služba V2 neobsahuje žádný známý pár“ nebo „Zápis selhal“ |
| 4 | AUTH_NEGOTIATION (5101) na novějších modelech | v záznamu žádost a naše odpověď; synchronizace pokračuje | hodinky po odpovědi ukončí spojení |
| 5 | Zmenšená sada schopností (`SYNC_AND_TIME`) stačí | hodinky po SYNC_READY pošlou SYNCHRONIZATION a adresář jde stáhnout | přidat bity podle Gadgetbridge a porovnat záznamy |
| 6 | Hodinky po TIME_UPDATED požádají o čas a nastaví ho | změnit pásmo telefonu, synchronizovat, zkontrolovat čas hodinek | hodinky čas nepřevezmou (nezbývá než GPS nebo Garmin Connect) |
| 7 | Pořadí polí letního času v odpovědi na čas | v létě synchronizovat a po změně času zkontrolovat, že se hodinky posunuly správně | pole v `CurrentTimeRequest.response` prohodit |
| 8 | Jedna, nebo dvě odpovědi na DEVICE_INFORMATION | Gadgetbridge posílá nejdřív holé ACK a potom ACK s údaji; pulse4 jen druhé | handshake se zastaví po DEVICE_INFORMATION |
| 9 | Rytmus značek `sleep_level` a kde jsou zdřímnutí | jeden soubor spánku a jeden den se zdřímnutím přes `FitInspector` | fáze spánku nebo zdřímnutí nesedí s hodinkami |
| 10 | Vypisují hodinky soubor spánku nebo HRV už během noci | výpis adresáře při synchronizaci okolo půlnoci | večerní část noci se objeví pod dalším dnem (počítá se s tím) |
| 11 | Která pole klidového tepu firmware plní a k jakému dni patří čas záznamu | `FitInspector` na souboru monitoringu, porovnat s hodnotou v hodinkách | klidový tep o den posunutý nebo jen jako odhad |
| 12 | Telefon předává notifikace pro Garmin Connect i pulse4 (**ano**, fenix 7 a Samsung, 2026-12-26) | zapnout „Spolu s Garmin Connect“, otevřít Garmin Connect a stáhnout obrazovku dolů | karta zůstane na „hodinky zatím Garmin Connectu nic neposlaly“; zbývá Garmin účet nebo USB |
| 13 | Kterým přenosem fenix 7 soubory posílá (GFDI 5004, nebo vlastní kanál) | záznam provozu z bodu 12: řádky „Odposlech: služba 0x…“ | „Nedošlo celých“ roste; tvar proudu doplnit podle záznamu |
| 14 | Živé služby se vedle Garmin Connect zaregistrují | tlačítko „Přečíst hodnoty teď“ | „Živé hodnoty teď čte jiná aplikace“ nebo nesmyslná hodnota (rozložení opravit podle záznamu) |
| 14a | Služba 12 posílá při ranním měření HRV časy mezi údery (fenix 7: ano, 2027-01-01; zbývají jiné modely) | karta ranního měření: „Údery čtu přímo z hodinek“ a přibývající údery | u výsledku „Přímé čtení z hodinek nevyšlo“ s důvodem, nebo údery neodpovídají tepu |
| 15 | Stálé spojení bez Garmin Connect vydrží a stahuje soubory | vzít Garmin Connect oprávnění „Zařízení v okolí“, vypnout a zapnout Bluetooth, zapnout stálé spojení | stav „spojené s jinou aplikací“, nebo opakované odpojování v záznamu |
| 16 | Upozornění jde na hodinkách smazat a zmizí i po zavření v telefonu | vybrat aplikaci, poslat si zprávu | v záznamu chybí 5034 s příkazem 128 nebo odpověď na 5033 s druhem 2 |
| 17 | Hledání telefonu | ovládací prvek na hodinkách při stálém spojení | v záznamu chybí 5039 |
| 21 | Hodinky se vedle Garmin Connect rozezvoní a utiší | „Najít“ u jména hodinek | v logu `ring: own=…, Find Me 0x1802=…` a „Hledání hodinek: odpověď“; zpráva, že rozezvonit nejdou |
| 22 | Radar reaguje na přibližování, i vedle Garmin Connect | s otevřeným hledáním odejít do jiné místnosti a zpět | kruh, barva ani graf se nehýbou, nebo skáčou; upravit meze v `SignalRadar` |
| 23 | Baterie a nastavení hodinek | číslo u jména hodinek; „Nastavení hodinek“, změnit jeden přepínač a zkontrolovat ho na hodinkách | v záznamu „Nastavení hodinek …: druh, odpověď“ jiná než 0, nebo chybějící položky |
| 24 | Hledání telefonu převezme pulse4 za Garmin Connect | vypnout Garmin Connect, vypnout a zapnout Bluetooth, počkat minutu a spustit hledání na hodinkách; pak totéž se spuštěným Garmin Connect | v logu `another app on …: false`, `watch looks for the phone`; telefon nezvoní, nebo s Garmin Connect zvoní dvakrát |
| 20 | Silový a kardio trénink s cviky projde na hodinkách celý | poslat jeden silový (série, opakování, váha, pauzy) a jeden kardio trénink, spustit je a projít kroky; totéž přes účet Garmin | hodinky trénink odmítnou, cvik má jiný název nebo chybí opakování, váha či pauza |
| 21 | Nerušit na hodinkách podle telefonu | Nastavení hodinek → zapnout „Nerušit podle telefonu“, v telefonu zapnout a vypnout Spánek a Nerušit | text, že hodinky přepnutí neumožňují; složení obrazovek je v záznamu provozu („Nastavení hodinek“) |
