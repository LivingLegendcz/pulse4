# Hodinky Withings přímo přes Bluetooth

Volitelné čtení hodinek řady ScanWatch vedle aplikace Withings, bez čekání na nahrání do účtu. Ve výchozím stavu vypnuté,
zapíná se v Nastavení, Withings. Potřebuje Android 12 a novější.

## Co je a není ověřené

| Věc | Stav |
|---|---|
| Rámce, přihlášení klíčem, čtení, mapování, přednosti zdrojů | testy s napodobenými hodinkami |
| Protokol na ScanWatch 2 | podle autora MitWit, v Pulse4 nevyzkoušeno |
| ScanWatch Nova (stejné označení HWA10) | **nevyzkoušeno** |
| Klíč hodinek z webové relace účtu (`association?action=getbyaccountid`, `kl`) | **nevyzkoušeno**, popsané u vah |
| Hledání hodinek, které jsou zrovna spojené s aplikací Withings | **nevyzkoušeno** |
| Zavibrování (`2490`) a vypnutí upozornění (`2345`) | **nevyzkoušeno**, druhé popsáno na ScanWatch 2 v scanwatch-offline |
| Vliv čtení po 15 minutách na výdrž hodinek | **nezměřeno** |

## Jak to funguje

- Klíč se jednou načte z účtu se stávající relací (bez nového přihlášení), nebo ho uživatel opíše. Leží jen v úložišti
  tajemství; do logu, diagnostiky ani zálohy nejde.
- Hodinky se poznají podle ohlášení podepsaného klíčem. Nespárované spojení používá nešifrovanou charakteristiku,
  spárované šifrovanou; totožnost ověřuje výzva a odpověď s klíčem v obou případech.
- Čte se bez mazání. Mění se jen zobrazování upozornění, a to s volbou Nerušit podle telefonu (níže). Řádky mají zdroj `WITHINGS_DIRECT`, aby je import z účtu neodstraňoval.
- Přednosti (`WithingsWatchPrecedence`): u kroků platí vyšší hodnota, u nocí, klidového tepu a dechu účet, u denního tepu
  a překrývajících se měření SpO2 hodinky.
- EKG, tréninky a skóre spánku chodí dál jen z účtu.

## Hledání a Nerušit podle telefonu

- **Hledání** používá radar společný s Garminem (`WatchFinder`). Měří signál otevřeného spojení a hodinky nechá vibrovat
  příkazem `2490` s položkou `2511` (`zapnuto ms u16, pauza ms u16, opakování u8`). Když hodinky drží aplikace Withings
  a neohlašují se, měří se jen signál jejího spojení a hodinky nevibrují.
- **Nerušit.** Příkaz pro vlastní režim Nerušit v hodinkách není znám. Proto se na dobu režimu telefonu vypnou upozornění
  z telefonu (`2345`, položka `2346` = 0 nebo 1; čtení `2353`) a potom se vrátí. Upozornění, která měl uživatel vypnutá
  už předtím, zůstanou vypnutá. Upozornění samotných hodinek (třeba na nepravidelný tep) a budíky se nemění.
- Hodinky nemají stálé spojení. Dokud proces Pulse4 běží, přepnou se hned po změně režimu, jinak při příštím čtení
  na pozadí, které Android v noci odkládá. Zrychlit by to šlo přístupem k pravidlům Nerušit, ten Pulse4 nežádá.
- Není ověřeno, jestli aplikace Withings upozornění při své synchronizaci sama nezapne.

## Diagnostika Withings

Řádky `WATCH`: `KEYS account=…,list=…,devices=…,keys=…,models=…` (stavy a počty, nikdy klíč), `scan none,others=…,linked=…`
(hodinky se neohlásily), `read ok(…)` (počty záznamů podle druhu), `read failed(…)`.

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
