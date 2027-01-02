# Kontrola před vydáním a vydání bez CI

Krátký seznam pro každé vydání. Automatické testy hlídají pravidla; tento seznam hlídá to, co je vidět jen na telefonu.
Běžná cesta vydání přes GitHub Actions je v [`RELEASE_AND_CONNECTORS.md`](RELEASE_AND_CONNECTORS.md). Oddíl 1 popisuje vydání, když CI není k dispozici (například vyčerpané minuty), aby oprava nikdy nečekala na CI.

## 1. Vydání bez CI (lokálně)

Potřebujete: JDK 17, Android SDK s platformou 36, nahrávací klíč (`.jks`) a jeho hesla, přístup do Play Console.

1. Čistý strom na commitu, který se vydává: `git status` nic neukazuje.
2. Zvolte verzi `MAJOR.MINOR.PATCH`. V `app/build.gradle.kts` nastavte `versionName` a `versionCode = MAJOR * 1_000_000 + MINOR * 1_000 + PATCH`. Kód musí být vyšší než nejvyšší nahraný v Play Console. Změna verze se commituje jen tehdy, když se liší od stavu v repozitáři; CI ji jinak přepisuje samo.
3. Když se změnila verze v repozitáři: projděte `docs/PRIVACY.md` a `docs/PRIVACY.cs.md` proti kódu a upravte verzi v jejich hlavičce (hlídá to `PrivacyDocsConsistencyTest`).
4. Brána jako v CI: `./gradlew test :app:assembleDebug :app:lintDebug detekt`. Bez zelené brány nevydávat.
5. Podepsaný balíček:
   ```
   PULSE4_STORE_FILE=/cesta/pulse4-upload.jks PULSE4_STORE_PASSWORD=... PULSE4_KEY_ALIAS=... PULSE4_KEY_PASSWORD=... ./gradlew :app:bundleRelease
   ```
   Hesla nezapisujte do souborů v repozitáři ani do historie shellu.
6. Ověření: `jarsigner -verify app/build/outputs/bundle/release/app-release.aab` vypíše `jar verified`; existuje `app/build/outputs/mapping/release/mapping.txt`.
7. Play Console → Testování → Interní testování → Vytvořit vydání: nahrajte `.aab`, přiložte `mapping.txt`, poznámky k vydání nejvýše 500 znaků.
8. Nainstalujte sestavení z interního kanálu přes starší verzi (ne čistou instalaci) a projděte oddíl 2.
9. Označte commit tagem `vMAJOR.MINOR.PATCH`. GitHub Release se stejným tagem spouští publikaci v CI; když se vydávalo ručně, release na GitHubu vytvořte až ve chvíli, kdy stejný `versionCode` v Play Console už je (CI ho pak odmítne jako duplicitní a nic nenahraje), nebo ho nevytvářejte vůbec.

## 2. Ruční regresní kontrola

Dva telefony (A a B), ideálně jeden s Androidem 14 nebo novějším. Stačí interní kanál.

### Aktualizace a start

- [ ] Aktualizace přes starší verzi: aplikace se otevře, data jsou na místě, žádná trvalá služba neběží (v oznámeních není nic od Pulse4).
- [ ] Kdo měl zapnuté živé doručování, uvidí po aktualizaci jednou vysvětlení „Změna práce na pozadí“; bez schránky i s tlačítkem „Nastavit schránku“. Podruhé se neukáže a po službě nezůstane oznámení ani kanál.
- [ ] Nabídka aktualizace z Google Play: po odmítnutí se při otočení telefonu ani při návratu do aplikace znovu neukáže; pro stejnou verzi se znovu nabídne nejdřív po několika dnech.

### Zdroje dat

- [ ] Garmin: ruční „Synchronizovat“ stáhne dnešní data. Po odpojení a novém přihlášení funguje.
- [ ] Withings: přihlášení, stažení vážení. Volba „Pamatovat heslo“ je při prvním přihlášení vypnutá.
- [ ] Health Connect: obrazovka s odůvodněním oprávnění obsahuje odkaz na zásady ochrany soukromí a ten se otevře.
- [ ] Po dni bez otevření aplikace se po otevření data do minuty doplní (dohnání importu).
- [ ] Nastavení → O aplikaci → „Zkopírovat zprávu o stavu“: ve schránce je verze, stav synchronizace a ukončení procesu, žádné zdravotní údaje. Když některý zdroj selhává, karta to říká.

### Práce na pozadí

- [ ] Výchozí stav: volba Úsporně, žádné trvalé oznámení, po restartu telefonu se žádná služba nespustí.
- [ ] B sdílí A novou hodnotu při zavřené aplikaci na A: se schránkou dorazí při další úloze nebo po otevření aplikace. Bez schránky karta „Práce na pozadí“ říká, že musí být oba telefony připojené naráz.
- [ ] Karta ukazuje jen připojené účty (Garmin, Withings), u každého skutečný odstup z Nastavení a poslední stažení; po změně odstupu na stránce zdroje se text změní.
- [ ] Přepínání Úsporně / Tiše s hodinkami: bez hodinek je druhá volba nedostupná a karta říká proč.
- [ ] Spánek telefonu (`adb shell dumpsys deviceidle force-idle`): sdílení se provede až po probuzení (`adb shell dumpsys deviceidle unforce`). Texty na kartě tomu odpovídají.
- [ ] Uspání nepoužívané aplikace: karta ukazuje stav a tlačítko vede do nastavení systému. Dotaz při startu se ukáže jen jednou a jen s připojeným zdrojem, hodinkami nebo kontaktem.
- [ ] Ruční synchronizace hodinek a ranní měření HRV: po dobu spojení je vidět oznámení, po skončení zmizí. Měření doběhne i se zamčenou obrazovkou.
- [ ] Aplikace nikde nežádá o výjimku z optimalizace baterie.

### Předání přes Bluetooth (dva spárované telefony, oba bez Wi-Fi a mobilních dat)

- [ ] Kruhy → „Předat přes Bluetooth“ na obou telefonech: systém se jednou zeptá na „Zařízení v okolí“, telefony se do půl minuty najdou a na obou je vidět jméno druhého a počet předaných zpráv. Nová hodnota je na druhém telefonu vidět.
- [ ] Žádný systémový dialog párování Bluetooth se neukáže a v nastavení Bluetooth nepřibude nové zařízení.
- [ ] Oddálení telefonů uprostřed přenosu a návrat: předání se dokončí, nic nechybí ani není dvakrát.
- [ ] Nespárovaný telefon s otevřeným předáním: ukáže se, že nejste spárovaní, a nic se nepředá.
- [ ] Vypnutý Bluetooth, odmítnuté oprávnění: obrazovka řekne proč a nabídne nápravu.
- [ ] Odchod z aplikace předání ukončí (`adb shell dumpsys bluetooth_manager` nemá ohlášení ani hledání od aplikace).
- [ ] Telefon s Androidem 10 nebo 11: najde ho novější telefon; se dvěma staršími funguje „Vybrat telefon ručně“.
- [ ] Telefon dítěte: předá jen to, co schválil rodič.

### Společný cíl kruhu (dva telefony v jednom kruhu)

- [ ] Správce nastaví cíl v detailu kruhu; na druhém telefonu se po synchronizaci objeví stejný cíl. Člen, který není správce, ho nemůže změnit.
- [ ] Nová sdílená aktivita se započítá na obou telefonech. Nesdílená se nezapočítá ani na telefonu, kde vznikla, a je u ní vysvětlení.
- [ ] Ukončený cíl zmizí na obou telefonech a po další synchronizaci se nevrátí.
- [ ] Telefon se starší verzí aplikace cíl neukáže, ostatní sdílení funguje dál; po aktualizaci cíl dorazí.
- [ ] Cíl na kroky: druhý člen dostane žádost o sdílení kroků, před potvrzením je u něj „neposílá kroky“, po potvrzení se jeho kroky přičtou. Bez potvrzení nic neodejde. Součet souhlasí s kroky na Dnes u obou.
- [ ] Cíl na převýšení se počítá i z aktivit od člena se starší verzí aplikace, který aktivity do kruhu posílá.

### Žádost o sdílení v kruhu (dva telefony v jednom kruhu)

- [ ] Správce v kruhu zvolí „O co žádat členy“. Na druhém telefonu přijde oznámení a v kruhu je karta, co na uživatele čeká; dokud ji nepotvrdí, neposílá se nic nového.
- [ ] „Zapnout vše“ a potvrzení: potvrzení jmenuje trasu, přesný čas a délku historie, data pak dorazí na první telefon. „Vypnout vše“ sdílení ukončí.
- [ ] Co člen z žádosti vynechá, na to se kruh znovu neptá.

### Pochvala v kruhu (dva telefony v jednom kruhu)

- [ ] A sdílí do kruhu aktivitu, B u ní klepne na „Pochválit“. Na A přijde jedno oznámení a v detailu aktivity je „Chválí vás: B“. Další člen kruhu pochvalu nevidí.
- [ ] B klepne znovu: pochvala na A zmizí. Třetí klepnutí ji vrátí, ale oznámení podruhé nepřijde.
- [ ] A má starší verzi: B vidí, že pochvala dorazí po aktualizaci, a po aktualizaci A opravdu dorazí.
- [ ] Telefon dítěte: v kruhu schváleném rodičem pochválit jde, u kontaktu mimo schválený kruh se tlačítko neukáže.

### Sdílení, okruhy, děti

- [ ] Spárování A a B, vytvoření sdílení, hodnota dorazí. Odvolání sdílení zastaví další odesílání.
- [ ] Čistá instalace: první obrazovka se ptá na datum narození, pole jsou prázdná, text neříká, co která odpověď znamená. Neplatné datum neprojde.
- [ ] Datum narození dospělého: aplikace se otevře normálně.
- [ ] Datum narození dítěte: aplikace čeká na rodiče. Na čekací obrazovce není žádné „jsem dospělý“; jde jen jednou opravit datum narození, a po přijetí vazby rodičem už ne.
- [ ] Čtečka QR kódů (párování i konfigurace uzlu) je stejná u dospělého i dítěte: o kameru požádá až po klepnutí, při odmítnutí nabídne vložení textu (a po trvalém odmítnutí odkaz do nastavení), světlo jde zapnout, po zavření nebo odchodu z aplikace kamera zhasne. Celou cestu dítěte od instalace po první schválené sdílení projděte na dvou telefonech.
- [ ] Čtečka QR kódů a kamera: s otevřenou čtečkou přejděte do přehledu aplikací, stáhněte lištu oznámení a v rozdělené obrazovce klepněte do druhé aplikace. Pokaždé zmizí zelená tečka kamery a po návratu se obraz obnoví. První odmítnutí oprávnění nabídne vložení textu, druhé (trvalé) odkaz do nastavení; jedno zavření systémového dotazu klepnutím mimo něj nebo tlačítkem zpět se za trvalé odmítnutí nepočítá (nabídne se vložení textu, ne nastavení) a po povolení v nastavení poznámka po návratu zmizí. Na zařízení bez kamery (tablet, emulátor bez kamery) je místo tlačítka věta o vložení textu. Čtečka přečte i kód zobrazený inverzně (tmavý režim jiné aplikace), natočený o 90° a malý kód z větší dálky. Bez připojení k internetu funguje stejně.
- [ ] Otočení obrazovky v dialozích: v „Spárovat kontakt“ naskenujte kód, zaškrtněte otisk a otočte telefon; kontakt, zaškrtnutí i zpráva zůstanou a jde uložit. Totéž s otevřenou čtečkou (zůstane otevřená), s rozepsaným názvem a vybranými členy v „Nový kruh“ a s vybraným kontaktem v „Přidat dítě / člena rodiny“. Otočení těsně po klepnutí na „Vytvořit a otevřít“ založí jeden kruh a otevře ho. Totéž se zapnutou volbou „Neuchovávat aktivity“ (Pro vývojáře): hned po klepnutí přejděte na plochu a vraťte se; kruh je jeden.
- [ ] Rodič schválí okruh a sdílení; odvolání schválení sdílení zastaví.
- [ ] Párování jen z jedné strany (dva telefony, přes bránu i jen na Wi-Fi): A naskenuje B, B ne. B uvidí na kartě „Čekající žádosti“ žádost o spárování s otiskem klíče (na Wi-Fi až po kroku 2 průvodce, kdy B naskenuje A); kontakt se nikdy nepřidá sám. Po porovnání otisku a přijetí, nebo po naskenování kódu A, dorazí hned i to, co A pro B poslal dřív (žádost dítěte o rodinné propojení).
- [ ] Žádost o spárování a pozvánka v kódu (tři telefony A, B, C): A naskenuje právě zobrazený kód B; B dostane oznámení a žádost bez varování. B žádost odmítne: QR kód B se překreslí (je jiný než předtím) a další pozdravy od A se u B neukážou. C naskenuje starý kód B (fotku pořízenou před odmítnutím): žádost C je u B v seznamu bez oznámení a s žlutým upozorněním, že nepřišla z aktuálního kódu; přijmout jde až po porovnání otisku. Po odebrání kontaktu se jeho dřívější žádost znovu neobjeví, ani když jeho telefon posílá dál.
- [ ] Odebraný kontakt a skrytá stopa (dva telefony A, B, spárované, B sdílí data s A): A odebere kontakt B. QR kód A se překreslí (je jiný než před odebráním). B o odebrání neví a sdílí dál: na kartě „Čekající žádosti“ u A se neobjeví „Ozval se nespárovaný telefon“ ani po dalším sdílení z B další den. B naskenuje starou fotku kódu A: žádost je u A v seznamu bez oznámení a se žlutým upozorněním; po naskenování nového kódu A přijde s oznámením. U stopy od telefonu, který A nikdy neznal, klepněte na „Skrýt“: stopa zmizí s větou, že se další zprávy z toho telefonu už neukážou, a nevrátí se, ani když ten telefon posílá dál.
- [ ] Jiný server jen pro jeden kontakt (tři telefony A, B, C na serveru 1): A nabídne B server 2, B zvolí „Použít jen s“. Po několika sdíleních ukazují A i B u sebe navzájem server 2, C zůstává na serveru 1 a data chodí všem. Totéž s B, který má mezitím vypnutý telefon.
- [ ] Výběr serveru bez vlastní schránky nabídne nalezené schránky; bez schránky jde pokračovat až po zaškrtnutí. Spotřebu baterie se dvěma servery porovnejte s jedním.
- [ ] Nový párovací kód (`PULSE4:…`) přečtou jen telefony s touto a novější verzí; starší kód hlásí, že je ze starší verze.
- [ ] Dlouhé jméno v párovacím kódu: v Nastavení zadejte jméno delší než 40 znaků (třeba „Bartoloměj Schwarzenberg-Hohenzollernský mladší“). Kód jde naskenovat a kontakt se uloží se jménem zkráceným na 40 znaků.
- [ ] Odebrání kontaktu během příjmu: na B spusťte synchronizaci směrem k A a na A v tu chvíli kontakt B odeberte. Po odebrání u A nezůstane nic od B (sdílená data, sdílení, rodinná vazba, žádosti), kontakt se v seznamu znovu neobjeví a zprávy B, které dorazí potom, se zahodí. Dvojí rychlé klepnutí na „Odebrat“ (B předtím dostal sdílená data, A je bez připojení): ve Frontě odesílání u A zůstane žádost o odebrání dat a po obnovení spojení se u B data smažou.
- [ ] Oznámení o žádostech (Android 13+): s prvním kontaktem (u dítěte už na čekací obrazovce) aplikace jednou požádá o oprávnění k oznámením. Žádost o spárování, rodinné propojení, souhlas dítěte, pozvánka do kruhu, nový člen kruhu a nabídka správy kruhu vytvoří každá jedno oznámení, i při zavřené aplikaci, a po restartu telefonu se neopakují. Klepnutí otevře kartu „Čekající žádosti“ (pozvánku do kruhu obrazovku Kruhy), po vyřízení oznámení zmizí, po otočení obrazovky aplikace znovu nenaviguje. Na zamčené obrazovce se skrytým citlivým obsahem není vidět jméno. Banner nahoře počítá všechny čekající žádosti. Každá skupina (Rodina a souhlasy, Žádosti o spárování, Kruhy a plány) jde v nastavení Androidu vypnout zvlášť.
- [ ] Oznámení o žádostech, cíl a záplava: klepnutí na oznámení otevře správnou kartu, když aplikace běží na pozadí, když byla odsunutá z přehledu aplikací i po restartu telefonu. Několik žádostí, které dorazí najednou (telefon byl delší dobu vypnutý), zazní jednou. Žádost o spárování od telefonu, který nepoužil váš aktuální kód, oznámení nevytvoří. Z počítače: `adb shell am start -n app.pulse4/app.pulse4.android.ui.MainActivity --es navigate_to requests` aplikaci jen otevře (na Čekající žádosti nepřejde) a `adb shell am start -n app.pulse4/app.pulse4.android.ui.RequestNotificationEntry --es navigate_to requests` skončí chybou oprávnění.
- [ ] Dvojí klepnutí a mezery v průchodech: rychlé dvojí klepnutí na „Vytvořit a otevřít“ založí jeden kruh (dítěti jednu žádost rodiči). Rodič, který dvakrát nebo později znovu pošle žádost o rodinné propojení, má u dítěte jednu žádost („Odeslat znovu“, věkový profil zamčený); když už dítě požádalo samo nebo vazba platí, odeslání nejde. Opakované „Odeslat znovu“ bez připojení nepřidává do Fronty odesílání další zprávy (zůstane jedna žádost) a po obnovení spojení dítěti dorazí jednou. Hodinky přes USB-C a Bluetooth (ta s experimentálními nástroji nebo se spárovanými hodinkami) jsou pod Zdroje dat → Garmin, ne pod „Withings & Váha“. „Odhlásit“ u Garmin Connect se ptá. Výzva „Připojit zdroj“ na Dnes zmizí i po synchronizaci hodinek přes Bluetooth, obnově zálohy, importu souboru nebo ručním zápisu.
- [ ] Průvodce aplikací: po nové instalaci a zadání věku se ukáže šest kroků. „Přeskočit“ ho zavře a otevře Dnes, po novém spuštění se už neukáže. Zdroj vybraný v posledním kroku otevře svou stránku v Nastavení. Systémové zpět se vrací o krok. Znovu jde otevřít v Nastavení → Průvodce aplikací a vysvětlení kruhů přes „Jak fungují kruhy?“ na stránce Kruhy, cesta dat (server a schránka) přes „Jak data cestují?“ v Nastavení → Připojení. Po aktualizaci starší verze se sám neukáže.

### Mapy a diagnostika

- [ ] První otevření aktivity s trasou (dospělý): pod trasou je mapa OpenStreetMap a pod ní krátké vysvětlení. „Vypnout mapu“ nic nestahuje a platí pro všechny trasy. Kdo měl dřív zvoleno „Bez mapy“, tomu zůstane. V režimu letadlo je trasa vidět a mapa řekne, že chybí internet.
- [ ] S online zdrojem je autorská doložka vidět přímo v mapě, u detailu aktivity i u porovnání tras, a odkaz na ni se otevře.
- [ ] Telefon dítěte: mapa se nenabízí, trasy jsou bez podkladu.
- [ ] Vlastní zdroj: adresa bez `https` se odmítne; s platnou adresou se mapa načte.
- [ ] Diagnostika: před sdílením i uložením se ukáže souhlas s výčtem obsahu; bez zaškrtnutí nejde pokračovat. Surové soubory FIT nejsou zaškrtnuté. V balíčku je `info/souhlas.txt`.
- [ ] Nastavení → O aplikaci: je tam upozornění, že aplikace není zdravotnický prostředek, a odkaz na zásady ochrany soukromí se otevře.

### Záloha

- [ ] Export zálohy s heslem (nejméně 12 znaků) a obnova na druhém telefonu: měření, aktivity a plány jsou zpět.

## 3. Dokumenty a formuláře

- [ ] `docs/PRIVACY.md` a `docs/PRIVACY.cs.md` popisují vydávanou verzi; generované tabulky jsou aktuální (`PULSE4_UPDATE_DOCS=1 ./gradlew :ui-logic:test --tests "*PrivacyDocsConsistencyTest*"` nic nezmění).
- [ ] Odpovědi v Play Console (Bezpečnost údajů, služby v popředí, zdravotní aplikace, cílová skupina) odpovídají [`PLAY_DECLARATIONS.md`](PLAY_DECLARATIONS.md). Při změně toků dat se mění obojí.
- [ ] Popis v obchodě obsahuje větu, že aplikace není zdravotnický prostředek.
- [ ] Kdo přijímá diagnostické balíčky, smazal ty starší než 30 dnů.

## 4. Pokrytí testy

`./gradlew koverHtmlReportCi` skládá pokrytí všech JVM modulů a modulu `:app` (`build/reports/kover/htmlCi`). Varianta `Ci` měří aplikaci jen v debug sestavení; úloha bez přípony ji překládá čtyřikrát (i pro release a měření výkonu) a potřebuje proto násobně víc paměti a času. Samotná aplikace: `./gradlew :app:koverHtmlReportDebug`. Číslo není brána vydání; slouží k tomu, aby bylo vidět, které části orchestrace (služby, práce na pozadí, záloha, diagnostika) testy vůbec nespouštějí.
