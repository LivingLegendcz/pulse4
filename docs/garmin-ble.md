# Garmin přímo z hodinek přes Bluetooth (bez Garmin Connect a cloudu)

Stav: **experimentální, neověřeno na skutečných hodinkách.** Celá cesta je otestovaná proti simulátoru hodinek
napsanému podle stejné specifikace (`FakeGarminWatch`), ale shoda simulátoru se skutečnými hodinkami se teprve musí
potvrdit záznamem provozu (viz níže). Seznam všech protokolových konstant a jejich stav ověření je v
[`garmin-ble-provenance.md`](garmin-ble-provenance.md).

## Co to umí

- Spárování hodinek přes systémový `CompanionDeviceManager` (bez oprávnění k poloze a bez skenování v aplikaci),
  oprávnění „Zařízení v okolí“ (`BLUETOOTH_CONNECT`) na Androidu 12+.
- Spojení přes GATT službu Garmin V2 (multi-link), registraci GFDI, handshake (informace o zařízení, konfigurace,
  systémové události), odpovědi na žádosti hodinek o čas.
- Výpis adresáře souborů v hodinkách a stažení nových FIT souborů po částech s průběžnou kontrolou CRC, opakováním
  poškozené části a evidencí stažených souborů (soubor se zapíše do evidence až po uložení dat).
- Rozpoznání obsahu FIT souborů podle zpráv (ne podle nezdokumentovaných čísel podtypů):
  - **aktivity** → stávající import FIT (`ImportService.importFit`), stejně jako ruční import,
  - **monitoring** → tep (15min průměry), kroky (denní součet z kumulativních čítačů), klidový tep, stres, dech, SpO2,
  - **spánek** → délka, fáze (hluboký, lehký, REM, bdění), počet probuzení, skóre spánku,
  - **HRV** → noční průměr (souhrn z hodinek, jinak průměr pětiminutových hodnot).
- Uložení jako `MetricObservation` s `Provider.GARMIN_DIRECT`, deterministická ID (opakovaná synchronizace přepisuje,
  neduplikuje), kroky se slučují pravidlem „vyšší denní stav vyhrává“.
- Surové FIT soubory se ukládají šifrovaně (`noBackupFilesDir/garmin-ble/fit/*.fit.enc`) pro pozdější přepočet.
- Synchronizace na pozadí přes WorkManager každé 2 hodiny (plán přežije restart telefonu), ruční synchronizace v kartě.
- Hodinky se nemění: soubory se po stažení **neoznačují** jako archivované (`FileSyncOptions.archiveAfterDownload = false`).

Body Battery v FIT souborech není ve veřejném FIT profilu, proto se zatím nečte.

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

## Architektura

```
:app   GarminDirectCard / HrvTestCard (Nastavení → Zdroje dat)
       GarminDirectService ── GarminBleSyncWorker (WorkManager, 2 h)
       BleGattClient (BluetoothGatt, serializované operace) ── GarminBleLink : GattLink
       CompanionPairing (CompanionDeviceManager)
:garmin-ble (čistý JVM, testovaný)
       MultiLink (handle 0 = správa kanálů) → CobsFrameAssembler + Cobs → GfdiCodec (délka, ID, CRC-16)
       GfdiSession (handshake, automatické odpovědi) → FileSync (adresář, stažení, evidence)
       GarminDirectSync → FitHealthImporter (:fit-import) → GarminDirectMapper → MetricObservation
       sim/FakeGarminWatch, tools/Capture (btsnoop + .gfdilog → čitelný výpis)
:ble-heart-rate (čistý JVM, testovaný)
       HeartRateMeasurement (0x2A37), RrCleaner, HrvCalculator, HrvSession, HrvSessionMapper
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
2. V pulse4: Nastavení → Zdroje dat → „Garmin přímo z hodinek“ → zapnout „Zaznamenávat provoz“ → Spárovat hodinky.
3. Po synchronizaci (úspěšné i neúspěšné) „Uložit poslední záznam“ a soubor `.gfdilog` poslat vývojáři.
4. Rozbor: `tools/garmin-ble/capture.sh decode pulse4-garmin.gfdilog`.

Oba záznamy obsahují zdravotní data a identifikátory hodinek: nesdílet veřejně.

## Ranní měření HRV (bonus)

Standardní Bluetooth Heart Rate Profile (0x180D) s RR intervaly: hrudní pásy (Polar H10, Garmin HRM, Wahoo…) a
hodinky v režimu „vysílat tep“. Karta „Ranní měření HRV“ spáruje senzor, 3 minuty sbírá RR intervaly, odfiltruje
artefakty (meze 300–2000 ms, odchylka > 20 % od lokálního mediánu) a uloží rMSSD jako `HRV` a průměrný tep jako
`HEART_RATE` s `Provider.BLE_SENSOR`. Kvalita: OK pod 5 % artefaktů, ESTIMATED pod 15 %, jinak SUSPECT.
Pozor: hodinky ve vysílání tepu často RR intervaly neposílají (jen tep) — pak měření skončí hláškou o nedostatku úderů.

## Testy

```
./gradlew :garmin-ble:test :ble-heart-rate:test :fit-import:test
```

Testy celé cesty (`SessionTest`) skládají skutečné FIT soubory přes oficiální FIT SDK, pouští je přes simulátor
hodinek s MTU 20 i 244, s poškozenou částí přenosu, s druhou synchronizací (evidence) a ověřují i rozbor vlastního
záznamu provozu. `BtSnoopTest` ověřuje čtení syntetického HCI snoop logu včetně fragmentovaných L2CAP paketů.
