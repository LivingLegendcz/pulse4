# Hodinky Coros přes účet

Modul `:connector-coros` čte data z účtu Coros a umí do jeho kalendáře přidat trénink. Používá oficiální samoobslužné
připojení [COROS MCP](https://github.com/coroslab/COROS-MCP). Hodinky se musí nejdřív synchronizovat s aplikací Coros.

## Co je a není ověřené

| Věc | Stav |
|---|---|
| Adresy serveru, registrace aplikace s návratem na `127.0.0.1`, otevření přihlašovací stránky | ověřeno na skutečném evropském serveru 2. 1. 2027, bez účtu |
| Návrat z prohlížeče do telefonu, zneplatnění přístupu | **nevyzkoušeno** s účtem; adresa pro zneplatnění odpovídá |
| Přihlášení skutečným účtem, obnova přístupu po 30 dnech | **nevyzkoušeno**, jen napodobený server |
| Čtení dnů, spánku, tepu, stresu, HRV, SpO2, dechu a aktivit | testy s odpověďmi ve tvaru, který popsaly projekty níže, **ne s účtem** |
| Soubory FIT od Corosu a jejich import | **nevyzkoušeno** |
| Trénink v kalendáři a v hodinkách | **nevyzkoušeno**, tvar podle projektů níže |
| Kalorie dne jsou jen aktivní | úsudek z velikosti čísel |

## Proč ne přímo Bluetooth

Spojení s hodinkami chce klíč účtu. Ten se dá získat jen neoficiálním přihlášením, které odhlásí aplikaci Coros v telefonu.
Neoficiální popis byl navíc zkoušený na jediných hodinkách a některé příkazy je umějí restartovat. Živý tep přes standardní
službu Bluetooth funguje nezávisle na účtu, pokud ho hodinky vysílají.

## Jak to funguje

- Přihlášení je v prohlížeči na stránce Corosu, Pulse4 heslo nevidí. Návrat zachytí `CorosCallback` na `127.0.0.1:43127`;
  přijme jen odpověď se správným `state`. Přístup chrání PKCE, aplikace nemá žádné tajemství.
- `CorosSession` patří jen do úložiště tajemství. Přístup se posílá výhradně na `https://*.coros.com`, k souborům aktivit ne.
  Obnovovací klíč se při každé obnově mění a nový se hned ukládá. Odpojení ho zneplatní i na serveru.
- Coros nenabízí přístup jen pro čtení. Proto je seznam volání uzavřený (`CorosTool`) a jediný zápis je přidání tréninku.
- **Najít hodinky** (`WatchSignalSearch`) jen měří signál: spojení, které drží aplikace výrobce, jinak ohlašování hodinek.
  Rozezvonit je Pulse4 umí, jen když na otevřeném spojení nabízejí standardní Find Me. Účet
  adresu hodinek nezná, poznají se jen podle názvu „COROS …“ ([rozbor SySS](https://blog.syss.com/posts/bluetooth-analysis-coros-pace-3)
  uvádí „COROS PACE 3 7A8F48“), takže to mohou být i cizí. Aplikace Coros je [rozezvonit umí](https://support.coros.com/hc/en-us/articles/6174368045588-Find-My-Phone-Find-My-Watch);
  její neveřejný příkaz se nepoužívá. **Nevyzkoušeno na hodinkách.**
- Odpovědi jsou texty a jejich tvar se smí změnit. Nerozpoznaná odpověď se neuloží; diagnostika nese jen názvy položek.
- První čtení: 30 dnů souhrnů, 14 dnů průběhů, 90 dnů aktivit. Další jen nové dny, nejdřív po hodině. Souborů FIT je nejvýš
  40 za den (Coros dovolí 50) a 20 v jednom čtení, od nejnovějších. Aktivita bez souboru přijde jako souhrn.
- Neúplné čtení nic nemaže a příště pokračuje. Ukládá společná část pro další značky (`:brand-watch`, `BrandSourceService`).
- Coros při registraci přijme jen návrat na `127.0.0.1` nebo `https`, vlastní adresu aplikace (`app.pulse4://`) odmítl. Když telefon
  Pulse4 na pozadí uspí, stránka v prohlížeči počká a dokončí se po návratu do aplikace; na telefonu to **není vyzkoušené**.

## Tréninky

Jde poslat běh a kolo na dnešek až 90 dnů dopředu, s cílem podle tepu, u běhu i tempa. Výkon, kadence a síla se odmítnou,
protože jejich zápis není popsaný. Přes toto připojení nejde trénink smazat ani přesunout, to umí aplikace Coros. Před
odesláním se kontroluje kalendář; po přerušeném spojení se trénink sám znovu neposílá.

## Zdroje

- Návod a seznam nástrojů: [COROS-MCP](https://github.com/coroslab/COROS-MCP), dokumentace `developers.md` a `tools.md`.
- Tvary odpovědí a tréninku: projekty s licencí MIT HeraclesRecords, OpenCoach a mara-trainer. Kód z nich převzatý není.
- Popis Bluetooth: `ADHDesign/coros-pace3-protocol` (CC BY-SA 4.0, nástroje AGPL-3.0). Nic z něj převzaté není.
