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
| GATT služba V2 `6a4e2800-667b-11e3-949a-0800200c9a66`, RX/TX páry `2810/2820`, `2811/2821`, `2812/2822` | `GarminGatt`, `GarminBleLink` | obecně známé; ověřitelné GATT průzkumem (nRF Connect) | hypotéza |
| Starší služby V1 `6a4e2401…`, V0 `9b012401…` (jen rozpoznání) | `GarminGatt` | obecně známé | hypotéza |
| ML: první bajt paketu = handle, handle 0 = správa kanálů | `MultiLink` | obecně známé | hypotéza |
| MLR (Multi-Link Reliable): 2bajtová hlavička `1HHH RRRR \| RRSS SSSS`, okno mod 64, ACK a retransmit | `MlrHeader`, `MlrChannel`, `GfdiSession` | obecně známé (Fenix 7, FR 955, Venu 2S) | hypotéza |
| `AUTH_NEGOTIATION` (5101) odpověď `ACK (0x00, 0x00)` po dokončeném BLE bondu | `AuthNegotiation`, `GfdiSession` | obecně známé | hypotéza |
| `PROTOBUF_REQUEST` / `RESPONSE` (5043/5044) + standardní Protobuf binární wire formát | `ProtobufPacket`, `ProtobufWire`, `CaptureDecoder` | Google Protobuf spec (wire), hlavička 10 B = obecně známé | standard / hypotéza |
| Body Battery v Garmin FIT (`stress_level` pole 3, `record` pole 143) | `FitHealthImporter`, `FitInspector` | obecně známé; ověřitelné přes `FitInspector` na reálných FIT souborech | hypotéza |
| USB-C MTP složky `GARMIN/{Activity,Monitor,Sleep,HRVStatus,Metrics,Weight}`, USB VID `0x091E` | `GarminWatchFiles`, `GarminUsbMtpService` | USB-IF VID, Android MTP API, standardní adresářová struktura Garmin | standard |
| Správa kanálů: typ u8, ID klienta u64, služba u16, odpověď + stav, handle, příznak spolehlivosti | `MlMgmt`, `MultiLink` | obecně známé | hypotéza |
| Kódy služeb ML (GFDI = 1, realtime HR = 6, …) | `MlService` | obecně známé | hypotéza |
| DEVICE_INFORMATION: verze protokolu, produkt, unit ID, FW, max. paket, 3 řetězce s délkou | `DeviceInformation` | obecně známé | hypotéza |
| Odpověď hostitele na DEVICE_INFORMATION (ACK + údaje o telefonu) | `HostInformation` | obecně známé; pulse4 se představuje jako „pulse4/Android“, nic nepředstírá | hypotéza |
| CONFIGURATION: délka u8 + bitová maska schopností; pozice bitů hostitele | `Configuration.HOST_CAPABILITY_BITS` | obecně známé; pozice bitů nejisté | hypotéza |
| Systémové události (SYNC_READY 8, SYNC_COMPLETE 0, …) | `SystemEvent` | obecně známé | hypotéza |
| SYNCHRONIZATION: typ u8, délka masky u8, maska | `SynchronizationRequest` | obecně známé | hypotéza |
| CURRENT_TIME_REQUEST a odpověď (ref. ID, čas, posun, přechody letního času) | `CurrentTimeRequest` | obecně známé; pořadí přechodů nejisté | hypotéza |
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
| btsnoop formát, HCI ACL, L2CAP, ATT opkódy | `tools/Capture.kt` | RFC 1761, Bluetooth Core Specification | standard |

## Deník ověření

Doplňovat po každém záznamu z hodinek:

| Datum | Hodinky / FW | Záznam | Co se potvrdilo / změnilo |
|---|---|---|---|
| – | – | – | zatím žádný záznam |
