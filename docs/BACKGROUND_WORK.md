# Práce na pozadí

Stav k verzi 0.2.15 (po revizi návrhu a logiky, nálezy I-04, G-08, G-09, G-V03).
Tento dokument popisuje, co aplikace dělá bez otevřeného okna, čím to spouští a co z toho platí i ve spánku telefonu.
Texty pro formuláře Google Play (deklarace služeb v popředí) jsou v `docs/PLAY_DECLARATIONS.md`.

## 1. Zásady

1. Importy z Garminu, Withings a Health Connect jsou odložitelná práce. Běží jen ve WorkManageru, nikdy ve službě v popředí.
2. Ve výchozím stavu neběží žádná služba v popředí a po startu telefonu se žádná nespustí.
3. Dlouho běžící služby jsou dvě a obě si uživatel zapíná sám: „živé doručování“ a „čtení vedle Garmin Connect“, bez něj „stálé spojení“ s hodinkami. Mají viditelné oznámení a tlačítko, které je vypne. Čtení vedle Garmin Connect jde zkusmo přepnout do tichého režimu bez služby (oddíl 3a); výchozí je služba.
4. Aplikace nežádá o výjimku z optimalizace baterie (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). Zásady Google Play ji tomuto typu aplikace nedovolují. V tichém režimu ji Android dává sám, a to jen po dobu, kdy jsou přidružené hodinky připojené.
5. Texty v aplikaci neslibují víc, než Android dovolí.

## 2. Co čím běží

| Práce | Mechanismus | Kód |
|---|---|---|
| Import Garmin, Withings, Health Connect; udržování relace Withings | WorkManager: periodická úloha po 15 minutách s podmínkou sítě | `ImportWorker`, `Scheduler.schedulePeriodic` |
| Dohnání importů po otevření aplikace | WorkManager: jednorázová spěšná úloha (Android 12+), nejdřív 10 s po startu procesu, nejvýš jednou za 5 minut | `Scheduler.catchUpNow`, `ForegroundCatchUp`, `Pulse4App.onAppForeground` |
| Ruční „Synchronizovat“ | WorkManager: jednorázová běžná úloha | `Scheduler.importNow` |
| Sdílení s kontakty při otevřené aplikaci | smyčka v procesu, krok po 2 minutách a hned po změně dat | `ExchangeLoop` (hostitel `UI`) |
| Sdílení s kontakty při zavřené aplikaci (výchozí) | WorkManager: periodická úloha po 15 minutách a jednorázová úloha po změně dat | `ShareWorker`, `Scheduler.shareNow` |
| Živé doručování (volitelné) | služba v popředí `specialUse`; krok po 10 minutách, příchozí data průběžně přes otevřené spojení | `PulseSyncService`, `ExchangeLoop` (hostitel `LIVE_SERVICE`) |
| Ruční synchronizace hodinek, ranní měření HRV | služba v popředí `connectedDevice` jen po dobu spojení | `BleSessionService`, `BleSessions` |
| Čtení vedle Garmin Connect (volitelné) | služba v popředí `connectedDevice` po dobu zapnutí; procesor nedrží, krátký wakelock (20 s) jen při přenosu dat z hodinek; asi desetisekundové čtení živých hodnot po otevření aplikace, po ohlášení hodinek nebo synchronizaci Garmin Connect a jako pojistka po 2 hodinách, spící telefon kvůli němu nevzbudí | `GarminWatchListener`, `BleSessions.startListening` |
| Stálé spojení s hodinkami bez Garmin Connect (volitelné) | stejná služba `connectedDevice`, nebo tichý režim; procesor drží jen při stahování (nejvýš 10 minut) a 5 s při předání upozornění | `WatchCompanion`, `BleSessions.startListening` |
| Upozornění z telefonu na hodinky (volitelné) | službu připojuje systém, když uživatel přístup povolí; bez stálého spojení nic nedělá | `PhoneNotificationService` |
| Čtení i stálé spojení v tichém režimu (zkušební, výchozí vypnuto) | žádná služba v popředí; proces drží systém, dokud jsou hodinky připojené | `QuietWatchService`, `BleSessions.setQuiet` |
| Předání dat přes Bluetooth mezi telefony | jen při otevřené obrazovce předání, bez služby; na pozadí se nikdy nevysílá ani nehledá | `NearbyHandoff`, `BluetoothNearbyRadio` |
| Periodická synchronizace hodinek | WorkManager: periodická úloha po 2 hodinách, baterie ne slabá; při zapnutém čtení vedle Garmin Connect spojení neotevírá | `GarminBleSyncWorker` |
| Úklid diagnostického balíčku | WorkManager: jednorázová úloha se zpožděním a úklid při každém startu procesu | `DiagnosticsCleanupWorker` |
| Smazání citlivého textu ze schránky (párovací kód, diagnostika Withings) | časovač v procesu po 2 minutách; WorkManager: jednorázová úloha se zpožděním jako záloha, když systém proces mezitím uspí nebo ukončí | `SensitiveClipboardGuard`, `SensitiveClipboardClearWorker` |

Smyčka `ExchangeLoop` dělá jen výměnu s kontakty: naplánuje nové projekce a zavolá `ReticulumTransport.pump`.
Sám transport se nezměnil; změnilo se jen to, kdo pump plánuje.

## 3. Co platí ve spánku telefonu (Doze) a v pohotovostních skupinách

Android ve spánku telefonu zastavuje síť, odkládá úlohy a budíky a časovače korutin stojí.
Úlohy aplikace, kterou uživatel dlouho neotevřel, odkládá i při bdělém telefonu (skupina „vzácné“ až o 24 hodin).

| Kadence | Drží se ve spánku? | Jak, nebo proč ne |
|---|---|---|
| Živé doručování (volitelné) | **Ano**, přibližně po 15 minutách | Nepřesný budík `setAndAllowWhileIdle` (15 min) probudí smyčku, krok drží krátký wakelock (nejvýš 60 s). Proces se službou v popředí má síť i ve spánku. Po probuzení telefonu se zmeškaný krok provede hned. Android může budík ve spánku ještě posunout. |
| Sdílení bez živého doručování | Ne | Úloha WorkManageru proběhne v údržbovém okně. Po otevření aplikace se sdílí hned. |
| Import Garmin, Withings, Health Connect | Ne | Odložitelná práce, služba v popředí pro ni být nesmí. Dožene ji jednorázová úloha po otevření aplikace. |
| Udržování relace Withings (30 min) | Ne | Stačí při dalším běhu úlohy; když relace mezitím vyprší, aplikace se přihlásí znovu sama. |
| Periodická synchronizace hodinek (2 h) | Ne | Hodinky data drží; přenesou se při dalším okně nebo ručně. |
| Úklid diagnostického balíčku (15 min po sdílení) | Nemusí | Balíček se navíc maže při každém startu procesu. |

Rozhodnutí: ve spánku telefonu aplikace drží jedinou kadenci, a to jen když si ji uživatel výslovně zapnul.
Všechno ostatní je „co nejdřív, jak Android dovolí“ a texty v Nastavení to tak říkají:

- karta „Práce na pozadí“ (Nastavení, záložka Reticulum),
- karta „Automatická synchronizace“ u Garminu a Withings,
- řádek stavu Health Connect,
- poznámka o udržování přihlášení k Withings.

## 3a. Tichý režim čtení vedle Garmin Connect (zkušební)

Zapíná se na kartě hodinek, od Androidu 12. Na jednom telefonu Samsung vyzkoušený včetně noci a zavření v seznamu spuštěných aplikací (2026-12-28). Níže popsané chování je ze zdrojového kódu Androidu 16, jiné telefony se mohou lišit.

- Uživatel v systémovém dialogu potvrdí přidružení hodinek (`CompanionPairing.requestBonded`). Spárování s telefonem ani s Garmin Connect se tím nemění.
- Aplikace požádá o hlídání přítomnosti hodinek (`startObservingDevicePresence`). Když se hodinky spojí s telefonem, Android připojí `QuietWatchService`, proces drží nad úrovní běžných aplikací na pozadí a dává mu výjimku z úspory baterie (`REQUEST_COMPANION_RUN_IN_BACKGROUND`). Po odpojení hodinek obojí skončí.
- Čtení samo je stejné jako se službou (`GarminWatchListener`). Když Android proces ukončí a hodinky jsou připojené, službu připojí znovu a čtení se rozběhne.
- Zavření v seznamu spuštěných aplikací má čtení přežít. Android 16 při něm neukončí proces, který drží systémové připojení nebo má spuštěnou službu; `QuietWatchService` má obojí (sama se spustí přes `startService`, bez oznámení). Když ji telefon přesto ukončí, vrátí ji `START_STICKY` a systém ji asi po 10 sekundách připojí znovu. Poslední pojistka je periodická úloha po 15 minutách (`BleSessions.reviveQuiet`).
- Nepřežije vynucené zastavení v nastavení telefonu; pak je potřeba Pulse4 otevřít. Jak se chová „Zavřít vše“ na Samsungu, zatím ověřené není.
- Přístup k oznámením kvůli běhu na pozadí aplikace nežádá. Povolit si ho může jen uživatel, který chce upozornění na hodinkách; systém pak proces drží i díky němu.
- Když přidružení chybí (zamítnuté nebo zrušené v nastavení telefonu), čtení se vrátí ke službě s oznámením.
- Průběh je v diagnostice pod značkou `QuietWatch` (`created`, `watch appeared`, `app closed in recents`, `watch disappeared`, `destroyed`).

## 4. Živé doručování

- Nad volbou karta ukazuje připojené účty Garmin a Withings: nastavený odstup stahování a poslední úspěšné stažení. Klepnutí otevře stránku zdroje. Stahování na volbě nezávisí.
- Karta „Práce na pozadí“ nabízí jednu volbu ze tří (`BackgroundMode`): Úsporně (jen WorkManager), Tiše s hodinkami (oddíl 3a) a Živé doručování. Tiše vypne živé doručování; Živé doručování tiché čtení hodinek nechá běžet; Úsporně vypne obojí. Čtení hodinek se službou a oznámením se tu nemění, karta na něj jen upozorní. Při zapnutí aplikace požádá o oprávnění k oznámením (Android 13+).
- Běží jen ve stavu `RUNNING` podle `LiveDeliveryPolicy`: zapnuto, režim sítě není ruční a existuje aspoň jeden kontakt. Jinak služba neběží a karta říká proč.
- Oznámení je v kanálu „Živé doručování“ (důležitost nízká, tedy viditelné), ukazuje stav spojení a má tlačítko „Vypnout“. To přepínač opravdu vypne.
- Když Android službu ukončí, zkusí ji `ShareWorker` (po 15 minutách, ve spánku později) spustit znovu (`LiveDeliveryRevival`). Android 12+ start z pozadí dovolí jen s výjimkou, například když uživatel aplikaci vypne optimalizaci baterie. Bez ní ukáže aplikace jednou za každé přerušení oznámení s tlačítky „Obnovit“ a „Vypnout“. Otevření aplikace a start telefonu službu obnoví vždy.
- Službu, kterou uživatel zastavil v systému (seznam aktivních aplikací, vynucené ukončení), aplikace na pozadí nevrací ani nenabízí; počká na otevření aplikace nebo start telefonu. Pozná to z `getHistoricalProcessExitReasons` (Android 11+): důvod `USER_REQUESTED` kromě popisů `KILL BACKGROUND` (úklid telefonu) a `REMOVE TASK` (zavření v seznamu spuštěných aplikací).
- Po startu telefonu se služba spustí jen tehdy, když existuje stopa `noBackupFilesDir/live-delivery.on`. Tu aplikace udržuje podle stavu výše. `BootReceiver` ji čte synchronně, bez šifrované databáze.
- Importy služba nespouští.

## 5. Uspání nepoužívané aplikace (G-V03)

Android aplikaci, kterou uživatel několik měsíců neotevře, uspí: odebere oprávnění a zastaví úlohy.
U telefonu, který má pracovat bez dozoru (například telefon dítěte, který jen sdílí data rodiči), by sdílení tiše skončilo.

- Stav čte `PackageManagerCompat.getUnusedAppRestrictionsStatus`.
- Karta „Práce na pozadí“ stav ukazuje vždy a nabízí tlačítko do nastavení aplikace (`IntentCompat.createManageUnusedAppRestrictionsIntent`).
- Při startu se aplikace zeptá jednou, a to jen tam, kde na práci na pozadí záleží: připojený zdroj dat, spárované hodinky nebo aspoň jeden kontakt (`UnusedAppPolicy.shouldPrompt`).

## 6. Přechod ze starší verze

Do verze 0.2.15 běžela u všech uživatelů trvalá služba v popředí typu `remoteMessaging` (nastavení `backgroundServiceEnabled`, výchozí zapnuto, start po zapnutí telefonu).

| Co | Po aktualizaci |
|---|---|
| Trvalá služba | Neběží. Nikdo se do živého doručování nepřevádí automaticky: starý přepínač nebyl informovaným souhlasem se službou s viditelným oznámením. |
| Importy a sdílení | Běží dál ve WorkManageru (periodické úlohy byly naplánované už dřív). |
| Uživatel, který měl službu zapnutou a má aspoň jeden kontakt | Při prvním otevření uvidí jednou vysvětlení změny s tlačítky „Zapnout živé doručování“ a „Nechat vypnuté“. |
| Uživatel bez kontaktů nebo s vypnutou službou | Nic se neptá; pro něj se nic nemění. |
| Starý klíč nastavení `backgroundServiceEnabled` | Jen se čte, nemaže se (kvůli zálohám ze starších verzí). |
| Starý kanál oznámení `pulse4_background_sync_min` | Smaže se při převodu. |
| Oprávnění `FOREGROUND_SERVICE_REMOTE_MESSAGING`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Odebrána z manifestu. Výjimku z optimalizace baterie, kterou uživatel dříve udělil, aplikace nemůže sama vrátit; lze ji zrušit v nastavení systému. |

Nové klíče nastavení: `liveDelivery.enabled`, `liveDelivery.legacyMigrated`, `liveDelivery.legacyNotice`, `perm.unusedApp.asked`.

## 7. Ruční ověření na zařízení

Automatické testy pokrývají pravidla (`BackgroundWorkTest`, `ExchangeLoopTest`, `StartupNoticesTest`, `PermissionPromptsTest`).
Chování systému je potřeba ověřit na telefonu; kroky jsou v `docs/RELEASE_CHECKLIST.md`, oddíl „Práce na pozadí“.
