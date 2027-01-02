# Hodinky Withings přímo přes Bluetooth

Volitelné čtení hodinek řady ScanWatch vedle aplikace Withings, bez čekání na nahrání do účtu. Ve výchozím stavu vypnuté,
zapíná se v Nastavení, Withings. Potřebuje Android 12 a novější.

## Co je a není ověřené

| Věc | Stav |
|---|---|
| Rámce, přihlášení klíčem, čtení, mapování, přednosti zdrojů | testy s napodobenými hodinkami |
| Protokol na ScanWatch 2 | **potvrzeno** čtení; hodnoty podle nositele zhruba sedí s aplikací Withings a ta se dál synchronizuje |
| ScanWatch Nova (stejné označení HWA10) | **nevyzkoušeno** |
| Klíč hodinek z webové relace účtu (`association?action=getbyaccountid`, `kl`) | **potvrzeno** (2. 1. 2027, model 94): účet ho vydal a hodinky ho přijaly |
| Hodinky spojené s aplikací Withings se neohlašují a hledání v okolí je nenajde, ani když se aplikace zavře | **potvrzeno** na telefonu se ScanWatch 2 (2. 1. 2027); mezi připojenými je Pulse4 vidí |
| Čtení přes spojení, které drží jiná aplikace (níže) | **potvrzeno** na modelu 94 (ScanWatch 2), verze 0.2.29, podle nositele běžela aplikace Withings: trojka mlčela, po čtyřce přihlášení i všech šest řad, druhé čtení navázalo |
| Zavibrování (`2490`) a vypnutí upozornění (`2345`) | **nevyzkoušeno**, druhé popsáno na ScanWatch 2 v scanwatch-offline |
| Upozornění z telefonu: služba v telefonu, texty, ikony, hovory | testy s napodobenými hodinkami; postup pozoroval autor scanwatch-offline na ScanWatch 2 |
| Komu hodinky dají přednost, když upozornění nabízí i aplikace Withings | **nevyzkoušeno**, viz níže |
| Vliv čtení po 15 minutách na výdrž hodinek | **nezměřeno** |

## Jak to funguje

- Klíč se jednou načte z účtu se stávající relací (bez nového přihlášení), nebo ho uživatel opíše. Leží jen v úložišti
  tajemství; do logu, diagnostiky ani zálohy nejde.
- Hodinky se poznají podle ohlášení podepsaného klíčem. Nespárované spojení používá nešifrovanou charakteristiku,
  spárované šifrovanou; totožnost ověřuje výzva a odpověď s klíčem v obou případech.
- Čte se bez mazání. Mění se jen zobrazování upozornění, a to s volbami Upozornění z telefonu a Nerušit podle telefonu (níže). Řádky mají zdroj `WITHINGS_DIRECT`, aby je import z účtu neodstraňoval.
- Přednosti (`WithingsWatchPrecedence`): u kroků platí vyšší hodnota, u nocí, klidového tepu a dechu účet, u denního tepu
  a překrývajících se měření SpO2 hodinky.
- EKG, tréninky a skóre spánku chodí dál jen z účtu.

## Vedle běžící aplikace Withings

- Aplikace Withings drží s hodinkami stálé spojení. Pulse4 proto nejdřív hledá hodinky mezi zařízeními, která už telefon
  spojená má, a připojí se k nim přes stejné spojení (Android ho mezi aplikacemi sdílí). V okolí hledá až potom.
- Hodinky mluví po více charakteristikách. Podle scanwatch-offline používá aplikace Withings u spárovaných hodinek čtyřku.
  Pulse4 zkusí nejdřív trojku, kde se zprávy s aplikací Withings nepotkají, a po přečtení její odběr zase vypne. Model 94 po ní
  na spárovaném spojení mlčí. Kanál, po kterém hodinky odpověděly, si Pulse4 pamatuje a příště začne jím. Pětka je tunel k serveru Withings, na tu se nesahá.
- Když trojka neodpoví, zkusí se čtyřka: počká se na chvíli ticha, odběr aplikace Withings se nemění, na žádosti hodinek
  o synchronizaci odpovídá dál jen ona a Pulse4 synchronizaci neukončuje. Odpovědi na čtení tu uvidí obě aplikace.
- Odpojením Pulse4 spojení aplikace Withings nekončí.

## Hledání a Nerušit podle telefonu

- **Hledání** používá radar společný s Garminem (`WatchFinder`). Měří signál otevřeného spojení a hodinky nechá vibrovat
  příkazem `2490` s položkou `2511` (`zapnuto ms u16, pauza ms u16, opakování u8`). Když se na spojení aplikace
  Withings s hodinkami nejde domluvit, měří se jen jeho signál a hodinky nevibrují.
- **Nerušit.** Příkaz pro vlastní režim Nerušit v hodinkách není znám. Proto se na dobu režimu telefonu vypnou upozornění
  z telefonu (`2345`, položka `2346` = 0 nebo 1; čtení `2353`) a potom se vrátí. Upozornění, která měl uživatel vypnutá
  už předtím, zůstanou vypnutá. Upozornění samotných hodinek (třeba na nepravidelný tep) a budíky se nemění.
- Hodinky nemají stálé spojení. Dokud proces Pulse4 běží, přepnou se hned po změně režimu, jinak při příštím čtení
  na pozadí, které Android v noci odkládá. Zrychlit by to šlo přístupem k pravidlům Nerušit, ten Pulse4 nežádá.
- Není ověřeno, jestli aplikace Withings upozornění při své synchronizaci sama nezapne.

## Upozornění z telefonu

Volba na kartě hodinek, ve výchozím stavu vypnutá. Aplikace vybírá uživatel, stejně jako u Garminu, ale zvlášť.

- **Stálé spojení** (`WithingsWatchCompanion`, `WithingsWatchService.stay`) drží služba v popředí `BleSessionService`. Na
  hodinky mimo dosah čeká Android sám (`autoConnect`), v okolí se kvůli tomu nehledá. Dokud spojení trvá, jde přes něj i čtení,
  hledání a Nerušit. Na žádosti hodinek mezitím odpovídá `WppStandingLink`.
- **Párování.** Hodinky berou upozornění jen od spárovaného telefonu. Kdo je nastavil aplikací Withings, mívá je spárované;
  jinak karta nabídne „Spárovat hodinky“ a hodinky ukážou kód.
- **Telefon je server.** Nabízí službu `10000057-5749-5448-0037-…`: `59` ohlášení (`událost 0 = nové, 2 = zrušené | 2 | druh |
  počet | číslo u32 BE`), `58` žádost hodinek o texty (čísla BE), `5a` odpověď (čísla LE). Hodinky si odběr zapnou po
  příkazu `2345` s položkou `2346` = 1. Zprávy skládá `WithingsNotices`.
- **Ikona.** Hodinky se na ni ptají příkazem `2404`; odpovídá se jednobarevným obrázkem. Jméno aplikace má příponu `-pulse4`,
  aby Pulse4 neodpovídalo na upozornění aplikace Withings.
- **Hovor** se hlásí, jen dokud zvoní. Přijmout ani odmítnout ho z hodinek nejde.
- **Zabezpečení.** Obsluhují se jen spárované hodinky, charakteristiky vyžadují šifrované spojení. To je přísnější než
  scanwatch-offline, na hodinkách proto nevyzkoušené. Texty zůstávají jen v paměti, do logu nejdou.
- **Vedle aplikace Withings** jsou v telefonu dvě služby se stejným označením. Hodinky si mohou vybrat obě (upozornění přijdou
  dvakrát), nebo jen jednu. Karta pozná, jestli si o upozornění řekly Pulse4.
- Smazání na hodinkách telefon nepozná, v popisu protokolu taková zpráva není.

## Diagnostika Withings

Řádky `WATCH`: `KEYS account=…,list=…,devices=…,keys=…,models=…` (stavy a počty, nikdy klíč), `join 3 ok`, `join 4 failed(…)`
(připojení vedle aplikace Withings, číslo je charakteristika; zapíše se jen změna), `scan none,others=…` (hodinky se neohlásily), `read ok(…)` (počty záznamů podle druhu), `read failed(…)`.
`read` a `scan` jsou čtení spuštěná uživatelem. Čtení na pozadí a po otevření aplikace píšou `auto ok`, `auto none` (hodinky se
neohlásily) nebo `auto failed(…)`, a to jen při změně nebo po novém spuštění aplikace. `link join …` je stálé spojení pro upozornění.
Do verze 0.2.31 se povedené čtení na pozadí nezapisovalo vůbec, takže chybějící řádek neznamená, že se hodinky nečetly.

Řádek `Hodinky:` v hlavičce: poslední povedené čtení, poslední pokus, jestli se právě čte, kanál a stav spojení pro upozornění.

## Původ a licence

Ovládání (`WithingsWatchControl`) podle popisu v [withouthings](https://github.com/teraterre/withouthings) (MIT, Copyright 2026)
a [scanwatch-offline](https://github.com/fnzste/scanwatch-offline) (MIT, Copyright (c) 2026 Franz Stecher); kód je vlastní.

Protokol podle [MitWit](https://github.com/ymollard/mitwit) (commit bb22551). Klíč v účtu popisují
[openwithings](https://github.com/totruok/openwithings) a [withings-local](https://github.com/pierosavi/withings-local),
oba pod licencí MIT. Z Gadgetbridge (AGPLv3) se nic nepřevzalo. Licence MitWit:

```
MIT License

Copyright (c) 2026 Gareth Dwyer

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
