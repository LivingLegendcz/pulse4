<div align="center">

# Pulse4

**Osobní biometrický a fitness hub pro Android s důrazem na soukromí a nezávislost na cloudu**

[![English](https://img.shields.io/badge/English-232A3B?style=for-the-badge)](README.md)
[![Čeština](https://img.shields.io/badge/Čeština-0284C7?style=for-the-badge)](README.cs.md)
[![Deutsch](https://img.shields.io/badge/Deutsch-232A3B?style=for-the-badge)](README.de.md)
[![Español](https://img.shields.io/badge/Español-232A3B?style=for-the-badge)](README.es.md)
[![Français](https://img.shields.io/badge/Français-232A3B?style=for-the-badge)](README.fr.md)
[![简体中文](https://img.shields.io/badge/简体中文-232A3B?style=for-the-badge)](README.zh.md)

---

[![Android](https://img.shields.io/badge/Platform-Android%209%2B%20(minSdk%2028)-3DDC84.svg?style=flat&logo=android&logoColor=white)](https://android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-7F52FF.svg?style=flat&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/UI-Jetpack%20Compose%20M3-4285F4.svg?style=flat&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![Tests](https://img.shields.io/badge/Unit%20Tests-393%2B%20Passed-10B981.svg?style=flat)](app/src/test)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg?style=flat)](LICENSE)

</div>

Pulse4 je osobní a rodinná Android aplikace pro sjednocení tělesných metrik, sportovních aktivit a regenerace z ekosystémů **Garmin** a **Withings**. **Nemá vlastní server**, účty ani předplatné. Zdravotní data jsou v šifrované databázi (SQLCipher) v telefonu uživatele. Pro stažení dat se aplikace přihlašuje k vašim vlastním účtům Garmin a Withings přímo z telefonu, takže cloudy těchto výrobců vaše přihlášení vidí; přihlašovací údaje a relace, které si aplikace ponechává, jsou uložené jen v telefonu. Podrobnosti jsou v [zásadách ochrany soukromí](docs/PRIVACY.cs.md).

> **Není to zdravotnický prostředek.** Pulse4 je aplikace pro kondici a životní styl. Není zdravotnickým prostředkem a neslouží k diagnostice, léčbě ani prevenci žádného onemocnění. EKG a další hodnoty pocházejí z vašich zařízení a zobrazují se jen pro informaci.

Sdílení vybraných údajů mezi členy rodiny či sportovní skupiny probíhá decentralizovaně přes kryptografickou síť **Reticulum Mesh / LXMF**.

---

## Hlavní funkce

### 1. Ekosystém Withings (Váhy & Zdraví)
- **Přímé připojení bez vývojářského účtu:** Plnohodnotná synchronizace přes oficiální webové rozhraní bez nutnosti platit API poplatky nebo hostovat callback server.
- **Kompletní složení těla:** Tělesná hmotnost, svalová hmota, tělesný tuk, hydratace (voda v těle), minerální kostní hmota a viscerální tuk.
- **Segmentální analýza těla:** Detailní rozpad svalů a tuku v končetinách a trupu (pravá/levá ruka, trup, pravá/levá noha), procentuální podíly z celku a výpočet bilaterální symetrie končetin (rozdíl v %).
- **Elektrokardiogram (ECG):** Záznamy z elektrod Withings Body Scan a hodinek ScanWatch, klasifikace srdečního rytmu (sinusový rytmus vs. fibrilace síní AFib), srdeční tep a délka intervalu QTc v milisekundách.
- **Spolehlivý tichý keepalive:** Automatické prodlužování webové relace na pozadí a 1-klikové rychlé obnovení bez nutnosti procházet výběry profilů.

### 2. Ekosystém Garmin (Aktivity & Regenerace)
- **Komplexní biometrie:** Noční variabilita tepu (HRV / rMSSD), klidová srdeční frekvence ve spánku, Body Battery (0–100), celodenní fyziologický stres, SpO2 a dechová frekvence.
- **Tréninky a telemetrie:** Detailní telemetrie běžeckých i cyklistických aktivit – okamžitá a potenciální výdrž (Stamina), běžecká dynamika (kadence, vertikální oscilace, vertikální poměr, doba kontaktu se zemí GCT, vyvážení L/P nohy), zóny srdečního tepu a Performance Condition.
- **Editor a export tréninků:** Plánování strukturovaných fázových tréninků a jejich přímý export do hodinek Garmin.
- **Garmin přímo z hodinek (experimentální):** Čtení FIT souborů (aktivity, monitoring, spánek, HRV) přímo z hodinek přes vlastní Bluetooth LE, bez Garmin Connect a cloudu. Viz [docs/garmin-ble.md](docs/garmin-ble.md).

### 3. Vysoké rozlišení a nová vizualizace (Jetpack Compose M3)
- **Vysoká granularita křivek (±100 g až 500 g):** Nezávislé škálování křivek (`MultiSeriesLineChart`) s minimálním oknem 0,80 kg – denní 200g změny tvoří 25 % výšky grafu a neztrácí se v ploché lince.
- **Odečet delty v gramech:** Okamžité vyčíslení změn oproti předchozímu měření přímo v gramech (`+200 g`, `-500 g`, `±0 g`) a interaktivní dotykový HUD.
- **Skládaný graf složení váhy:** Společný plošný graf celkové váhy s vrstvami svalstva a tuku pod křivkou, s možností přepnutí na detailní samostatné karty.
- **Kompaktní multi-dropdown filtry:** Pohodlný výběr metrik s checkboxy, hotové kombinace (Regenerace, Srdce & ECG, Složení těla) a volba časového okna (7d–365d).
- **Čisté grafy bez dlouhých textů:** Veškeré popisy a interpretace metrik jsou přístupné pod informačním tlačítkem `ⓘ`, plátna grafů zůstávají přehledná.
- **Atmosférický vizuální design:** Dynamická fotopozadí na kartách přehledu Dnes i v aktivitách (běh, chůze, turistika, plavání, síla).

### 4. Decentralizované sdílení (Reticulum Mesh)
- **Zero Cloud Architecture:** Žádná centrální databáze ani server třetí strany.
- **Kryptografické P2P šifrování (E2EE v3):** Identitní klíče Curve25519/Ed25519 s efemérním X25519 klíčem odesílatele pro každou zprávu (ephemeral-static ECIES, ochrana minulých zpráv při kompromitaci klíče odesílatele) a minimalizací metadat uvnitř obálky; přenos vybraných metrik a souhrnů probíhá přes protokol LXMF přímo mezi zařízeními.
- **Granulární oprávnění:** Uživatel přesně určuje, jaké metriky s kým sdílí (např. pouze regenerace pro trenéra, kompletní souhrn pro partnera).

---

## Architektura projektu

Projekt je koncipován jako modulární monorepo s čistým oddělením doménové logiky od Android frameworku:

```
pulse4/
├── domain/                      # Ryzí Kotlin: biometrické entity, metriky, jednotky, časová pásma, dedup
├── analytics/                   # Běžecká dynamika, stamina, pohybový čas, výškové profily, P25/P75 pásma
├── connector-garmin-personal/   # Garmin Connect sync engine, správa relací, stahování FIT
├── garmin-ble/                  # Přímé BLE spojení s Garmin hodinkami (GFDI, přenos FIT), simulátor, rozbor záznamu
├── suunto-ble/                  # Přímé BLE spojení s hodinkami Suunto (tréninky, spánek, denní data), simulátor v testech
├── connector-withings/          # Withings Web sync engine, měření váhy, segmentální složení, ECG
├── connector-coros/             # Účet Coros: přihlášení v prohlížeči, čtení dat, trénink do kalendáře
├── sync-protocol/               # Reticulum / LXMF šifrovaná obálka, idempotence, outbox fronta, ACK
├── sharing-policy/              # Granulární bezpečnostní pravidla, zóny soukromí, projekce sdílení
├── ui-logic/                    # Prezentační logika nezávislá na frameworku (testovatelná na JVM)
├── app/                         # Android aplikace (Jetpack Compose M3, Room SQLCipher, Keystore, native RNS)
└── pulse4-vault/                # Vývojová dokumentace, Obsidian vault, architektonické rozhodnutí
```

---

## Znalostní vault (`pulse4-vault/`)

Živá dokumentace projektu je Obsidian vault: zadání, architektura, vývojové deníky ke každému vydání, slepé uličky (zamítnutá řešení) a audity. **Před netriviální změnou ho přečtěte a po každém vydání ho aktualizujte.**

- **Umístění:** `pulse4-vault` je symlink na `../pulse4-vault`, samostatný git repozitář (větev `master`). V `.gitignore` tohoto repa je ignorovaný, změny vaultu proto commitujte přímo ve vaultu.
- **Začněte zde:** `00 - Přehled & Rozcestník/00 - INDEX (MOC).md` (mapa obsahu a pravidla údržby), pak `01 - Stav Projektu a Přejímací Brány.md` (aktuální verze, výsledky testů, otevřená rizika).
- **Před prací:** přečtěte poslední deník v `03 - Historie & Evoluce Změn/` a projděte `04 - Slepé Uličky & Zamítnutá Řešení/`, ať se neopakují zamítnutá řešení.
- **Po každém vydání (`vX.Y.Z`):** přidejte deník `03 - Historie & Evoluce Změn/NN - Vývojový Deník - … (Verze X.Y.Z).md`, odkaz do INDEXu a aktualizujte poznámku se stavem projektu.

---

## Požadavky a sestavení

- **Android Studio:** Ladybug / Meerkat (nebo novější)
- **JDK:** OpenJDK 17
- **Android SDK:** minSdk 28 (Android 9+) (Target Android 14/15/16)
- **Fyzické testovací zařízení:** Vyžadována podpora 64-bit ARM (arm64-v8a) pro kryptografické nativní knihovny.

### Sestavení z příkazové řádky:

```bash
# Nastavení cesty k JDK 17 a Android SDK
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

# Spuštění unit testů (testů napříč všemi moduly)
./gradlew testDebugUnitTest

# Sestavení debug APK
./gradlew assembleDebug

# Instalace na připojené zařízení
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## Bezpečnost & Soukromí

1. **Šifrování v klidu:** Databáze Room je šifrována pomocí **SQLCipher** (AES-256). Šifrovací klíč je generován kryptograficky bezpečným generátorem a uložen v **Android Keystore** chráněném hardwarem (TEE / StrongBox).
2. **Žádný sběr telemetrie:** Aplikace neobsahuje Firebase Analytics, Crashlytics ani žádný jiný sledovací SDK kód.
3. **P2P transport:** Síťová komunikace přes Reticulum nepoužívá IP adresy ani telefonní čísla; identity jsou odvozeny z asymetrických ed25519 klíčů.

### Známé a přijaté riziko: přístup ke Garmin Connect

Oficiální Garmin Personal API nedává všechno, co Pulse4 zobrazuje (např. podrobná data aktivit a export tréninků), proto Pulse4 používá **obojí**: oficiální API i stejné endpointy Garmin Connect jako mobilní aplikace Garminu. Tato druhá cesta se přihlašuje OAuth consumer klíčem a DI client ID mobilní aplikace Garmin Connect (`ExtendedGarminApi.kt`, veřejně známé hodnoty, které používá i knihovna `garth`). Jde o vědomé rozhodnutí, ne o uniklé tajemství projektu. Důsledky:

- Garmin může tyto hodnoty kdykoli změnit nebo zablokovat; rozšířené funkce Garminu pak do aktualizace aplikace nepůjdou, oficiální Personal API ale poběží dál.
- Použití identity mobilní aplikace může být v rozporu s podmínkami Garminu; uživatel to zapíná vědomě přihlášením ke Garmin Connect v aplikaci.
- Heslo ke Garminu se nikdy neukládá; uchovávají se jen tokeny relace, zapečetěné v Android Keystore.

Úplné [Zásady ochrany osobních údajů](docs/PRIVACY.cs.md) ([English](docs/PRIVACY.md)) a [otevřené právní a distribuční body](docs/PRIVACY_OPEN_ITEMS.md).

---

## Licence

Projekt je licencován pod licencí [Apache 2.0](LICENSE).
