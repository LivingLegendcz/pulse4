# Hodinky Suunto přímo přes Bluetooth

Čtení hodinek Suunto bez aplikace Suunto, bez účtu a bez serveru. Protokol je v modulu `:suunto-ble` (čistý JVM),
spojení v `SuuntoWatchLink`.

## Co je a není ověřené

| Věc | Stav |
|---|---|
| Rámce, čtení po stránkách i proudem, rozbor tréninku, spánku a denních řad | testy s napodobenými hodinkami a vymyšlenými daty |
| Tentýž protokol na Suunto 9 Baro a Suunto Race | podle autorů obou projektů níže, v Pulse4 **nevyzkoušeno** |
| Ostatní modely (Vertical, Race S, 9 Peak, 5 a další) | **nevyzkoušeno**, nikdo nepotvrdil |
| Ambit, Traverse a starší | jiný protokol, **neumíme** |
| Párování z Androidu | podle PolkuSync na Pixelu 10 Pro, v Pulse4 **nevyzkoušeno** |
| Kola (ruční, automatická, intervaly) | předpoklad: čas souhrnu kola je jeho konec; neviděl ho ani jeden z projektů |
| Opravy výšky, odmítnutí neúplného přenosu | testy; délka dat v seznamu tréninků potvrzená jen na dvou modelech |

## Co hodinky dávají

- **Tréninky:** trasa, tep, rychlost, výška, kadence, výkon, vzdálenost, pauzy, kola, zóny tepu, energie, tréninkový efekt;
  u novějších i kontakt se zemí a vertikální pohyb.
- **Denní data:** kroky, energie z pohybu a tep po 10 minutách; hodinky si pamatují asi týden.
- **Spánek:** novější modely fáze, HRV, SpO2 a hodnocení. Suunto 9 Baro dělí noc na úseky a zná jen délku, hluboký spánek
  a tep; fáze se tam nedomýšlejí.
- **Zdroje (Resources)** v procentech po půl hodině.

## Jak to funguje

- Hodinky si pamatují **jediné spárování**. Kdo je chce číst v Pulse4, musí je odebrat z aplikace Suunto a z nastavení
  Bluetooth v telefonu; potom přestane fungovat aplikace Suunto, a naopak.
- Po spojení si hodinky samy řeknou o párování a ukážou kód. Na pozadí se nikdy nepáruje, jen čte.
- Přenos je pomalý, podle popisu kolem 4 kB/s, hodinový trénink trvá skoro minutu. Proto jdou napřed denní data a spánek,
  potom tréninky od nejnovějšího, a každý se ukládá hned.
- Tabulka polí se čte u každého tréninku znovu, protože se liší podle verze hodinek. Je v ní sériové číslo, a tak se
  nikam neukládá; do diagnostiky nejde ani číslo tréninku (je to čas jeho začátku).
- Trénink s neúplným přenosem se neuloží a zkusí se příště.
- **Najít hodinky** (`WatchSignalSearch`) jen měří signál: spojení, které drží aplikace výrobce, jinak ohlašování hodinek.
  Rozezvonit je Pulse4 umí, jen když na otevřeném spojení nabízejí standardní Find Me. Jiný
  způsob zvonění u Suunta neznáme. Hodinky se poznají podle adresy. **Nevyzkoušeno na hodinkách.**

## Zápis do hodinek

Pulse4 jen čte, s jednou výjimkou: spánek hodinky nevydají jako odpověď, ale na požádání ho zapíšou do dočasného souboru
`mdsSlp.sbm`. Ten se po přečtení smaže, i když čtení selže, stejně jako to dělá aplikace výrobce. Název souboru i cesty jsou
v kódu pevné. Tréninky ani nastavení se nemění.

Bez aplikace Suunto proto hodinky nedostanou novou verzi, mapy, trasy, upozornění ani předpověď drah družic
(první určení polohy pak trvá déle). Čas se po úplném vybití musí nastavit ručně nebo z GPS.

## Kdy a co se ukládá

Ukládání, přednost zdrojů a plánování dělá společná část značek (`:brand-watch`, `BrandSourceService`); převod je v
`SuuntoBrandRead`, hledání a párování v `SuuntoWatchLink`.

- Na pozadí nejčastěji jednou za hodinu a nejvýš pět tréninků naráz, na přání všechny nové. Nejnovější jdou první.
- Uloží se kroky, aktivní kalorie, tep, zdroje energie (jako Body Battery), spánek, noční HRV, kvalita spánku a tréninky s trasou.
  Klidový tep ani SpO2 se neukládají: hodinky dávají jen nejnižší tep a nejvyšší SpO2 noci, což je jiný údaj.
- Trénink, který se třikrát nepodařil, už se na pozadí nezkouší, jen na přání. Nepovedená denní data se znovu čtou od téhož dne,
  také nejvýš třikrát.
- Nejstarší den v paměti hodinek bývá neúplný. Jeho součet se neukládá, aby nepřepsal dřívější úplný.

## Kdo chce zůstat u aplikace Suunto

Podle nápovědy výrobce jde trénink z aplikace Suunto vyvézt jako FIT. V Pulse4 se načte stejným importem souboru jako
jakýkoli jiný FIT (Aktivity); se skutečným souborem ze Suunta to **není vyzkoušené**. Hodinkám spárovaným s aplikací Suunto
Pulse4 nevadí a nic z nich nečte. Oficiální rozhraní Suunta (apizone.suunto.com) je jen pro firmy a organizace.

## Původ a licence

Popis protokolu i postupy pocházejí ze dvou projektů s licencí MIT; kód v Pulse4 je napsaný znovu, místy podle jejich postupu:

- [PolkuSync](https://github.com/tix0815/polkusync) (commit 03f2e63), Copyright (c) 2026 PolkuSync contributors,
- [harbour-suuntosync](https://github.com/jarnose/harbour-suuntosync) (commit e2e3250), Copyright (c) 2026 Jarno.

Bajty úvodního pozdravu, čísla bloků spánku a čísla sportů jsou z harbour-suuntosync. Rozbalení je vlastní zápis formátu
[heatshrink](https://github.com/atomicobject/heatshrink).

> Permission is hereby granted, free of charge, to any person obtaining a copy
> of this software and associated documentation files (the "Software"), to deal
> in the Software without restriction, including without limitation the rights
> to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
> copies of the Software, and to permit persons to whom the Software is
> furnished to do so, subject to the following conditions:
> 
> The above copyright notice and this permission notice shall be included in all
> copies or substantial portions of the Software.
> 
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
> IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
> FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
> AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
> LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
> OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
> SOFTWARE.
