# Hodinky Polar přímo přes Bluetooth

Čtení hodinek Polar bez účtu a bez serveru, přes oficiální [Polar BLE SDK](https://github.com/polarofficial/polar-ble-sdk)
9.1.0. Přidávají se v Nastavení, Další hodinky. Společná část pro další značky je v modulu `brand-watch`
a v `app/.../android/brand`.

## Co je a není ověřené

| Věc | Stav |
|---|---|
| Převod dat, ukládání, přednosti zdrojů, opakování po chybě | testy s napodobenými hodinkami |
| Spojení se skutečnými hodinkami, čtení na pozadí, vliv na výdrž | **nevyzkoušeno** |
| Spánek, kroky, kalorie, tep po celý den, noční zotavení, teplota, SpO2 | výrobce je popisuje u Vantage V3 a M3, Grit X2, Grit X2 Pro a Street X |
| Tréninky s trasou a tepem | výrobce je popisuje jen u náramků 360 a Loop, u hodinek **nevyzkoušeno** |
| Pacer, Pacer Pro, Ignite 3 | podle výrobce převážně jen živá data; aplikace pak řekne, že data nevydají |
| Čtení vedle aplikace Polar Flow | výrobce ho nezaručuje, Flow má být při čtení úplně zavřená |
| Poslání tréninku do hodinek | SDK ho neumí |

## Jak to funguje

- Čte se jen; SDK umí i mazat, ale `PolarWatch` to nenabízí. Čas v hodinkách se nemění.
- Na pozadí se čtou jen hodinky spárované s telefonem, aby nečekaně nevyskočila výzva k párování.
- SDK smí v procesu běžet jen jednou, proto žije po dobu jednoho hledání nebo čtení.
- Údaj, který hodinky třikrát po sobě nevydají, se dál nepočítá za chybu. Trénink se potom už nezkouší.
- Hrudní pásy se v nabídce neukazují (`hasSAGRFCFileSystem`), nemají co číst.
- **Najít hodinky** (`WatchSignalSearch`) jen měří signál: spojení, které drží aplikace výrobce, jinak ohlašování hodinek.
  Rozezvonit je Pulse4 umí, jen když na otevřeném spojení nabízejí standardní Find Me. SDK zvonění nenabízí.
  Hodinky se poznají podle čísla na konci názvu. **Nevyzkoušeno na hodinkách.**

- SDK si ukládá seznam modelů do sdílené složky Dokumenty/PolarConfig. Pulse4 svou kopii po čtení zase smaže.
- SDK používá Gson a reflexi; pravidla v `app/proguard-rules.pro` nemazat, chyba by byla vidět jen ve vydané verzi.

## Výklad dat, který nemusí sedět

- Čísla sportů: výrobce dokládá jen 1 (běh), 2 (kolo) a 16 (jiný venku). Ostatní se uloží jako jiná aktivita
  s názvem z hodinek a číslo se zapíše do diagnostiky, aby šlo doplnit.
- Čas bodů trasy se bere jako UTC; kdyby hodinky psaly čas GPS, trasa by byla posunutá o 18 s.
- Kalorie z pohybu, tréninku a klidu se berou jako tři oddělené části.
- Klidový tep je průměr prvních hodin spánku (Nightly Recharge), ne nejnižší tep.
- Tep po celý den je v klidu průměr za 5 minut, při vysoké zátěži po sekundách.

## Diagnostika

Řádky `PolarWatch` a `PolarDriver`: `nearby: N, with files: M` (kolik zařízení se našlo a kolik vydává data),
`features: […]` (co hodinky nabídly), `… not read` (který údaj nešel přečíst), `sport id N has no name`.

## Původ a licence

SDK má vlastní [licenci](../app/src/main/assets/licenses/polar-ble-sdk.txt) (Polar SDK Limited License): zdarma i pro
veřejnou aplikaci, šíří se jen přeložené spolu s aplikací. Zdrojové kódy ani popis souborů z SDK sem nekopírovat.
Název Polar se smí použít jen k označení hodinek, ne v názvu nebo propagaci aplikace, a aplikace nesmí naznačovat
spojení s výrobcem. Knihovna se stahuje z JitPacku, její otisk hlídá `gradle/verification-metadata.xml`.
