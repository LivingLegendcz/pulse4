# Provenience protokolu Garmin BLE

Účel: u každého poznatku o protokolu vést, odkud pochází a jestli je ověřený na skutečných hodinkách. Kód v
`:garmin-ble` je napsaný načisto; **nebyl převzat ani přepsán kód žádného jiného projektu** (Gadgetbridge,
garmin-ble a další jsou pod AGPL). Použita jsou jen obecně známá fakta o formátu (čísla zpráv, rozložení bajtů),
veřejné specifikace a vlastní testy.

Legenda stavu:
- **standard**: veřejná specifikace (Bluetooth SIG, FIT SDK, RFC, odborná literatura), ověřeno testem proti referenci,
- **hypotéza**: obecně známé chování Garmin protokolu, implementováno podle něj, **čeká na ověření záznamem**,
- **ověřeno**: potvrzeno záznamem z hodinek uživatele (doplnit model, firmware, datum a odkaz na záznam).

| Poznatek | Kde v kódu | Zdroj | Stav |
|---|---|---|---|
| CRC-16 (nibble tabulka 0x0000, 0xCC01, …) | `GarminCrc` | FIT SDK, FIT File Protocol, kap. CRC; test proti `com.garmin.fit.CRC` | standard |
| Garmin/FIT epocha 1989-12-31 | `GarminTime` | FIT SDK, typ `date_time` | standard |
| COBS | `Cobs` | Cheshire & Baker 1999; referenční vektory v testu | standard |
| Rámec GFDI zabalený v COBS s oddělovači 0x00 | `Cobs.frame`, `CobsFrameAssembler` | obecně známé | hypotéza |
| Rámec GFDI `délka u16, ID u16, data, CRC u16` (LE, délka včetně CRC) | `GfdiCodec` | obecně známé | hypotéza |
| Komprimované ID zprávy (bit 15, seq v bitech 8–14, ID = spodní bajt + 5000) | `GfdiCodec.decode` | obecně známé | hypotéza |
| Čísla zpráv 5000–5101 | `GfdiId` | obecně známé | hypotéza |
| Stavové kódy odpovědi (ACK 0, NAK 1, …) | `GfdiStatus` | obecně známé | hypotéza |
| GATT služba V2 `6a4e2800-667b-11e3-949a-0800200c9a66`, RX/TX páry `2810/2820` až `2814/2824`; druh zápisu podle vlastností TX charakteristiky | `GarminGatt`, `GarminBleLink` | obecně známé; ověřitelné GATT průzkumem (nRF Connect) | hypotéza |
| Starší služby V1 `6a4e2401…`, V0 `9b012401…` (jen rozpoznání) | `GarminGatt` | obecně známé | hypotéza |
| ML: první bajt paketu = handle, handle 0 = správa kanálů | `MultiLink` | obecně známé | hypotéza |
| MLR (Multi-Link Reliable): 2bajtová hlavička `1HHH RRRR \| RRSS SSSS`, okno mod 64, ACK a retransmit | `MlrHeader`, `MlrChannel`, `GfdiSession` | obecně známé (Fenix 7, FR 955, Venu 2S) | hypotéza |
| `AUTH_NEGOTIATION` (5101): žádost `bajt u8, příznaky u32`; odpověď `ACK, výsledek 0, ozvěna bajtu a příznaků` | `AuthNegotiation`, `GfdiSession` | obecně známé | hypotéza |
| `PROTOBUF_REQUEST` / `RESPONSE` (5043/5044) + standardní Protobuf binární wire formát | `ProtobufPacket`, `ProtobufWire`, `CaptureDecoder` | Google Protobuf spec (wire), hlavička 14 B (`číslo žádosti u16, posun u32, celkem u32, délka části u32`) z vlastního záznamu 2026-12-26 | ověřeno záznamem (fenix 7) |
| Body Battery v Garmin FIT (`stress_level` pole 3, `record` pole 143) | `FitHealthImporter`, `FitInspector` | obecně známé; ověřitelné přes `FitInspector` na reálných FIT souborech | hypotéza |
| USB-C MTP složky `GARMIN/{Activity,Monitor,Sleep,HRVStatus,Metrics,Weight}`, USB VID `0x091E` | `GarminWatchFiles`, `GarminUsbMtpService` | USB-IF VID, Android MTP API, standardní adresářová struktura Garmin | standard |
| Správa kanálů: typ u8, ID klienta u64, služba u16, odpověď + stav, handle, příznak spolehlivosti; žádosti telefonu mají 13 B (poslední bajt: registrace 0/2 = spolehlivý transport, zavření všech 0) | `MlMgmt`, `MultiLink` | obecně známé | hypotéza |
| Kódy služeb ML (GFDI = 1, realtime HR = 6, …) | `MlService` | obecně známé | hypotéza |
| DEVICE_INFORMATION: verze protokolu, produkt, unit ID, FW, max. paket, 3 řetězce s délkou | `DeviceInformation` | obecně známé | hypotéza |
| Odpověď hostitele na DEVICE_INFORMATION (ACK + údaje o telefonu); poslední bajt příznaků = 1 pro hodinky s protokolem 1xx | `HostInformation` | obecně známé; pulse4 se představuje jako „pulse4/Android“, nic nepředstírá | hypotéza |
| CONFIGURATION: délka u8 + bitová maska schopností (13 B); bit 0 FIT link, 3 synchronizace, 4 a 5 kdo ji zahajuje, 71 žádost o čas | `HostCapabilities`, `Configuration.host` | obecně známé pořadí schopností; zmenšenou sadu `SYNC_AND_TIME` zatím nikdo na hodinkách neověřil, `EVERYTHING` je sada pro srovnání | hypotéza |
| Systémové události (SYNC_READY 8, SYNC_COMPLETE 0, …) | `SystemEvent` | obecně známé | hypotéza |
| SYNCHRONIZATION: typ u8, délka masky u8, maska | `SynchronizationRequest` | obecně známé | hypotéza |
| CURRENT_TIME_REQUEST a odpověď (ref. ID, čas, posun, přechod po příštím, příští přechod); čas vždy podle pásma telefonu | `CurrentTimeRequest` | obecně známé; pořadí přechodů nejisté (v zimě vyjde stejně, v létě ne) | hypotéza |
| Po CONFIGURATION: TIME_UPDATED (16), SYNC_READY, dotaz SUPPORTED_FILE_TYPES_REQUEST (5031, bez dat) | `GfdiSession.connect`, `SupportedFileTypes` | obecně známé | hypotéza |
| Zpráva, kterou telefon nezná, dostane RESPONSE se stavem „nepodporováno“ | `GfdiSession.onFrame` | obecně známé | hypotéza |
| DOWNLOAD_REQUEST: index u16, posun u32, typ u8, CRC semínko u16, velikost u32; index 0 = adresář | `DownloadRequest` | obecně známé | hypotéza |
| Odpověď na stažení: stav stažení u8, velikost u32 | `DownloadResponse` | obecně známé | hypotéza |
| FILE_TRANSFER_DATA: příznaky u8, průběžné CRC u16, posun u32, data; potvrzení stavem + dalším posunem | `FileTransferData` | obecně známé | hypotéza |
| Položka adresáře 16 B | `DirectoryEntry` | obecně známé | hypotéza |
| Datový typ 128 = FIT, podtypy 1–40 = výčet `File` FIT SDK | `FitFileTypes` | FIT SDK (podtypy), obecně známé (128) | standard / hypotéza |
| Podtypy 41, 44, 49 (spánek), 68 (HRV status) | `FitFileTypes` | obecně známé, nejisté; synchronizace na nich nezávisí | hypotéza |
| SET_FILE_FLAG, bit archivace 0x10 | `SetFileFlags` | obecně známé; **vypnuto** | hypotéza |
| Rozložení polí FIT zpráv monitoring, sleep_level, sleep_assessment, hrv_value, hrv_status_summary, stress_level, respiration_rate, spo2_data, nap_event | `FitHealthImporter` | FIT SDK 21.221 (veřejný profil) | standard |
| Klidový tep dne = `monitoring_hr_data` pole 1 (`current_day_resting_heart_rate`); pole 0 je sedmidenní průměr | `FitHealthImporter`, `GarminDirectMapper` | FIT SDK 21.221 (popis polí); která pole plní konkrétní firmware a zda čas záznamu značí začátek, nebo konec dne, ověřeno není | standard / hypotéza |
| Význam času `sleep_level`: značka je konec fáze (horní mez), ne začátek; rytmus zápisu (po minutě, nebo jen při změně fáze) | `FitHealthImporter.segments` | Garmin soubory spánku nedokumentuje; čtení jako horní mez je obecně známé chování, rytmus neznámý (kód zvládá oba) | hypotéza |
| Událost spánku ve zprávě `event` (událost 74, typ 0 = začátek) jako dolní mez první fáze | `FitHealthImporter.onEvent` | obecně známé; mimo veřejný profil | hypotéza |
| Hodinky bez výpočtu fází: surové vzorky spánku (zpráva 274), jeden na minutu od `file_id.time_created`; uloží se jen odhad délky | `FitHealthImporter`, `GarminDirectSleep` | obecně známé; mimo veřejný profil | hypotéza |
| Zdřímnutí: zpráva `nap_event`; ve kterém souboru ji hodinky posílají, ověřeno není. Krátké denní okno `sleep_level` se také ukládá jako zdřímnutí | `FitHealthImporter`, `GarminDirectSleep`, `GarminDirectMerge` | FIT SDK 21.221 (pole); umístění neznámé | standard / hypotéza |
| `timestamp_16` dopočet od předchozího záznamu monitoringu (před prvním od `monitoring_info`) | `FitHealthImporter` | FIT SDK, „Compressed timestamps“ | standard |
| Den kroků podle místního času hodinek (`monitoring_info.local_timestamp` − `timestamp`) | `FitHealthImporter`, `GarminDirectMapper` | FIT SDK 21.221 (pole) | standard |
| Kroky = `cycles` u chůze/běhu, kumulativní za den | `FitHealthImporter`, `GarminDirectMapper` | FIT profil (subpole `steps`); denní nulování = obecně známé | hypotéza |
| Stavy registrace ML (3 = ALREADY_IN_USE); u spolehlivého kanálu má handle v odpovědi nastavený nejvyšší bit (0x86 = kanál 6) | `MlRegisterStatus`, `MlMgmt.RegisterResponse` | veřejný popis protokolu Gadgetbridge („Garmin Protocol“), jen fakta | stav 3 ověřen (fenix 7, 2026-12-26), zbytek hypotéza |
| Stav registrace 3 nese místo kanálu číslo notifikační charakteristiky pro nový pokus (bajty `10 28` = 0x2810) | `MlMgmt.RegisterResponse.tryOn` | dokumentace projektu AngelFreak/Nimrag-Connect (jen fakta), záznam z fenixu 7 | v záznamu 2026-12-26 odmítnutí na 2811 a úspěch na 2810; automatický nový pokus na hodinkách neověřený |
| Upozornění: 5033 ohlášení (`druh, příznaky, kategorie, počet, id u32, příznaky telefonu`), 5034 dotaz na obsah, 5035 obsah (`celkem u16, průběžné CRC u16, posun u16, data`), 5036 odběr; schopnost 6 (GNCS) | `WatchServices`, `NotificationQuery` | veřejná implementace Gadgetbridge (jen fakta); tvar dotazů 5034 a 5036 z vlastního záznamu | dotazy ověřené záznamem (fenix 7, 2026-12-26), odesílání z pulse4 vedle Garmin Connect 2026-12-27 neprošlo (odběr zůstal vypnutý) |
| Odpověď na protobuf 5043: `číslo žádosti u16, posun u32, přijato/zahozeno u8, důvod u8` (100 = neznámá žádost) | `ProtobufPacket.refusal` | veřejná implementace Gadgetbridge (jen fakta); tvar kladné odpovědi z vlastního záznamu | tvar ověřen záznamem (fenix 7), odmítnutí neověřené |
| Tlačítka upozornění: údaj 127 = `počet u8, (kód u8, umístění u8, délka u8, text)*`, kód 98 = zavřít; volba přijde v 5034 jako příkaz 128 + kód; schopnosti 8 a 9, hledání telefonu 5039 (`sekundy u8`) a 5040 | `NotificationQuery`, `WatchServices` | veřejná implementace Gadgetbridge (jen fakta) | neověřené |
| Ohlášení nového souboru: protobuf služba 43, pole 12 (po něm si Garmin Connect soubor stáhne kanálem 0x2018 až 0xE018) | `FileNews` | vlastní záznamy provozu 2026-12-26 a 27 | ověřeno záznamem (fenix 7) vedle Garmin Connect; na vlastním spojení pulse4 neověřené |
| Hledání hodinek: protobuf pole 12, v něm 1 = hledej (1 = sekundy), 2 = odpověď (1 = stav, 200 chyba), 3 = konec | `WatchControl` | veřejná implementace Gadgetbridge (jen fakta) | zvonění ověřené na fenixu (2027-01-02), ostatní ne |
| Baterie: protobuf pole 8, v něm 2 = dotaz, 3 = odpověď (2 = procenta) | `WatchControl` | veřejná implementace Gadgetbridge (jen fakta) | neověřené |
| Nastavení hodinek: protobuf pole 42, v něm 1/2 popis obrazovky, 3/4 hodnoty, 5/6 změna, 8/9 úvod s jazykem; úvodní obrazovka 36352; schopnosti 9 (hledání) a 92 (nastavení); druhy položek a cílů | `WatchControl`, `WatchScreen`, `WatchEntry`, `WatchChange` | veřejná implementace Gadgetbridge (jen fakta) | neověřené |
| Find Me: služba 0x1802, charakteristika 0x2A06, hodnota 2 = silné upozornění, 0 = konec | `WatchRinger` | Bluetooth SIG, Find Me Profile a Immediate Alert Service | standard; že ho hodinky nabízejí, neověřené |
| Android předá notifikaci všem aplikacím, které si ji v telefonu zapsaly, na jednom společném spojení | `SharedLinkListener`, `BleGattClient.listen` | zdrojový kód Androidu (AOSP, Bluetooth stack: `gatt_process_notification`, `BTA_GATTC_RegisterForNotifications`) | hypotéza pro Samsung |
| Obsah souboru vlastním kanálem ML (služby 0x2018, 0x4018 … 0xE018, střídají se dokola), konec = zavření kanálu; 3 bajty hlavičky a obsah zabalený zlib | `SharedLinkListener`, `FitExtractor` | dokumentace projektu mskerwiderski/GarminHRM600 (MIT), popis Gadgetbridge; záznam z fenixu 7 (2026-12-26) | ověřeno záznamem |
| Živé služby ML: tep 6 (`druh u8, tep u8, klidový tep u8`, spouští se bajtem 1), kroky 7 (`kroky u32, cíl u32`), Body Battery 20 (u8), dech 21 (u8) | `LiveValueReader` | veřejný popis protokolu, jen fakta | hypotéza |
| Živá služba ML 12: jeden paket = jeden čas mezi údery (`u16`, ms) a čas úderu (`u32`, 1/4096 s, vlastní rozbor záznamu); spustí se sama, nebo stejným bajtem 1 jako tep | `WatchBeatReader` | dokumentace projektu gwerneckp/garmin-ble (jen fakta), název služby i veřejná implementace Gadgetbridge | ověřeno na fenixu 7 2027-01-01 vedle Garmin Connect: za 2:00 dorazilo 119 úderů, rozdíl časů úderů sedí s intervalem na 1 ms, 7 úderů hodinky vynechaly; jiné modely neověřené |
| Živé služby ML: kalorie 8 (`celkem u32, aktivní u32`), patra 9 (`nahoru u16, dolů u16, cíl u16`), minuty intenzity 10 (6 bajtů neznámých, `tento týden u32, cíl u32`) | `LiveValueReader` | názvy z veřejného popisu protokolu, rozložení z vlastního záznamu | ověřeno záznamem a porovnáním s Garmin Connect ve stejnou chvíli (fenix 7, 2026-12-26) |
| Souhrn dne: zpráva FIT 24, pole 2 = `čas u32, druh u8, údaj u8, hodnota`; druh 3: 3 vzdálenost v cm, 4 celkové, 5 aktivní a 6 klidové kalorie, 7 nastoupané metry (float), 11 minuty intenzity tento týden; patro = 3,048 m | `WatchDaySummary` | vlastní rozbor záznamu, ve veřejném profilu FIT není | ověřeno porovnáním s Garmin Connect (fenix 7, 2026-12-26); jiné modely neověřené, proto kontrola součtu kalorií |
| Shrnující záznamy `monitoring` (55) na začátku a na konci souboru, i přesně o půlnoci: pole 29 minuty dne, 2 vzdálenost, 19 aktivní kalorie na druh pohybu; pole 35 nastoupáno od půlnoci v mm; klidové kalorie = `monitoring_info.resting_metabolic_rate` × minuty / 1440 | `MonitoringTotals` | pole 2, 19, 29 a klidový výdej veřejný profil FIT; pole 35 a výpočet klidových kalorií ze záznamu z fenixu 7, shodné se souhrnem dne ze zprávy 24 a s Garmin Connect | ověřeno na fenixu 7 (2026-12-27) |
| Nadmořská výška: zpráva FIT 279, pole 0 = (m + 500) × 5 | `FitHealthImporter` | veřejný seznam nepopsaných zpráv (projekt ThomasKuehne/FIT-test-files, jen fakta) a vlastní záznam | hodnota v záznamu odpovídá, měnící se výška neověřená |
| Zápis souboru: 5005 založení (`velikost u32, 128, druh u8, …, náhodné ID u64`), 5003 ohlášení (`číslo u16, velikost u32, posun u32, CRC u16`), 5004 části s průběžným CRC od semínka z hodinek, potom událost SYNC_COMPLETE | `FileUpload` | dokumentace projektů naddi96/opengarmin a exercisetracks/tracks, veřejná implementace Gadgetbridge (jen fakta) | jinými projekty ověřeno na Forerunneru 255 a fēnixu 6X Pro; na fenixu 7 neověřené |
| Kalendář tréninků: soubor FIT typu 7 (zprávy 137 a 28, den jako poledne UTC) nahradí celý kalendář a váže se jen na tréninky z téže dávky podle výrobce, produktu, sériového čísla a času vytvoření | `WatchFit.schedule`, `WatchWorkouts` | dokumentace projektu exercisetracks/tracks (jen fakta), veřejný profil FIT pro zprávu 28 | jiným projektem ověřeno na fēnixu 6X Pro; na fenixu 7 neověřené |
| Trénink: výrobce 1, produkt 65534, `capabilities` 32, u každého kroku pole 13 = 2 a pole 20 = 0; tep + 100, výkon + 1000, běžecká kadence na jednu nohu | `WatchFit.workout` | veřejný profil FIT; hodnoty polí 13 a 20 a poloviční kadence z popisu exercisetracks/tracks a Gadgetbridge (jen fakta) | zápis ověřen čtením ve FIT SDK, na hodinkách neověřené |
| Trénink s cviky: kategorie a cvik (pole 10 a 11), váha × 100 v kg (12, 13), konec po opakováních (typ délky 29), názvy cviků ve zprávě 264, bazén 25 m (pole 14 a 15); síla 10/20, kardio 10/26, HIIT 62/70, jóga 10/43, pilates 10/44, mobilita 86/0, plavání 5/17 | `WatchFit.workout`, `exercises.txt` | čísla z veřejného profilu FIT (test je porovnává s FIT SDK 21.221.0); které názvy cviků Garmin Connect uloží beze změny, je ověřený seznam projektu python-garminconnect (MIT); české názvy a slova pro hledání jsou vlastní; na hodinkách ani na účtu nevyzkoušeno |
| Trénink hodinky nabídnou jen u aktivity stejného druhu, proto jde cíl (síla, kardio, HIIT) vybrat; v kardiu a HIIT se fenix 7 po sérii neptá na opakování a váhu; Mobilitu mají jen novější modely | `WorkoutKind.watchKinds`, `WatchActivityUi` | příručka Garminu („Only workouts that are compatible with the selected activity appear in the list“), fórum Garminu (vlákna 437058, 442516, 411093, jen fakta) | na hodinkách nevyzkoušeno |
| Zdravotní snímek: soubor aktivity, `session.sport` = 60 (ve veřejném profilu není); průměry tepu, dechu, stresu a SpO2 a HRV v polích `session` 16, 17, 64, 169, 194, 195, 197, 198. Bez čísla sportu se pozná podle délky do 150 s, nulové vzdálenosti a vyplněné HRV | `FitSnapshots` | číslo sportu: veřejná implementace Gadgetbridge a projekt Nimrag-Connect (jen fakta); pole FIT SDK 21.221 | na fenixu 7 vznikla ze snímku aktivita bez sportu dlouhá 1:59 (2026-12-30); číslo sportu a HRV v ní neověřené |
| btsnoop formát, HCI ACL, L2CAP, ATT opkódy | `tools/Capture.kt` | RFC 1761, Bluetooth Core Specification | standard |

## Deník ověření

Doplňovat po každém záznamu z hodinek:

| Datum | Hodinky / FW | Záznam | Co se potvrdilo / změnilo |
|---|---|---|---|
| 2026-12-26 | fenix 7 / neznámý FW | hlášení aplikace 0.2.18 (bez záznamu provozu) | registrace GFDI vedle Garmin Connect vrací stav 3 |
| 2026-12-26 | fenix 7 / neznámý FW | hlášení aplikace, testovací verze 26 (záznam provozu zatím nerozebraný) | telefon Samsung předává notifikace i pulse4; celý soubor monitoringu složen a uložen vedle Garmin Connect |

## Co testy ověřují a co ne

`FakeGarminWatch` čte zprávy telefonu vlastním kódem podle rozložení z tabulky výše a odchylky zapisuje;
`WatchProtocolLayoutTest` navíc porovnává bajty zpráv s ručně vypsanými vzory. Obojí chrání před tím, aby se klient
od těchto rozložení tiše odchýlil. Že skutečné hodinky tato rozložení přijímají, ukáže jen záznam provozu; seznam
kontrol je v `docs/garmin-ble.md`, oddíl „Kontroly na skutečných hodinkách“.
