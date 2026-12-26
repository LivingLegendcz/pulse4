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
  - **monitoring** → tep (15min průměry), kroky (denní součet z kumulativních čítačů), klidový tep, stres, **Body Battery** (nezdokumentovaná pole Garminu `stress_level` f3 a `record` f143), dech, SpO2,
  - **spánek** → délka, fáze (hluboký, lehký, REM, bdění), počet probuzení, skóre spánku,
  - **HRV** → noční průměr (souhrn z hodinek, jinak průměr pětiminutových hodnot).
- Inspekce FIT souborů (`FitInspector` / `fit/inspekce.txt` v diagnostickém ZIPu i `./gradlew :garmin-ble:inspectFit -Pfit=...`)
  pro rychlé ověření nezdokumentovaných polí na konkrétním firmwaru (Fenix 7, Forerunner 955, Venu 2S).
- Uložení jako `MetricObservation` s `Provider.GARMIN_DIRECT`, deterministická ID (opakovaná synchronizace přepisuje,
  neduplikuje), kroky se slučují pravidlem „vyšší denní stav vyhrává“.
- Surové FIT soubory se ukládají šifrovaně (`noBackupFilesDir/garmin-ble/fit/*.fit.enc`, omezeno na 60 souborů / 32 MB) pro pozdější přepočet.
- Synchronizace na pozadí přes WorkManager každé 2 hodiny (plán přežije restart telefonu), ruční synchronizace v kartě.
- Hodinky se nemění: soubory se po stažení **neoznačují** jako archivované (`FileSyncOptions.archiveAfterDownload = false`).
- **Koexistenční režim vedle Garmin Connect (experimentální):** v kartě *Garmin přímo z hodinek* lze vybrat už spárované hodinky
  z Android Bluetooth (bez odpárování z Garmin Connect). Pulse4 pak zkusí záložní GATT pár (`2811/2821` / `2812/2822`),
  neposílá `CLOSE_ALL`, `PAIR_COMPLETE` ani `HOST_DID_ENTER_FOREGROUND` a soubory nearchivuje. Pokud firmware druhý GFDI
  kanál odmítne nebo odpojí Garmin Connect, lze přepnout na samostatné párování nebo použít USB-C MTP.
  **Výsledek na fenixu 7 (2026-12-26, verze 0.2.18): nejde.** Registrace GFDI skončila stavem 3, který veřejný popis
  protokolu (dokumentace Gadgetbridge „Garmin Protocol“) uvádí jako ALREADY_IN_USE: službu GFDI drží jiný klient,
  tedy připojený Garmin Connect (klient s ID 1). Hodinky přidělují GFDI jen jednomu klientovi naráz a Garmin Connect
  ho drží po celou dobu spojení. Souběžně s Garmin Connect tedy přes Bluetooth historii (FIT soubory) stáhnout nelze.
  Data, která jdou do Garmin Connect, má pulse4 přes konektor Garmin účtu („Načíst Garmin“) nebo kabelem USB-C.
  Aplikace stav 3 hlásí srozumitelně a tuto cestu nenabízí jako první volbu.
- **USB-C MTP s automatickým otevřením:** po připojení hodinek Garmin (USB VID `0x091E`) kabelem k telefonu Android nabídne
  otevření Pulse4 přímo na záložce *Nastavení → Zdroje dat*.
- V release buildu je experimentální BLE karta i záložka Diagnostika skrytá za přepínač v *Nastavení → Jednotky & Mapy → O aplikaci*. USB-C MTP je dostupné přímo ve *Zdrojích dat*.

## Omezení, která je potřeba vědět

- Hodinky drží jen jedno spojení s telefonem. Před spárováním s pulse4 je nutné hodinky odebrat z Garmin Connect
  a z Bluetooth nastavení telefonu. Garmin Connect pak nedostává data, hodinky nedostávají aktualizace firmwaru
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
       BleGattClient (BluetoothGatt, serializované operace) ── GarminBleLink : GattLink
       CompanionPairing (CompanionDeviceManager)
:garmin-ble (čistý JVM, testovaný)
       MultiLink (handle 0 = správa kanálů) → CobsFrameAssembler + Cobs → GfdiCodec (délka, ID, CRC-16)
       GfdiSession (handshake, automatické odpovědi) → FileSync (adresář, stažení, evidence)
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
| 5 | Zmenšená sada schopností (`SYNC_AND_TIME`) stačí | hodinky po SYNC_READY pošlou SYNCHRONIZATION a adresář jde stáhnout | zkusit `HostCapabilities.EVERYTHING` a porovnat záznamy |
| 6 | Hodinky po TIME_UPDATED požádají o čas a nastaví ho | změnit pásmo telefonu, synchronizovat, zkontrolovat čas hodinek | hodinky čas nepřevezmou (nezbývá než GPS nebo Garmin Connect) |
| 7 | Pořadí polí letního času v odpovědi na čas | v létě synchronizovat a po změně času zkontrolovat, že se hodinky posunuly správně | pole v `CurrentTimeRequest.response` prohodit |
| 8 | Jedna, nebo dvě odpovědi na DEVICE_INFORMATION | Gadgetbridge posílá nejdřív holé ACK a potom ACK s údaji; pulse4 jen druhé | handshake se zastaví po DEVICE_INFORMATION |
| 9 | Rytmus značek `sleep_level` a kde jsou zdřímnutí | jeden soubor spánku a jeden den se zdřímnutím přes `FitInspector` | fáze spánku nebo zdřímnutí nesedí s hodinkami |
| 10 | Vypisují hodinky soubor spánku nebo HRV už během noci | výpis adresáře při synchronizaci okolo půlnoci | večerní část noci se objeví pod dalším dnem (počítá se s tím) |
| 11 | Která pole klidového tepu firmware plní a k jakému dni patří čas záznamu | `FitInspector` na souboru monitoringu, porovnat s hodnotou v hodinkách | klidový tep o den posunutý nebo jen jako odhad |
| 12 | Koexistence vedle Garmin Connect na záložním páru | synchronizace s běžícím Garmin Connect | **fenix 7 (2026-12-26): registrace GFDI stav 3 = kanál drží Garmin Connect**; zbývá Garmin účet, USB nebo samostatné párování |
