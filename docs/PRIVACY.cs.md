# Zásady ochrany osobních údajů – Pulse4

*English version: [PRIVACY.md](PRIVACY.md)*

*Stav: platné znění. Poslední aktualizace: 2. ledna 2027. Popisuje aplikaci ve verzi 0.2.30.*

Pulse4 je Android aplikace s důrazem na soukromí, která na jednom místě sbírá vaše sportovní a zdravotní údaje z Garminu, Withings a Health Connect. **Nemá vlastní server, uživatelské účty, reklamy ani vlastní analytiku.** Tyto zásady vysvětlují prostým jazykem, co aplikace s vašimi údaji dělá, a neslibují víc, než kolik skutečně dělá kód.

**Pulse4 je aplikace pro kondici a životní styl. Není to zdravotnický prostředek a neslouží k diagnostice, léčbě ani prevenci žádného onemocnění.** Hodnoty jako výsledky EKG pocházejí z vašich vlastních zařízení a zobrazují se jen pro vaši informaci. Máte-li obavy o své zdraví, obraťte se na lékaře.

## 1. Stručně

- Vaše zdravotní a sportovní údaje jsou uložené **jen ve vašem telefonu**, v šifrované databázi. Vývojář je nevidí a nemá z nich žádnou kopii. Jedinou výjimkou je diagnostický balíček, který se rozhodnete poslat sami (oddíl 5.8).
- Aplikace komunikuje přímo z telefonu s **Garminem** a **Withings** (s vaším vlastním účtem), aby stáhla vaše data. Když dospělý otevře aktivitu s trasou, stáhne se mapa pod ní ze serverů **mapových dlaždic** (ve výchozím stavu OpenStreetMap); mapu můžete vypnout. V telefonu nastaveném pro dítě se ve výchozím stavu žádná mapa nenačítá. Tyto třetí strany vidí technické údaje popsané v oddílu 5.
- Sdílení s rodinou nebo přáteli („okruhy“) je **dobrovolné, ve výchozím stavu vypnuté a probíhá přímo mezi telefony (P2P)**. Zprávy jsou šifrované end-to-end. Cokoli dostanou jen ty kontakty a jen ta datová pole, která vyberete.
- Aplikace **neobsahuje žádné vlastní reklamní, analytické, crash-reportovací ani sledovací komponenty** a data nikdy neprodává. Jedna komponenta Googlu (kontrola aktualizací přes Google Play) posílá Googlu technické údaje (oddíl 5.6). QR kódy čte aplikace sama, jen v telefonu.
- U dětí vyžaduje sdílení i vstup do okruhů **schválení z telefonu rodiče** (oddíl 8).
- Co už bylo doručeno do cizího telefonu, **nelze s jistotou vzít zpět** (oddíl 7).

## 2. Kdo aplikaci poskytuje a jak nás kontaktovat

Poskytovatel: **LivingLegend**, vývojář aplikace Pulse4

Kontakt pro dotazy k ochraně soukromí: **pepe.kocourek@gmail.com**

Protože Pulse4 nemá žádný backend, poskytovatel vaše zdravotní údaje nepřijímá, neukládá ani nezpracovává a nemůže je za vás vyhledat, upravit ani smazat. Jedinou výjimkou je **diagnostický balíček**, který se rozhodnete sami vytvořit a poskytovateli poslat; u něj je poskytovatel správcem údajů (oddíl 5.8). Dotazy k fungování aplikace nebo k těmto zásadám můžete poslat na výše uvedený kontakt.

## 3. Jaké údaje aplikace zpracovává

Vše níže uvedené se zpracovává ve vašem telefonu. Nic z této tabulky se neposílá poskytovateli, pokud to sami nevložíte do diagnostického balíčku (oddíl 5.8).

| Údaje | Odkud pocházejí | Lze je sdílet s členy okruhu? |
|---|---|---|
| Složení těla: váha, tělesný tuk, beztuková hmota, svaly, kosti, voda v těle, viscerální tuk, cévní věk, rychlost pulzové vlny, bazální metabolismus, metabolický věk | Withings, Health Connect (z něj jen váha a tuk), ruční zadání, import CSV | Jen váha a tělesný tuk |
| EKG a odvozené hodnoty (tep, QTc, QRS, klasifikace fibrilace síní) | Withings | Ne |
| Tep, klidový tep, variabilita tepu (HRV), dech, SpO2 | Garmin, Withings, Health Connect (bez dechu a SpO2) | **Klidový tep: ano** (posílá ho pole „Tep: klidový tep“), řada tepu: ano, HRV: ano. Dech a SpO2: ne |
| Zdravotní snímky (dvouminutová měření spuštěná na hodinkách: tep, HRV, dech, stres, SpO2) | Garmin | Ne |
| Ranní test HRV (RMSSD, průměrný tep, počet úderů, název zařízení) | Váš Bluetooth hrudní pás nebo hodinky v režimu vysílání tepu | Ne |
| Dechové cvičení (tempo, o kolik se tep s dechem měnil, RMSSD a průměrný tep před cvičením a při něm, název zařízení) | Stejný Bluetooth hrudní pás nebo hodinky | Ne |
| Test poklesu tepu po zátěži (pokles za jednu a dvě minuty, tep během těchto dvou minut, název zařízení) | Váš Bluetooth hrudní pás nebo hodinky; poklesy se dopočítávají i z vašich uložených aktivit | Ne |
| Spánek (délka, fáze, skóre, zdřímnutí) | Garmin, Withings, Health Connect (bez skóre) | Délka a skóre: ano. **Fáze spánku a zdřímnutí se v této verzi neposílají**, přestože obrazovka sdílení pole „Spánek: fáze“ nabízí |
| Teplota kůže | Hodinky Withings přes Bluetooth | Ne |
| Body Battery, stres, kroky, vzdálenost, kalorie, vystoupaná patra a metry, nadmořská výška, minuty intenzity | Garmin; kroky také Withings a Health Connect | Body Battery a kroky: ano. Ostatní: ne |
| Aktivity: sport, čas, vzdálenost, okruhy, grafy a **GPS trasy** | Garmin (včetně původních souborů FIT), import FIT, Withings; Health Connect (bez trasy, okruhů a grafů) | Ano, v několika úrovních detailu, volitelně se zónou soukromí, která skryje okolí místa, např. domova |
| Tréninkové plány a tréninky | Vytvořeny v aplikaci | Ano, s právem zobrazit, kopírovat, navrhovat změny nebo upravovat |
| Rodinné profily Withings (jména, data narození) a váš e-mail u Withings | Váš účet Withings | Ne (viz níže funkce váhy od rodiče k dítěti) |
| Vaše zobrazované jméno, vaše kontakty (jméno, veřejný klíč, adresa) a členství v okruzích | Zadáváte vy, výměna přes QR kód | Zobrazované jméno se sdílí s kontakty, se kterými se spárujete |
| Nastavení sdílení, rodinné vazby, schválení rodiče (oddíl 8) | Vznikají v aplikaci | Podle potřeby se předávají druhé straně |
| Přihlašovací údaje a relace Garmin a Withings | Zadáváte vy | Nikdy |
| Datum narození zadané při prvním spuštění (oddíl 8) | Zadáváte vy | Nikdy. Zůstává v tomto telefonu a není součástí zálohy |
| Nemoc, kterou si označíte na kartě tréninku (jen první den a den, kdy už vám bylo dobře; aplikace podle ní doporučuje pauzu a postupný návrat) | Zadáváte vy | Nikdy. Zůstává v tomto telefonu a je součástí šifrované zálohy |
| Váš maximální tep, pokud ho zadáte v Nastavení (aplikace podle něj odhaduje tepové zóny u aktivit, ke kterým hodinky zóny nedodaly; bez něj odhadne maximum z vašeho věku) | Zadáváte vy | Nikdy. Zůstává v tomto telefonu a je součástí šifrované zálohy |

Úplný seznam polí, která může sdílení obsahovat, se generuje z kódu aplikace:

<!-- BEGIN GENERATED: share-fields -->
| Pole na obrazovce sdílení | Posílá se v této verzi? |
|---|---|
| Spánek: délka | ano |
| Spánek: skóre | ano |
| Spánek: fáze | **ne** (pole zatím nic neposílá) |
| Body Battery: denní maximum | ano |
| Body Battery: min/max | ano |
| Body Battery: průběh | ano |
| Tep: klidový tep | ano |
| Tep: detailní řada | ano |
| HRV: denní souhrn | ano |
| HRV: detailní řada | ano |
| Aktivita: souhrn | ano, podle zvolené úrovně detailu aktivit |
| Aktivita: grafy | ano, podle zvolené úrovně detailu aktivit |
| Aktivita: trasa | ano, podle zvolené úrovně detailu aktivit |
| Aktivita: trasa (dříve „úplný záznam“) | ano, podle zvolené úrovně detailu aktivit |
| Aktivita: přesný čas | ano, podle zvolené úrovně detailu aktivit |
| Váha (výchozí vypnuto) | ano |
| Tělesný tuk (výchozí vypnuto) | ano |
| Kroky: počet za den | ano |
<!-- END GENERATED: share-fields -->

Aplikace **nežádá** o oprávnění k poloze a polohu telefonu nečte. GPS trasy pocházejí z vašich aktivit v Garminu. Oprávnění k poloze, která by mapová knihovna jinak přidala, jsou v manifestu aplikace výslovně odstraněna.

## 4. Kde jsou data uložena a jak jsou chráněna

- **Databáze.** Zdravotní údaje, nastavení, kontakty a záznamy o sdílení jsou v lokální databázi šifrované pomocí SQLCipher (AES-256). Klíč databáze tvoří 32 náhodných bajtů vygenerovaných ve vašem telefonu a zapečetěných klíčem v **Android Keystore** (podporuje-li to telefon, je podložený hardwarem). Dokud aplikace běží, je otevřený klíč databáze v paměti aplikace.
- **Tajemství.** Tokeny nebo API klíč Garmin, relace Withings (cookies, e-mail, seznam rodinných profilů), klíč přidaných hodinek Withings, volitelně zapamatované heslo Withings a soukromý klíč identity Reticulum jsou v odděleném úložišti, které je rovněž zapečetěno klíčem z Android Keystore. Nikdy se nezapisují do databáze ani do logů. Do záložního souboru se dostane jen soukromý klíč identity, a to jen když do zálohy sami zahrnete identitu (oddíl 9).
- **Původní soubory aktivit.** Stažené soubory FIT z Garminu jsou v telefonu uložené jako jednotlivě šifrované soubory (zapečetěné klíčem z Keystore).
- **Mimo zálohy Androidu.** Aplikace nastavuje `allowBackup=false`, vypíná zálohování obsahu a ze zálohy do cloudu i z přenosu mezi zařízeními vylučuje všechny soubory, databáze a předvolby. Android tedy vaše data nekopíruje na Disk Google ani je nepřenáší do nového telefonu. Přechod na nový telefon vyžaduje vlastní šifrovanou zálohu aplikace (oddíl 9).
- **Widget na ploše.** Jen když si ho přidáte. Ukazuje shrnutí noci a dne a návrh dnešního tréninku; text předává aplikaci plochy ve vašem telefonu, která ho vykreslí. Dokud nezvolíte jinak, jsou v něm i čísla, důvody pauzy a označená nemoc, takže je uvidí každý, kdo se dívá na vaši plochu; v Nastavení → Jednotky, grafy a mapy jde zvolit podobu jen slovy, bez čísel, důvodů a zmínky o nemoci, nebo jen návrh tréninku. Na verzích Androidu, které to umějí, widget žádá, aby se nenabízel na zamčenou obrazovku.
- **Síť.** Aplikace nepovoluje nešifrovaný (HTTP) provoz po internetu.

Šifrování chrání data ztraceného nebo vypnutého telefonu. Nechrání před někým, kdo telefon odemkne, před škodlivým softwarem běžícím pod vaším uživatelem ani před telefonem s root přístupem nebo jinak napadeným.

## 5. Co opouští váš telefon a komu se to posílá

### 5.1 Garmin

Pokud připojíte Garmin, aplikace kontaktuje servery Garminu přímo z telefonu s vašimi vlastními přihlašovacími údaji a stahuje vaše data (spánek, tep, HRV, Body Battery, stres, kroky, zdravotní snímky, aktivity a původní soubory FIT). Existují dva způsoby připojení:

- **Osobní API klíč Garmin** (`personal.connectapi.garmin.com`): zadáte klíč, který vám vydal Garmin.
- **Přihlášení do Garmin Connect** (`sso.garmin.com`, `diauth.garmin.com`, `connectapi.garmin.com`): přihlásíte se e-mailem a heslem ke Garminu (a jednorázovým kódem, máte-li vícefázové ověření). Aplikace je použije jen k získání tokenů, heslo neukládá a tokeny drží v úložišti zapečetěném klíčem z Keystore. Stejný způsob se používá, když se rozhodnete odeslat tréninkový workout z Pulse4 do svého účtu Garmin, čímž se ve vašem účtu Garmin Connect vytvoří nebo upraví workout. Stejně se posílají i vaše úpravy aktivity stažené z Garminu (název, typ, poznámka, náročnost, pocit a ořez začátku nebo konce): když je v Pulse4 uložíte, změní se tatáž aktivita ve vašem účtu Garmin. Když v nastavení Withings zapnete posílání vážení do Garminu (ve výchozím stavu je vypnuté), aplikace zapisuje do vašeho účtu Garmin vaše vážení z Withings: čas, váhu, tělesný tuk, vodu, svaly a kosti, při zapnutí i za posledních 30 dní. Před zápisem si z účtu přečte, která vážení v něm už jsou. Vypnutím se posílání zastaví; už zapsaná vážení smažete v Garmin Connect. Když v nastavení Garminu zapnete posílání dat z hodinek do účtu Garmin (ve výchozím stavu je vypnuté), aplikace nahrává do vašeho účtu Garmin původní soubory FIT, které stáhla z vašich hodinek Garmin, i ty uložené v telefonu za posledních 30 dní: aktivity s trasou GPS, denní kroky a tep, stres, spánek, HRV a výkonnostní metriky, spolu se sériovým číslem hodinek. Vypnutím se posílání zastaví; už odeslaná data smažete v Garmin Connect.

Garmin dostává požadavky, které aplikace posílá, vaši IP adresu a běžné technické údaje požadavku. Co s nimi Garmin dělá, upravují jeho vlastní zásady. Připojení ke Garminu využívá rozhraní, která Garmin pro aplikace třetích stran plně nedokumentuje. Pulse4 není s Garminem spojen ani jím schválen.

Pokud spárujete hodinky přímo (experimentální funkce „Garmin přímo z hodinek“), aplikace čte FIT soubory **přímo z hodinek přes Bluetooth**. Nic se při tom neposílá na internet ani do Garminu, pokud nezapnete posílání dat z hodinek do účtu Garmin (viz výše). Stažené FIT soubory se ukládají šifrovaně v telefonu. Když se rozhodnete poslat trénink do hodinek, aplikace ho do nich zapíše přes Bluetooth spolu s dalšími tréninky na nejbližší dny (z kalendáře Garminu, máte-li připojený účet, a s těmi, které jste z Pulse4 poslali dřív); máte-li připojený účet Garmin, uloží se trénink i do jeho kalendáře (viz výše). Volitelný záznam provozu pro diagnostiku zůstává v telefonu, dokud ho sami výslovně neuložíte a nepošlete.

Když hodinky používáte bez Garmin Connect, můžete si zapnout **předávání upozornění z telefonu na hodinky**. Je ve výchozím stavu vypnuté. Přístup k upozorněním povolujete sami v nastavení telefonu a vybíráte aplikace, kterých se to týká. Text upozornění je jen v paměti telefonu, jde přes šifrované Bluetooth do hodinek a aplikace ho neukládá, nezapisuje do diagnostiky ani neposílá na internet.

Můžete si také zapnout **Nerušit na hodinkách podle telefonu**. Je ve výchozím stavu vypnuté. Aplikace pak od Androidu zjišťuje jen to, jestli telefon právě omezuje upozornění, ne který režim je zapnutý, a přes šifrované Bluetooth přepne Nerušit na hodinkách. Na internet se nic neposílá.

**Hledání ztracených hodinek.** Dokud je otevřená obrazovka „Najít hodinky“, aplikace měří sílu signálu Bluetooth hodinek a ukazuje, jak se za poslední minutu měnila. Platí to pro všechny hodinky, které jste si přidali, včetně Withings, Polar, Suunto a Coros; hodinky Coros pozná jen podle názvu. Nic se neukládá ani neposílá a aplikace nezjišťuje vaši polohu.

### 5.2 Withings

Pokud připojíte Withings, aplikace kontaktuje servery Withings přímo (`account.withings.com`, `scalews.withings.com`, `app.withings.com`) a stahuje měření včetně složení těla, tepu a EKG a seznam profilů na vašem účtu.

- Přihlašujete se e-mailovým kódem nebo e-mailem a heslem. Výsledné relační cookies a váš e-mail aplikace drží v úložišti zapečetěném klíčem z Keystore.
- Volba „Pamatovat heslo pro automatické obnovení“ je **ve výchozím stavu vypnutá**. Když ji v přihlašovacím dialogu zapnete, heslo se rovněž drží v úložišti zapečetěném klíčem z Keystore jen v telefonu a slouží výhradně k obnovení relace, když vyprší. Děje se to i na pozadí, bez otevřené aplikace, nejvýše přibližně jednou za 6 hodin. Heslo se smaže při odpojení, při vypnutí této volby nebo když ho Withings odmítne.
- Účet Withings může obsahovat rodinné profily. U dětského profilu může rodič připojit druhou relaci a, pokud to zapne, aplikace přepošle váhu dítěte do jeho vlastní aplikace Pulse4 šifrovaným P2P kanálem (oddíl 6).

**Čtení hodinek přes Bluetooth (experimentální, ve výchozím stavu vypnuté).** Když si v aplikaci přidáte své hodinky Withings, aplikace nejdřív stáhne jejich klíč z vašeho účtu Withings (nebo ho opíšete) a potom čte kroky, spánek, tep, SpO2, HRV, dech a teplotu kůže **přímo z hodinek**, asi každých 15 minut, při otevření aplikace a na vaše vyžádání. Takto načtená data aplikace neposílá na internet ani do Withings a z hodinek nic nemaže. Když si zapnete „Nerušit podle telefonu“, aplikace na hodinkách podle režimu telefonu vypíná a zase zapíná zobrazování upozornění z telefonu; nic jiného v nich nemění. Můžete si také zapnout **upozornění z telefonu na hodinkách Withings** (ve výchozím stavu vypnuté); platí pro ně totéž co u hodinek Garmin v části 5.1: přístup povolujete a aplikace vybíráte sami, text je jen v paměti telefonu a jde přes šifrované Bluetooth do spárovaných hodinek. Telefon s nimi pak zůstane spojený, dokud volbu nevypnete. Když hodinky hledáte, aplikace měří sílu jejich signálu Bluetooth a může je nechat zavibrovat; naměřené hodnoty se neukládají. Klíč je v úložišti zapečetěném klíčem z Keystore a nikdy není součástí zálohy ani diagnostiky. Surové záznamy posledních dnů jsou v telefonu uložené šifrovaně. Aby aplikace hodinky našla, krátce hledá zařízení Withings v okolí; ostatní nalezená zařízení se neukládají. Hodinky můžete kdykoli odebrat, tím se klíč i surové záznamy smažou.

Withings dostává vaše požadavky, IP adresu a běžné technické údaje požadavku. Co s nimi Withings dělá, upravují jeho vlastní zásady. Připojení přes přihlášení e-mailem napodobuje webové přihlášení Withings a není oficiálně podporovanou integrací. Pulse4 není s Withings spojen ani jím schválen.

### 5.2a Coros

Pokud připojíte účet Coros, otevře se v prohlížeči přihlašovací stránka Corosu. Heslo zadáváte tam, **Pulse4 ho nevidí**. Aplikace potom přímo z telefonu (servery `*.coros.com`) stahuje kroky, kalorie, spánek, tep, HRV, stres, SpO2, dech a aktivity včetně původních souborů FIT s trasou, nejvýš asi jednou za hodinu na pozadí, při otevření aplikace a na vaše vyžádání.

- Přístupové klíče jsou v úložišti zapečetěném klíčem z Keystore, nikdy nejdou do logů ani do zálohy. Když účet odpojíte, aplikace je smaže a požádá Coros, aby je zneplatnil. Už stažená data v aplikaci zůstanou.
- Coros nenabízí přístup jen ke čtení. Aplikace do účtu zapisuje jediné: trénink, který sami pošlete do kalendáře Coros.

Coros dostává vaše požadavky, IP adresu a běžné technické údaje požadavku. Co s nimi dělá, upravují jeho vlastní zásady. Použité připojení je oficiální rozhraní Corosu pro jiné aplikace; Pulse4 přesto není s Corosem spojen ani jím schválen.

### 5.3 Health Connect

Aplikace čte z Android Health Connect jen to, co povolíte; každý údaj má vlastní oprávnění: **váhu, tělesný tuk, spánek, tep, klidový tep, variabilitu tepu, kroky a aktivity**, u aktivit také jejich **vzdálenost a kalorie**. Pokud udělíte samostatné oprávnění ke čtení na pozadí, čte je i na pozadí. O trasy aktivit nežádá a do Health Connect nic nezapisuje. Data z doby před povolením lze načíst asi 30 dní zpět.

Připojíte-li také Garmin nebo Withings, mají jejich údaje přednost a totéž z Health Connect se nezapočítá. Data z Health Connect jsou uložená v šifrované databázi v telefonu a nakládá se s nimi podle oddílu 4. Telefon opustí jen tehdy, když příslušné pole sdílíte s kontaktem (oddíl 6).

### 5.3a Bluetooth snímače tepu

Pro volitelný ranní test HRV, dechové cvičení a test poklesu tepu po zátěži se aplikace připojuje přímo k hrudnímu pásu nebo hodinkám přes standardní Bluetooth Heart Rate profil. Na Androidu 12 a novějším aplikace zařízení hledá sama, jen dokud je otevřený seznam zařízení, s oprávněním „Zařízení v okolí“ označeným jako nepoužívané k poloze; seznam ukáže i zařízení už připojená nebo spárovaná s telefonem. Na Androidu 11 a starším se zařízení vybírá v systémovém dialogu Androidu pro doprovodná zařízení, takže ani tam není potřeba oprávnění k poloze. Pokud vyberete hodinky Garmin spárované s telefonem, aplikace čte intervaly mezi údery přímo z hodinek jejich vlastním Bluetooth kanálem a standardní profil použije, jen když to nejde. Nalezená zařízení se neukládají, aplikace si pamatuje jen to, které vyberete. Intervaly mezi údery se zpracují jen v paměti telefonu; místně se uloží pouze výsledek (RMSSD, průměrný tep, počet úderů, délka a název zařízení; u dechového cvičení i tempo dechu a odezva srdce na něj). Test poklesu tepu uloží také jen místně poklesy, tep na konci zátěže a jeho průběh za dvě minuty a název zařízení. Nic se neposílá výrobci zařízení ani nikomu dalšímu.

### 5.3b Předání dat mezi telefony přes Bluetooth

Když vy a váš kontakt otevřete „Předat přes Bluetooth“, telefony se najdou a předají si data přímo, bez internetu a bez Wi-Fi.

- **Co se předává.** Jen to, co s daným kontaktem už sdílíte (oddíl 6), se stejným koncovým šifrováním jako u ostatních cest. V telefonu nastaveném pro dítě platí stejná schválení rodiče.
- **Co vidí ostatní v okolí.** Po dobu otevřené obrazovky telefon vysílá, že nabízí předání v Pulse4, a náhodné číslo, které se při každém předání mění. Jméno, trvalou adresu ani zdravotní údaje nevysílá. Telefon, se kterým nejste spárovaní, nedostane žádná data ani se nedozví, kdo jste.
- **Kdy.** Jen na váš pokyn a jen při otevřené obrazovce. Na pozadí aplikace takto nic nevysílá ani nehledá.
- **Poloha.** Z nalezených zařízení aplikace polohu neodvozuje a seznam zařízení neukládá.

### 5.3c Hodinky dalších značek

Když si v aplikaci přidáte hodinky Polar, čte je Pulse4 přímo přes Bluetooth: kroky, kalorie, spánek, tep, noční zotavení, teplotu kůže, SpO2 a aktivity s trasou. Nepotřebuje k tomu účet u výrobce a nic neposílá do internetu. V hodinkách Polar nic nemaže ani nemění. Hodinky Suunto čte stejně, také bez účtu a bez internetu: kroky, aktivní kalorie, tep, zásobu energie, spánek, noční HRV a aktivity s trasou. Aby hodinky vydaly spánek, zapíšou si na požádání dočasný soubor, který Pulse4 po přečtení smaže. Data jsou uložená v šifrované databázi v telefonu a sdílejí se stejně jako ostatní údaje v tabulce v oddílu 3. Po odebrání hodinek už stažená data v aplikaci zůstanou.

### 5.4 Poskytovatelé mapových dlaždic

**Dospělým je mapa ve výchozím stavu zapnutá a dodává ji OpenStreetMap.** Poprvé aplikace pod mapou vysvětlí, co se mapový server dozví, a nabídne vypnutí. Jiný zdroj nebo trasu bez mapy zvolíte kdykoli nad trasou nebo v nastavení. V telefonu nastaveném pro dítě, a dokud není zadané datum narození, se trasy kreslí na prázdné plátno, žádný mapový server se nekontaktuje a nabídka se nezobrazuje; mapový zdroj lze zvolit jen záměrně v nastavení.

Když je mapa zapnutá, mapová knihovna stahuje dlaždice přes internet, až když trasu otevřete, a jen pro oblast, která je vidět. Stažené dlaždice zůstávají v telefonu a použijí se znovu, dokud to poskytovatel dovoluje. V požadavku je jméno a verze aplikace a nic dalšího o vás ani o telefonu. Server dlaždic vidí vaši **IP adresu**, technické údaje požadavku a **které dlaždice žádáte, z čehož lze poznat přibližnou oblast vašich tras (často okolí vašeho bydliště)**. Přesnou GPS trasu nedostane, ta se kreslí v telefonu.

| Mapový zdroj v aplikaci | Kontaktovaný server dlaždic |
|---|---|
| Bez mapového podkladu (offline plátno, výchozí v telefonu nastaveném pro dítě) | Žádný. Trasa se kreslí bez jakéhokoli síťového požadavku |
| OpenStreetMap (**výchozí pro dospělé**) | servery dlaždic OpenStreetMap (`tile.openstreetmap.org`) |
| OpenFreeMap | OpenFreeMap (`tiles.openfreemap.org`). Jen pro trasy, jejichž okolí nemáte uložené v telefonu, a při stahování okolí do telefonu |
| OpenTopoMap | OpenTopoMap (`*.tile.opentopomap.org`) |
| CyclOSM | CyclOSM (`*.tile-cyclosm.openstreetmap.fr`) |
| Satelit (Esri, jen s vaším vlastním klíčem) | Esri (`ibasemaps-api.arcgis.com`). S každou dlaždicí dostane i váš klíč. Klíč je v telefonu uložený šifrovaně a do záloh se neukládá |
| Vlastní zdroj | Server, jehož adresu zadáte (styl MapLibre nebo adresa dlaždic). Je-li pole prázdné, trasa se kreslí bez mapy |

**Mapa uložená v telefonu.** U podkladu OpenFreeMap můžete klepnutím pod mapou stáhnout okolí trasy do telefonu. Aplikace vždy žádá o celý čtverec pevné sítě (v Česku asi 50 × 50 km), takže server při stažení vidí vaši IP adresu a tento čtverec, ne kudy v něm trasa vede. Trasy, které celé leží v uložených oblastech, se pak kreslí jen ze souborů v telefonu a žádný mapový server se nekontaktuje. Uložené mapy nejsou v zálohách, smažete je v nastavení a mažou se i se všemi vašimi daty.

Název mapového zdroje a jeho autorská doložka se zobrazují přímo v každé mapě. Každý poskytovatel má vlastní zásady ochrany soukromí. Starší verze nabízely podklady Esri a CARTO bez klíče; byly odstraněny a telefon, který měl některý z nich zvolený, používá výchozí podklad, dokud si nevyberete znovu.

### 5.5 Síť Reticulum / LXMF (P2P)

Sdílení mezi uživateli Pulse4 používá síť Reticulum a její zasílací vrstvu LXMF. Žádný centrální server Pulse4 neexistuje. V praxi to funguje takto:

- **Vaše adresa.** Telefon vytvoří dlouhodobou kryptografickou identitu. Vaše síťová adresa je odvozena z jejího veřejného klíče a neobsahuje telefonní číslo ani e-mail. Je-li telefon připojen k bráně, aplikace zveřejní oznámení (announce) s touto adresou a veřejným klíčem a s prázdnými aplikačními daty (vaše jméno v něm není). Lidé, se kterými se spárujete přes QR kód, dostanou navíc vaše zobrazované jméno.
- **Změna klíče a nová identita kontaktu.** Klíč identity můžete změnit (Nastavení → Soukromí & Záloha). Vaše kontakty pak dostanou zprávu podepsanou starým klíčem, která uvádí váš nový veřejný klíč a adresu; jejich telefony přejdou na nový klíč, až když podpis ověří, a sdílení, okruhy i rodinné vazby přenesou na novou adresu. Zprávy odejdou z telefonu dvě minuty po zahájení změny; do té doby ji můžete zrušit, potom už ne. Před změnou klíče a před vytvořením zálohy, která nese vaši identitu, se aplikace zeptá na zámek obrazovky telefonu (pokud ho máte nastavený); ověření provádí Android a aplikace váš PIN, gesto ani biometrii nevidí. Kdo přišel o telefon bez zálohy, spáruje se s vámi znovu osobně a vy na svém telefonu potvrdíte, že jde o novou identitu dřívějšího kontaktu.
- **V okolí (stejná Wi-Fi).** Dokud běží síťová vrstva aplikace, má aplikace na místní síti otevřený naslouchající port, **i když ještě nemáte žádný kontakt**. V režimech připojení *Automaticky* a *Pouze doma na stejné Wi-Fi* se aplikace navíc na místní síti ohlašuje (typ služby `_pulse4._tcp`) a hledá další telefony s Pulse4. Ohlašovaný název služby je náhodný, mění se s každou relací a neobsahuje vaši adresu ani jméno. Ostatní zařízení ve stejné Wi-Fi mohou vidět, že je v síti telefon s Pulse4. Zprávy tak vyměňované jsou stejné end-to-end šifrované zprávy jako níže.
- **Brána (volitelná).** K dosažení kontaktů, které nejsou ve stejné Wi-Fi, se můžete připojit k bráně Reticulum (prosté spojení TCP; obsah zpráv šifruje protokol, adresy v hlavičkách paketů šifrované nejsou). **Žádná brána není přednastavená.** Aplikace žádný seznam bran neobsahuje a k žádné se nepřipojí, dokud ji nepotvrdíte. Při přidání prvního kontaktu se zeptá, kde si chcete data posílat; bránu (v aplikaci „propojovací server“) můžete naskenovat od někoho blízkého, vybrat z veřejného adresáře, zadat vlastní, zůstat jen na místní Wi-Fi, nebo se rozhodnout později. Před uložením se aplikace k vybrané bráně krátce zkusmo připojí. Pokud bránu používáte, je její adresa ve vašem párovacím QR kódu, aby si druhý člověk mohl vybrat stejnou. Brány provozují třetí strany, ne poskytovatel Pulse4.
- **Adresář bran (volitelný).** Jen když klepnete na „Najít server“, stáhne aplikace veřejný seznam z directory.rns.recipes, který provozuje komunita Reticulum. Adresář uvidí vaši IP adresu a čas dotazu; nic dalšího o vás mu aplikace neposílá.
- **Propagation uzel (volitelný).** Aby se zprávy doručily, i když je příjemce offline, můžete zadat LXMF propagation uzel (schránku). **Žádný není přednastavený.** Zprávy tam čekají, dokud si je příjemce nevyzvedne. Aplikace se po přibližně 14 dnech vzdá uložené zprávy; pro kopii na uzlu platí vlastní pravidla uchovávání jeho provozovatele.
- **Co brána nebo propagation uzel vidí.** Vaši IP adresu, kdy a jak často se připojujete, pseudonymní cílovou adresu každé zprávy, přibližnou velikost a načasování. Vidí také oznámení (adresu a veřejný klíč), která jimi procházejí. **Obsah číst nemohou.** Obsah zpráv je šifrovaný end-to-end (E2EE v3: efemérní dohoda klíče X25519 pro každou zprávu a AES-256-GCM, odesílatel, příjemce a podpis jsou ukryti uvnitř šifrového textu a zprávy se doplňují na bloky po 256 bajtech) a vrstva Reticulum/LXMF přidává vlastní šifrování pro příjemce. Uzel může usuzovat na vzorce, například že dvě adresy spolu pravidelně komunikují. Totéž může zjistit každý, kdo ví, která adresa patří které osobě.
- **Server zvlášť pro kontakt a hledání schránky.** S jednotlivým kontaktem se můžete domluvit na jiné bráně. K bráně, kterou navrhl kontakt, se telefon připojí až po vašem souhlasu a dozví se jen o kontaktech, se kterými ji používáte. Nejvýš 4 takové brány vedle hlavní; každá vidí totéž co hlavní brána. Dokud nemáte schránku, telefon si při připojení zapamatuje adresy až 4 schránek, které se v síti samy ohlásily, a nabídne vám je. Schránku, která běží přímo na bráně, kterou jste přidali, si k ní zapíše, i když už nějakou máte, a její adresa je součástí sdíleného připojení k této bráně. Když si vybíráte bránu, obrazovka řekne, že se spolu s ní nastaví i schránka, která na ní přímo běží: aplikace ji nejdřív vyzkouší a pak ji začne používat, i později, pokud se ohlásí až potom, ledaže ji odeberete nebo už máte jinou. Jinou schránku nikdy nenastaví sama. Když schránku zkoušíte, telefon do ní uloží krátkou šifrovanou zprávu sám sobě, ověří, že se vrátila, a smaže ji.
- **Seznámení dvou kontaktů.** Dospělý může seznámit dva své kontakty. Oběma nejdřív přijde jen jméno toho druhého a jméno toho, kdo je seznamuje. Teprve když s tím člověk souhlasí, pošle jeho telefon prostředníkovi své zobrazované jméno, veřejný klíč a adresu své brány a schránky, pokud je používá. Až souhlasí oba, předá prostředníkův telefon tyto údaje každému z nich a oba se uloží do kontaktů. Zdravotní data ani oprávnění ke sdílení se nepředávají. Odmítnutí se nikomu neoznámí; seznámení, se kterým nesouhlasí oba, po 30 dnech skončí. Takto předaný kontakt je označený jako neověřený, dokud s ním neporovnáte otisk klíče: do té doby s ním nejde založit rodinná vazba a aplikace vás před sdílením upozorní. Telefon nastavený pro dítě seznámení nenabízí a žádosti o ně potichu zahazuje.
- **Párování kontaktu.** Když někoho přidáte z jeho QR kódu, váš telefon mu pošle koncově šifrovaný párovací pozdrav s vaším zobrazovaným jménem, veřejným klíčem a s pozvánkou z jeho kódu, aby mu jeho telefon mohl nabídnout spárování zpět, až porovná otisk klíče. Když přijmete něčí žádost o spárování, váš telefon odpoví stejným pozdravem (zobrazované jméno a veřejný klíč, bez pozvánky), aby jeho telefon věděl, že spárování je oboustranné. Pozvánka je náhodná hodnota, kterou jeho telefon vložil do svého QR kódu; podle ní pozná, že jste jeho kód opravdu viděli, a jen na takovou žádost ho upozorní oznámením. Nic se nespáruje samo. Zprávy od telefonů, se kterými spárovaní nejste, se zahazují; tento telefon si jen vede krátký seznam žádostí o spárování a nespárovaných telefonů, které se vám pokusily něco poslat (adresa, jméno a klíč z párovacího pozdravu, druh zprávy; nejvýš 16 žádostí a 5 stop), dokud je nepřijmete, neodmítnete nebo neskryjete, nejdéle měsíc od poslední zprávy. Aby se vyřízená žádost neukazovala znovu, pamatuje si telefon adresy, jejichž žádost jste odmítli (nejvýš 64), a zhruba měsíc čas pozdravu, který jste přijali. Aby vás neupozorňoval na zprávy od někoho, koho jste z kontaktů odebrali nebo jehož stopu jste skryli, pamatuje si tři měsíce i tyto adresy (nejvýš 64); žádost o spárování od nich uvidíte dál. Když odeberete kontakt nebo odmítnete žádost poslanou podle vašeho kódu, pozvánka ve vašem kódu se vymění. Seznam i pozvánka vlastního kódu zůstávají jen v tomto telefonu a nejsou součástí zálohy.
- **Příjemci.** Váš kontakt dostane přesně pole, která jste mu povolili, v nově sestavené očištěné podobě (ne jako kopii vašich záznamů). Trasy aktivit mohou skrýt zónu soukromí; přesný čas startu je samostatná volba.
- **Každý kontakt: kterým druhům zpráv vaše aplikace rozumí.** Aby spolu mohly pracovat novější a starší verze aplikace, sdělí vaše aplikace každému vašemu kontaktu, jakou verzi protokolu a které druhy zpráv její verze zná (technická zpráva `peer.capabilities`). Seznam je stejný pro všechny, kdo mají stejnou verzi aplikace, a neobsahuje žádná zdravotní data. Posílá se po přidání kontaktu a znovu, kdykoli se seznam změní, obvykle po aktualizaci aplikace, **i kontaktům, se kterými nic nesdílíte**. Kontakt z něj pozná, jakou verzi aplikace přibližně používáte a že byl váš telefon v tu dobu připojený.

Aplikaci můžete provozovat v režimu **jen místní síť** (bez připojení k bráně) nebo v režimu **vlastní vybraný uzel**: aplikace se pak připojuje jen k bráně, kterou jste si vybrali, a na místní síti se neohlašuje ani nehledá další telefony.

**Na pozadí.** Importy a sdílení běží jako krátké plánované úlohy, které Android může odložit. Stálé spojení s kontakty aplikace na pozadí nedrží.

### 5.6 Google Play a služby Google Play

Aplikace se distribuuje přes Google Play. Google zpracovává informace o instalaci, aktualizacích a (pokud jste to na zařízení povolili) o používání a diagnostice podle vlastních zásad; poskytovatel Pulse4 dostává jen souhrnné statistiky, které Google Play Console poskytuje vývojářům. Aplikace používá jednu komponentu Googlu a ta posílá Googlu technické údaje:

- **Aktualizace v aplikaci Google Play** ke kontrole a instalaci nových verzí. Podle Googlu posílá do Google Play metadata zařízení a verzi aplikace. Kontrola proběhne při každém otevření aplikace nebo návratu do ní a po klepnutí na „Zkontrolovat aktualizace“.

**QR kódy nečte žádná komponenta Googlu.** Ke skenování párovacího kódu nebo konfigurace uzlu Reticulum používá aplikace fotoaparát telefonu přes knihovnu Androidu CameraX a kód přečte sama open-source knihovnou ZXing. Snímky z fotoaparátu se zpracují jen v paměti telefonu a hned se zahodí; nic se neukládá ani nikomu neposílá a čtečka neobsahuje žádnou analytiku. O oprávnění k fotoaparátu aplikace požádá až ve chvíli, kdy na čtečku klepnete (oddíl 13); bez něj můžete kód vložit jako text. Čtečka funguje stejně pro dospělé i pro děti.

### 5.7 Co aplikace nedělá

- Nemá reklamy, vlastní analytiku ani službu pro hlášení pádů (žádný Firebase, Crashlytics ani podobné) a nic nehlásí poskytovateli. Žádný z jejích datových toků neslouží k analytice (oddíl 5.6).
- Data neprodává, nepronajímá ani s nimi neobchoduje.
- Nepoužívá vaši polohu a nežádá o oprávnění k poloze.
- Nespojuje data z různých služeb do profilu uloženého kdekoli mimo váš telefon.

### 5.8 Diagnostika, kterou nám pošlete

Obrazovka diagnostiky (slouží hlavně experimentálnímu přímému spojení s hodinkami Garmin) umí sestavit balíček ZIP pro vývojáře. **Nic se neposílá automaticky.** Balíček vznikne, jen když o něj požádáte, a telefon opustí, jen když ho sami nasdílíte nebo uložíte, po dialogu se souhlasem, který vyjmenuje jeho obsah.

- **Co může obsahovat** (části volíte vy): informace o zařízení a aplikaci (model telefonu, verze Androidu, verze aplikace), záznam komunikace Bluetooth s hodinkami bez obsahu zpráv (jen jejich druh, čas a velikost a živé hodnoty: tep, kroky, Body Battery, dech, kalorie, patra a minuty intenzity), seznam souborů přijatých z hodinek, log aplikace, pokud jste ho měli zapnutý, a **jen když to zaškrtnete, původní soubory FIT z hodinek (nejvýše 60)**. Soubory FIT obsahují zdravotní údaje (tep, spánek, HRV, stres) a aktivity **včetně GPS tras**, ze kterých lze poznat, kde bydlíte. Sériové číslo hodinek aplikace z balíčku odstraní. Balíček obsahuje také krátký záznam o vašem souhlasu.
- **Kdo ho dostane.** Ten, komu ho pošlete. Pošlete-li ho poskytovateli (kontakt v oddílu 2), stává se poskytovatel správcem osobních údajů v něm.
- **Účel a právní základ.** Hledání a oprava chyb aplikace. Právním základem je váš **výslovný souhlas** (čl. 6 odst. 1 písm. a) GDPR a u zdravotních údajů čl. 9 odst. 2 písm. a) GDPR), který dáváte v dialogu se souhlasem. Poslání diagnostiky je dobrovolné a aplikace funguje i bez něj.
- **Doba uchování.** Poskytovatel přijatý balíček smaže po vyřešení závady, **nejpozději do 30 dnů od přijetí**. Nikomu dalšímu ho nepředává a nepoužívá ho k žádnému jinému účelu.
- **Odvolání souhlasu a výmaz.** Souhlas můžete kdykoli odvolat a požádat o výmaz na kontaktu z oddílu 2; balíček se pak smaže bez odkladu.
- **Ve vašem telefonu.** Nešifrovaná kopie připravená ke sdílení se z mezipaměti aplikace smaže hned po uložení, nebo přibližně do 15 minut po sdílení, a znovu při každém spuštění aplikace. Kopii, kterou jste si uložili sami nebo kterou si ponechala aplikace, do níž jste balíček sdíleli (například váš e-mail), si mažete sami.

## 6. Sdílení s rodinou a okruhy

- **Ve výchozím stavu vypnuto.** Nic se nesdílí, dokud nevytvoříte oprávnění ke sdílení. Vybíráte příjemce, datová pole (například jen délku spánku), časový rozsah (jednorázově, od data, nebo průběžně od dneška) a u aktivit úroveň detailu, zónu soukromí a zda se zahrne přesný čas startu. Nové průběžné sdílení pošle i krátkou nedávnou historii: posledních 7 dní u přímého sdílení a posledních 60 dní v kruhu. Příjemce přidaný do existujícího sdílení později dostane vše od jeho začátku; aplikace tento rozsah dat ukáže před potvrzením.
- **Okruhy.** Okruh je pojmenovaná skupina se správcem. Členství v okruhu samo nikomu nedává přístup k vašim datům. Ten dává jen oprávnění, které vás uvádí jako příjemce. Zprávy o členství v okruhu se vyměňují mezi telefony členů. Aby si členové mohli sdílet data, i když se každý z nich spároval jen se správcem, posílá telefon správce ostatním členům veřejný klíč každého člena a jméno, pod kterým se člen se správcem spároval. Takto předaný klíč slouží jen k výměně v okruhu: od člena, se kterým jste se sami nespárovali, aplikace nepřijme žádost o rodinnou vazbu ani o souhlas. Se zprávami o členství posílá telefon správce také podepsanou historii správců okruhu (identifikátory a veřejné klíče těch, kdo okruh založili a spravovali); telefon nového člena si podle ní ověří, že ho do okruhu zve jeho skutečný správce, a členové si ji uchovávají. Okruh, u kterého to ověřit nejde (vznikl ve starší verzi aplikace, správu převzal jiný člen, nebo historie nepřišla), se v telefonu dospělého objeví až poté, co pozvánku potvrdíte; ten, kdo vás zve, se dozví, že jste pozvánku ještě nepotvrdili, přijali, nebo odmítli. Když člen z okruhu odejde, jeho klíč a data, která vám v okruhu sdílel, aplikace odstraní nejpozději po 14 dnech. Když se členovi 30 dní neozve žádný ze správců okruhu (například přišli o telefon), může správu převzít: všichni členové to uvidí, správci mají 14 dní na to, aby si roli ponechali, a dosavadní správci pak v okruhu zůstanou jako členové. Správce může členy požádat, aby do okruhu sdíleli vybrané druhy dat. Žádost obsahuje jen druhy dat; nic nezapne, každý člen si sám vybere a potvrdí, co bude posílat, a co vynechá, aplikace nikomu neoznámí. Správce může okruhu nastavit společný cíl (třeba dohromady 100 km nebo 100 000 kroků za týden). Jeho telefon pošle členům jen samotné zadání cíle, žádné naměřené hodnoty. Kolik je splněno, si každý telefon počítá sám z aktivit nebo denních počtů kroků, které s ním členové sdílejí, a z vašich vlastních, které v okruhu sdílíte. Když cíl potřebuje data, o která okruh ještě nežádá, pošle telefon správce členům i žádost o jejich sdílení; bez vašeho potvrzení se kvůli cíli nic neposílá. Kdo smaže všechna svá data jako jediný správce, předá okruh jinému členovi, místo aby ho všem rozpustil.
- **Váha od rodiče k dítěti.** Pokud rodič připojil dětský profil Withings a zapnul přeposílání, váha tohoto dítěte se pošle do telefonu dítěte stejným šifrovaným kanálem. Telefon dítěte ji uloží jen tehdy, když si dítě příjem zapnulo.
- **Tréninkové plány.** Sdílení plánu umožní příjemci plán zobrazit, kopírovat, navrhovat změny nebo ho upravovat podle práva, které mu dáte.
- **Pochvala za aktivitu.** Aktivitu, kterou s vámi někdo sdílí, můžete jedním klepnutím pochválit. Zpráva jde jen majiteli aktivity, ne ostatním členům okruhu, a obsahuje jen označení aktivity, pořadí změny a to, jestli pochvala platí, nebo jste ji vzali zpět. Žádný text se napsat nedá. Nezletilý může pochválit jen v okruhu, který mu schválil rodič, nebo přímo svého ověřeného rodiče.
- **Zúžení platí okamžitě.** Sdílení můžete kdykoli zastavit nebo omezit. Zprávy zařazené do fronty pro zastavené oprávnění se zruší dřív, než telefon opustí.

## 7. Meze vzetí dat zpět

Když přestanete sdílet, odeberete někoho z okruhu nebo (u dítěte) rodič schválení odvolá, aplikace přestane posílat, zruší, co čeká ve frontě, a požádá aplikaci příjemce o odstranění dat, která už dostala. Mějte na paměti:

- Data **už doručená** do telefonu příjemce nelze násilím vymazat. Žádost o jejich odstranění provádí aplikace příjemce a nelze ji vynutit. Příjemce také mohl to, co viděl, zkopírovat, vyfotografovat nebo pořídit snímek obrazovky.
- Příjemce, který je **offline**, se o změně dozví až při dalším připojení.
- Kopie nedoručené zprávy může zůstat na **propagation uzlu** provozovaném třetí stranou, dokud nevyprší nebo si ji nikdo nevyzvedne.
- Aplikace vás na tyto meze upozorňuje tam, kde sdílení odvoláváte.

## 8. Děti a schvalování rodičem

*Tento oddíl platí od verze 0.2.4.*

Pulse4 je navržen tak, aby ho mohly s účastí rodiče používat i děti od 6 let. Aplikace uplatňuje tato pravidla.

**Datum narození.** Při prvním otevření po instalaci se aplikace zeptá na **datum narození** uživatele (den, měsíc a rok, zadává se ručně; nic není předvyplněno). Aplikace z něj odvodí jen to, zda je uživatel dospělý (18 let a více), nebo dítě. Jde o **vlastní prohlášení**. Aplikace ho nemůže ověřit. **Datum narození je uložené jen v tomto telefonu**, není součástí zálohy a nikdy se neposílá poskytovateli ani jiným uživatelům. Telefony, které aplikaci používaly už před přidáním této funkce, se **neptají**: automaticky se považují za dospělé, pokud na nich už není ověřená vazba na rodiče nebo nebyly nastaveny jako dětské – pak zůstávají dětským telefonem. Otázka se zobrazuje jen při nové instalaci.

**Dospělý.** Aplikace funguje normálně.

**Dítě.** Aplikace tento telefon okamžitě označí jako dětský. Prvním povinným krokem je **přidat rodiče**: dítě se spáruje s telefonem rodiče (přes QR kód) a odešle žádost o rodinnou vazbu. **Dokud rodič žádost na svém zařízení nepřijme, je aplikace zablokovaná.** V tomto stavu může dítě jen párovat, odeslat nebo znovu odeslat žádost, případně ji zrušit, nebo opravit chybně zadané datum narození (jednou a jen dokud rodič vazbu nepřijme, viz níže). Dítě se nemůže přihlásit ke Garminu ani Withings, vidět metriky ani vstupovat do okruhů.

**Co je v telefonu dítěte jinak.** Trasy se kreslí bez online mapy, dokud si mapový zdroj někdo záměrně nezvolí v nastavení. Výměna jakýchkoli osobních údajů s jinými lidmi (okruhy a sdílení) vždy vyžaduje předchozí úkon dospělého, jak je popsáno níže. Jedinou výjimkou je samotné párování, které funguje jako v telefonu dospělého: ten, čí kód dítě naskenuje nebo čí žádost o spárování dítě přijme, dostane zobrazované jméno a veřejný klíč dítěte (oddíl 5.5). Čtečka QR kódů je stejná jako v telefonu dospělého: běží jen v telefonu a nic nikam neposílá (oddíl 5.6).

**Více rodičů nebo zákonných zástupců.** K dítěti může být připojeno více rodičů či zástupců (například oba rodiče; aplikace stanoví nevelký horní limit). Aplikace se odemkne, jakmile žádost přijme **jeden** zástupce. Přidání dalšího zástupce později vyžaduje dvě věci: nový zástupce přijme žádost dítěte **a** stávající zástupce přidání této osoby schválí podepsaným schválením. Tím se brání tomu, aby si dítě samo jmenovalo „zástupce“, který by mu věci schvaloval. Každá žádost o schválení se posílá **všem** připojeným zástupcům a telefon každého z nich na ni upozorní oznámením (jsou-li oznámení povolená; oznámení jmenuje dítě, ale neobsahuje zdravotní údaje ani podrobnosti žádosti). **Kterýkoli jeden** z nich ji může schválit nebo zamítnout. Platí první platné rozhodnutí; ostatní zástupci pak vidí, že už bylo rozhodnuto, a kým.

**Rodič schvaluje každý krok zvlášť.** Po přijetí vazby:

- Každý **okruh, do kterého chce dítě vstoupit nebo ho vytvořit**, je samostatná žádost, kterou rodič schválí nebo zamítne. Rodič vidí název okruhu, jeho správce a členy a o co se žádá. Členy, které správce přidá později, rodič znovu neschvaluje; telefon dítěte mu ale pošle, kdo přibyl (jméno a identifikátor člena), a rodič pak může schválení okruhu odvolat.
- Rodič schvaluje, co dítě **sdílí s ostatními** a do kterých okruhů vstoupí. Data, která dítěti posílají jiní (spárované kontakty a členové schváleného okruhu), samostatně neschvaluje.
- Každé **nové nebo rozšířené sdílení dat** (nový příjemce, další datová pole, další práva k plánům, širší časový rozsah nebo nový zdroj dat) je samostatná žádost, kterou rodič schválí nebo zamítne. Rodič vidí příjemce, pole a rozsah v porovnání s tím, co bylo schváleno dříve.
- Telefon dítěte neodešle zprávy o členství v okruhu ani nezahájí sdílení, dokud nedorazí schválení.
- **Zúžení nebo vypnutí sdílení schválení nikdy nevyžaduje.**

**Jak se schválení ověřuje.** Schválení je digitálně podepsaná zpráva vytvořená v telefonu rodiče jeho soukromým klíčem. Telefon dítěte ověří podpis proti veřejnému klíči rodiče (tomu, který dostal při vzniku vazby), zkontroluje, že schválení odpovídá jeho vlastní čekající žádosti, nevypršelo, nebylo už použito a přesně odpovídá tomu, oč se žádalo. Každé schválení lze použít jednou a má dobu platnosti. Schválení putuje stejným end-to-end šifrovaným kanálem.

**Rodič může kdykoli odvolat.** Kterýkoli připojený zástupce může odvolat konkrétní schválení sdílení dat nebo schválení okruhu (telefon dítěte pak z okruhu odejde a zruší své sdílení do něj), a to včetně schválení, která dal jiný zástupce. Schválení, kterým byl přidán jiný zástupce, odvolat nelze. Zástupce odejde z rodiny jen odebráním vlastní rodinné vazby; žádný zástupce nemůže odebrat vazbu jiného zástupce. Schválení patří rodině: zůstávají platná, i když jeden zástupce odejde, dokud je připojen alespoň jeden další. Odvolání je podepsané a telefon dítěte ho použije hned po přijetí. Když je odebrána **poslední** vazba zástupce, všechna schválení se odvolají a aplikace se vrátí do zablokovaného stavu „čekání na rodiče“. Dítě nemůže odebrat rodinnou vazbu na rodiče, jakmile ji rodič přijal: potvrzenou vazbu může odebrat jen rodič dané vazby (každý rodič jen svou), protože jinak by dítě se dvěma rodiči mohlo odstranit přísnějšího z nich. Dítě může jen zrušit vlastní žádost, kterou rodič ještě nepřijal, a odmítnout příchozí žádost. Chybně zadané datum narození lze na tomto telefonu opravit jednou a jen dokud rodič vazbu nepřijme; oprava znovu otevře stejné neutrální zadání data. Potom je návrat z dětského stavu na dospělý možný jen s podepsaným uvolněním od připojeného zástupce.

**Když zástupce přijde o telefon.** Telefon dítěte může zástupce, který přišel o telefon bez zálohy, nahradit jeho novým telefonem, se kterým se dítě spárovalo osobně. Ostatní zástupci i starý telefon dostanou oznámení se jmény, pod kterými telefon dítěte obě identity zná; oznámení se každý den opakuje a kdokoli z nich může náhradu odmítnout. Je-li vedle něj další zástupce, musí přidání nového telefonu navíc schválit jako obvykle a jeho odmítnutí náhradu ukončí. Nový telefon převezme místo i schválení původního zástupce a stará vazba skončí až po 7 dnech bez odmítnutí, počítaných od chvíle, kdy telefon některého zástupce potvrdil, že oznámení zobrazuje; dokud to žádný nepotvrdil, čeká telefon dítěte místo toho čtyři týdny od posledního znamení života starého telefonu. Telefon dítěte počítá čas, který skutečně uběhl, takže posun hodin čekání nezkrátí. Po odmítnutí nelze náhradu téhož zástupce navrhnout znovu dříve než za 30 dnů. Zástupce, jehož vazba byla odebrána, se tímto způsobem vrátit nemůže. Má-li dítě jen jednoho zástupce, aplikace mu doporučí přidat druhého.

**Konec dohledu podle data narození.** Když podle data narození uloženého v telefonu dítěte dosáhne dítě 18 let, telefon to oznámí zástupcům, **bez samotného data**, a oznámení každý týden opakuje. Na telefonu, který byl někdy pod dohledem, datum změnit nejde. Každý zástupce může do 30 dnů vznést námitku; lhůta mu běží od chvíle, kdy jeho telefon potvrdil, že oznámení zobrazuje. Dohled skončí sám, až když oznámení potvrdily telefony všech zástupců a žádný v té době námitku nevznesl; z telefonu se pak stane telefon dospělého. Námitka je konečná: po ní může dítě uvolnit už jen zástupce. Zástupce může dítě uvolnit kdykoli i sám. Telefon, který se stal telefonem dítěte přijetím vazby rodiče, ačkoli na něm bylo zadáno datum narození dospělého, uvolní jen zástupce. Pokud dítě nikdy připojeného zástupce nemělo, rozhodne datum narození samo; odešli-li všichni zástupci, telefon počká 30 dnů a dohled ukončí.

**Co se ukládá a kde.** Datum narození, z něj plynoucí prohlášení o věku, rodinná vazba a schválení jsou uložené **jen v telefonu, v šifrované databázi** a neposílají se poskytovateli. **Datum narození nikdy není součástí zálohy.** Prohlášení o věku, rodinné vazby a schválení jsou v záloze jen tehdy, když do ní zahrnete identitu (oddíl 9): nový telefon pak pokračuje jako tentýž člen rodiny a dohled nad dítětem trvá. Datum narození zůstane ve starém telefonu, takže na novém telefonu dítěte dohled podle data sám neskončí; ukončit ho může zástupce uvolněním. Ostatním stranám vazby jsou viditelné jen v rozsahu nutném k fungování (například každý zástupce vidí žádosti dítěte a rozhodnutí a schválení ostatních zástupců).

**Meze, o kterých byste měli vědět.**

- Vynucování probíhá **na zařízeních**. Neexistuje server, který by ho mohl ověřit nebo vynutit. Kdo má nad telefonem plnou kontrolu (například telefon s root přístupem nebo upravená aplikace), může je obejít.
- **Vymazání dat aplikace nebo přeinstalace vrátí otázku na datum narození na začátek.** Dítě, které to udělá a zadá datum narození dospělého, v tomto telefonu omezení odstraní. Rodiče by o tom měli vědět.
- Aplikace nepozná, zda osoba, která vazbu přijímá, je opravdu rodič nebo zákonný zástupce dítěte. Rodiče by se měli se svým dítětem párovat osobně. Schvalovat může kterýkoli jeden připojený zástupce, proto by každý zástupce měl být někdo, komu důvěřujete.
- Data **už doručená** do jiných telefonů nelze vždy vzít zpět (oddíl 7).
- Máte-li dětský profil u Withings nebo Garminu, ty služby mají vlastní věková pravidla a podmínky. Rozhodnutí, zda je připojit, je na rodičích.

## 9. Záloha a export

Aplikace umí vyexportovat **šifrovaný záložní soubor**, který si sami vytvoříte a uložíte pomocí systémového výběru souborů na libovolné místo.

- Obsahuje: vaše měření (observace), aktivity, GPS trasy a tréninkové plány.
- **Volitelně vaši identitu.** Když do zálohy zahrnete identitu („přesun na nový telefon“ nebo „záloha pro případ ztráty“), obsahuje navíc soukromý klíč identity Reticulum, kontakty, oprávnění ke sdílení, okruhy, rodinné vazby, schválení rodiče, prohlášení o věku, data, která s vámi sdíleli jiní lidé, evidenci odeslaného a přijatého a dosud nedoručené zprávy. Nový telefon pak pokračuje jako vy: kontakty, okruhy i rodinné vazby fungují bez nového párování.
- **Jednu identitu nesmějí používat dva telefony.** Při přesunu tento telefon přestane identitu používat ještě před zápisem souboru: nic neodesílá ani nepřijímá, dokud si identitu nevezmete zpět. Záloha pro případ ztráty nechá telefon běžet a obnova z ní chce potvrzení, že starý telefon už není. Taková záloha má pořád zapnuté i sdílení, které jste po jejím vytvoření ukončili, proto aplikace po obnově vaše data nikomu neposílá, dokud neuvidíte, s kým záloha sdílí, a nepotvrdíte to (Nastavení, vaše identita). Identitu lze převzít jen na telefonu, kde ještě není nic nastaveno (žádné kontakty, sdílení, okruhy ani rodinné vazby).
- **Neobsahuje:** tokeny ani hesla Garmin či Withings, datum narození ani klíče, kterými síť chrání jednotlivé zprávy (ratchety). Bez zahrnuté identity neobsahuje ani soukromou identitu Reticulum, kontakty, oprávnění ke sdílení, rodinné vazby, schválení rodiče a prohlášení o věku.
- Je šifrovaný (AES-256-GCM) klíčem odvozeným z vámi zvoleného hesla (alespoň 12 znaků) pomocí PBKDF2. Když heslo ztratíte, soubor nelze otevřít. Poskytovatel s obnovou pomoci nemůže.
- **Obnova.** Po výběru souboru a zadání hesla aplikace nejdřív ukáže, co soubor obsahuje a co by obnova přidala; dokud to nepotvrdíte, nic se nezapíše. Obnova jen doplní, co chybí: záznamy v telefonu nepřepisuje ani nemaže. Jedinou výjimku náhled ukáže: měření, která záloha vede jako „není moje“, se skryjí i v tomto telefonu.
- Obnova bez identity vytvoří v novém telefonu novou síťovou identitu: kontakty a sdílení je třeba nastavit znovu a dítě musí párování s rodičem projít znovu.
- Kdo má soubor s identitou i heslo, může vůči vašim kontaktům vystupovat jako vy. Chraňte ho stejně jako telefon. Pokud se soubor nebo starý telefon dostal do cizích rukou, změňte klíč identity (oddíl 5.5).
- Uložíte-li soubor do složky synchronizované s cloudem, bude (šifrovaný) soubor u poskytovatele té služby.

## 10. Protokolování

- **Vydané sestavení** (verze z Google Play) protokoluje na minimum: informační a ladicí zprávy do systémového logu Androidu nejdou, varování a chyby se zbavují e-mailových adres, tokenů, cookies, identifikátorů relace, hesel a názvů hostitelů s porty, zkracují se a nemají výpisy zásobníku. Logy zůstávají v telefonu v systémovém logu Androidu a aplikace je nikam neposílá. Samostatný log aplikace je vypnutý, dokud ho nezapnete. Zapnutý zaznamenává i informační zprávy: průběh importů a doručování vašim kontaktům s časy a druhy zpráv, adresy kontaktů zkrácené na první znaky. Telefon opustí jen jako součást diagnostického balíčku, který pošlete sami (oddíl 5.8).
- **Ladicí sestavení (debug)** (vývojářské verze, které se nedistribuují přes Google Play) protokolují podrobněji bez tohoto čištění a obsahují přijímač vývojářských příkazů. Ladicí sestavení s reálnými daty nepoužívejte v telefonu, který sdílíte s ostatními.
- Diagnostická obrazovka přihlášení Withings ukazuje očištěný záznam posledních pokusů o přihlášení (nejvýše 30 záznamů). Je uložen lokálně a ven se dostane, jen když stisknete tlačítko kopírovat.
- Váš párovací kód a diagnostický záznam Withings se do schránky kopírují označené jako citlivé a aplikace je ze schránky asi po dvou minutách zase smaže. Pozná je podle vlastní značky u položky schránky a obsah schránky kvůli tomu nečte. Když je aplikace na pozadí, Android jí nahlédnout do schránky nedovolí, a tak ji smaže bez kontroly; může s tím zmizet i něco jiného, co jste si během těch dvou minut zkopírovali.
- Nastavení, O aplikaci umí zkopírovat do schránky **zprávu o stavu**: verzi aplikace, čas a kód chyby poslední synchronizace každé oblasti dat, stav jednorázové údržby dat, počet vašich kontaktů a kolik z nich oznámilo svou verzi aplikace nebo má starší, počet zpráv čekajících, až si kontakt aplikaci aktualizuje, důvody posledních ukončení aplikace, jak je eviduje Android, a vlastní záznam posledních pádů aplikace. Neobsahuje měření, jména ani přihlašovací údaje a aplikace ji nikam neposílá; vložíte a pošlete ji sami, pokud chcete.
- Když aplikace spadne, zapíše si v telefonu krátký záznam: čas, verzi aplikace, druh chyby a místo v kódu aplikace, kde nastala, bez textu chyby. Drží posledních pět záznamů mimo zálohu a telefon opustí jen ve zprávě o stavu, kterou sami zkopírujete.

## 11. Uchovávání a mazání

Poskytovatel o vás žádná data nedrží, s výjimkou diagnostického balíčku, který jste mu poslali (oddíl 5.8), takže uchovávání máte ve svých rukou.

### Jak smazat data v Pulse4

- **Data v telefonu.** Vymažte úložiště aplikace v nastavení Androidu, nebo aplikaci odinstalujte. Záložní soubory, které jste si uložili, smažte zvlášť.
- **Data v účtech Garmin a Withings.** Smažte je přímo u těchto služeb. Platí to i pro tréninky, úpravy aktivit, vážení a data z hodinek, které Pulse4 na váš pokyn zapsal do účtu Garmin.
- **Diagnostický balíček, který jste nám poslali.** O smazání požádejte na **pepe.kocourek@gmail.com**, aplikaci k tomu nepotřebujete. Smažeme celý balíček včetně přiložených souborů z hodinek. Bez žádosti ho smažeme nejpozději do 30 dnů od přijetí.

Co se stane při jednotlivých krocích, ukazuje tabulka. Data, která už dostali jiní lidé, popisuje oddíl 7.

| Co uděláte | Co se stane |
|---|---|
| **Odpojíte Garmin nebo Withings** v aplikaci | Příslušné tokeny, relace a zapamatované heslo se z telefonu smažou, u Withings i klíč a surové záznamy přidaných hodinek. Už stažená měření v aplikaci zůstanou. |
| **Odeberete dětský profil / odvoláte sdílení / opustíte okruh** | Přeposílání nebo sdílení se zastaví. Co nelze vzít zpět, viz oddíl 7. |
| **Vymažete úložiště aplikace** v nastavení Androidu nebo aplikaci **odinstalujete** | Databáze, tajemství, původní soubory aktivit, nastavení, klíč identity, datum narození, prohlášení o věku a schválení se z telefonu smažou. Data už doručená do jiných telefonů a data u Garminu, Withings, uzlů a poskytovatelů map to neovlivní. |
| **Smažete záložní soubor** | Smažete ho sami tam, kam jste ho uložili. Aplikace na něj potom nedosáhne. |
| **Pošlete poskytovateli diagnostický balíček** | Poskytovatel ho smaže po vyřešení závady, nejpozději do 30 dnů od přijetí, nebo dříve na vaši žádost (oddíl 5.8). |

Data odeslaná na propagation uzel uchovává tento uzel podle pravidel jeho provozovatele. Aplikace přestane opakovat nedoručené zprávy po omezené době (asi 7 dní u nahrazených souhrnů a 14 dní u zpráv uložených na propagation uzlu).

## 12. Vaše práva

Podle toho, kde žijete, můžete mít k osobním údajům práva, například na přístup, opravu, výmaz, omezení zpracování, přenositelnost a námitku, a právo podat stížnost u místního úřadu pro ochranu osobních údajů. Protože poskytovatel kopii vašich dat nemá, uplatňují se tato práva hlavně **lokálně a u služeb, které sami používáte**:

- **Přístup.** Vše, co o vás aplikace drží, vidíte v aplikaci. Šifrovaná záloha umožňuje exportovat vaše měření, aktivity a plány (oddíl 9).
- **Oprava.** Údaje opravte u zdroje (Garmin, Withings) nebo zadáním nových hodnot. Měření z těchto služeb se ze zdroje stahují znovu.
- **Výmaz.** Odpojte účty, odvolejte sdílení a pak vymažte úložiště aplikace nebo ji odinstalujte (oddíl 11).
- **Přenositelnost.** Šifrovaná záloha je vlastní kontejner aplikace, určený k přenosu mezi telefony s Pulse4. Není to univerzální exportní formát.
- **Odvolání souhlasu.** Odpojení účtu, vypnutí zdroje dat nebo odvolání sdílení okamžitě zastaví další zpracování.
- **Třetí strany.** U dat, která drží Garmin, Withings, poskytovatelé map, provozovatelé uzlů nebo lidé, se kterými jste sdíleli, uplatňujte práva u nich.
- **Rodiče a děti.** Rodič může kdykoli odvolat jednotlivá schválení a odejít z rodinné vazby odebráním vlastní vazby; dítě už přijatou vazbu na rodiče odebrat nemůže (oddíl 8).

U diagnostického balíčku, který jste poslali poskytovateli (oddíl 5.8), můžete všechna tato práva uplatnit přímo u poskytovatele, včetně odvolání souhlasu a výmazu balíčku.

Napíšete-li na kontakt z oddílu 2, poskytovatel vám sdělí, co může a nemůže udělat. Kromě takového balíčku nemůže vyhledat údaje, které nemá.

## 13. Oprávnění, která aplikace používá

| Oprávnění | Proč |
|---|---|
| Internet, stav sítě | Stahování z Garminu a Withings, mapové dlaždice (pokud mapu nevypnete), brány Reticulum |
| Stav Wi-Fi, multicast, místní síť | Hledání dalších telefonů s Pulse4 ve stejné Wi-Fi a spojení s nimi |
| Čtení Health Connect: váha, tělesný tuk, spánek, tep, klidový tep, variabilita tepu, kroky, cvičení, vzdálenost, celkové kalorie, čtení na pozadí | Volitelný import těchto údajů z jiných aplikací v telefonu; vzdálenost a kalorie jen v čase aktivity |
| Zařízení v okolí (připojení, vyhledání a ohlášení přes Bluetooth; na Androidu 11 a starším klasické oprávnění Bluetooth) | Volitelný ranní test HRV, dechové cvičení a test poklesu tepu s Bluetooth hrudním pásem nebo hodinkami, volitelná experimentální přímá BLE synchronizace Garmin, volitelné experimentální čtení hodinek Withings a předání dat mezi telefony přes Bluetooth. Vyhledání se používá jen při otevřené obrazovce předání, seznamu snímačů tepu nebo hledání či přidávání hodinek, a pokud jste si přidali hodinky Withings, krátce i na pozadí k jejich nalezení; ohlášení jen na obrazovce předání, nikdy ke zjišťování polohy |
| Přístup k upozorněním (povoluje se v nastavení telefonu) | Jen když chcete upozornění vybraných aplikací na hodinkách (Garmin bez Garmin Connect, nebo Withings). Obsah jde jen do hodinek a nikam se neukládá |
| Fotoaparát | Jen když je otevřená čtečka QR kódů (párování kontaktu, přidání uzlu Reticulum); aplikace o něj požádá při prvním klepnutí na čtečku. Obraz se přečte v telefonu a hned zahodí; nic se neukládá ani neodesílá. Bez oprávnění můžete kód vložit jako text |
| Oznámení | Upozornění na žádosti, které čekají na vaše rozhodnutí (spárování, rodinné propojení, žádost dítěte o souhlas, pozvánka do kruhu nebo nový člen kruhu, předání nebo převzetí správy kruhu, návrh změny tréninkového plánu, nabídka jiného propojovacího serveru od kontaktu, seznámení s jiným kontaktem, žádost kruhu o sdílení dat, náhrada zástupce a plnoletost ohlášená telefonem dítěte), na zprávy, které máte vidět (noví členové v kruhu dítěte, konec dohledu, odmítnutá náhrada zástupce, námitka zástupce proti konci dohledu, kontakt, který přešel na nový klíč, pochvala za vaši aktivitu), a oznámení běžící služby (relace Bluetooth, jednorázová optimalizace dat po aktualizaci). Upozornění jmenuje osobu nebo kruh, nikdy ale neobsahuje zdravotní údaje; na zamčené obrazovce, která skrývá citlivý obsah, říká jen, že čeká nová žádost nebo zpráva. Aby se stejná žádost neohlásila dvakrát, pamatuje si telefon označení ohlášených žádostí (nejvýš 528; jen v tomto telefonu, mimo zálohu). Každá skupina upozornění má vlastní kanál, který lze vypnout v nastavení Androidu |
| Služba v popředí (připojené zařízení) | Jen po dobu relace Bluetooth, kterou jste spustili: ruční synchronizace hodinek, odeslání tréninku do hodinek, ranní test HRV, dechové cvičení nebo test poklesu tepu po zátěži; a po dobu, kdy máte zapnuté stálé spojení s hodinkami |
| Spuštění po startu | Znovu naplánuje úlohy na pozadí po restartu |
| Wake lock | Dokončení přenosu z hodinek, ranního měření HRV, dechového cvičení nebo měření poklesu tepu, když telefon spí |
| Vibrace | Označení nádechu a výdechu při dechovém cvičení, abyste mohli mít zavřené oči; dají se tam vypnout. Také krátké zavibrování, když test poklesu tepu pozná konec zátěže a když skončí |

O polohu, mikrofon, kontakty a celoplošný přístup k úložišti se **nežádá**. Aplikace **nežádá** ani o výjimku z optimalizace baterie.

## 14. Zabezpečení

Kromě výše uvedené ochrany se aplikace snaží udržet P2P zprávy ověřené (kontrola odesílatele, ověření otisku obsahu, odmítání opakovaných zpráv). Žádný systém není dokonale bezpečný. Udržujte telefon aktualizovaný a zamčený, zvolte silné heslo zálohy a zranitelnosti hlaste na kontakt z oddílu 2.

## 15. Změny těchto zásad

Když se aplikace změní způsobem, který se týká vašich údajů, zásady se aktualizují a změní se datum poslední aktualizace. Podstatné změny budou zmíněny i v poznámkách k vydání. Dřívější verze najdete v historii repozitáře projektu.

## 16. Názvy třetích stran

Garmin, Withings, Polar, Coros, Suunto, Google, OpenStreetMap, OpenTopoMap, CyclOSM a Reticulum jsou majetkem svých vlastníků. Pulse4 je nezávislý projekt a není s nimi spojen ani jimi schválen.

---

## Poznámky k nasazení (nejsou součástí zásad)

- Google Play vyžaduje **veřejnou, needitovatelnou URL** zásad ochrany soukromí, dostupnou bez přihlášení, a tytéž zásady musí být odkazované i v aplikaci. Aplikace odkazuje na zobrazení tohoto souboru v repozitáři (řetězec `play_privacy_policy_url`; odkaz je v Nastavení, O aplikaci, na obrazovce diagnostiky a na obrazovce odůvodnění Health Connect). Přesunou-li se zásady na **GitHub Pages** nebo jinam, změňte tento řetězec v obou jazycích a URL v Play Console současně.
- Hlavička uvádí verzi aplikace, kterou zásady popisují. Test `PrivacyDocsConsistencyTest` selže, když se liší od `versionName` v `app/build.gradle.kts`: před jejím zvýšením zásady znovu projděte proti kódu. Stejný test hlídá, že generovaná tabulka polí v oddílu 3 odpovídá kódu (`PULSE4_UPDATE_DOCS=1 ./gradlew :ui-logic:test --tests "*PrivacyDocsConsistencyTest*"` ji přepíše).
- Oddíl 5.8 slibuje smazání přijaté diagnostiky do 30 dnů. Kdo balíčky přijímá, musí to skutečně dělat.
- Položky, které je třeba ještě ověřit proti oficiálním zdrojům, jsou v [PRIVACY_OPEN_ITEMS.md](PRIVACY_OPEN_ITEMS.md). Nepopisujte tyto zásady jako vyhovující jakémukoli zákonu či pravidlům obchodu, dokud nejsou vyřešeny.
- Odpovědi ve formuláři „Bezpečnost údajů“ (Data safety) v Play Console udržujte v souladu s tímto dokumentem. Navržené odpovědi jsou v [PLAY_DECLARATIONS.md](PLAY_DECLARATIONS.md) spolu s deklaracemi zdravotních aplikací, programu Families a služeb v popředí a s textem záznamu v obchodě.
