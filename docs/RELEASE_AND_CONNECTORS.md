# Pulse4 – Release Pipeline & Konektory (Withings / Garmin)

Tento dokument shrnuje architekturu CI/CD publikace do Google Play a mechanismy trvalé synchronizace pro Withings a Garmin bez třetích stran.

---

## 1. CI/CD a Release Pipeline pro Google Play

Konfigurace je v [`.github/workflows/android-build.yml`](../.github/workflows/android-build.yml) a [`.github/dependabot.yml`](../.github/dependabot.yml).

### Pravidla vydávání nové verze
* **Tag:** `vMAJOR.MINOR.PATCH` (např. `v0.1.6`)
* **Název GitHub Release:** přesně `Pulse4 MAJOR.MINOR.PATCH` (např. `Pulse4 0.1.6`)
* **Automatický výpočet verze na runneru:**
  * `versionName` = `MAJOR.MINOR.PATCH` (např. `0.1.6`)
  * `versionCode` = `MAJOR * 1_000_000 + MINOR * 1_000 + PATCH` (např. `1006`)
  * Změna verze v `app/build.gradle.kts` se provádí pouze na runneru při buildu (necommituje se zpět do Gitu).
* **Poznámky k vydání (`whatsnew-cs-CZ`):**
  * Text z těla GitHub Release se automaticky ořezává na **max. 500 znaků včetně koncového `\n`** (limit Google Play API).

### Fronta běhů (Concurrency)
* `pulse4-ci`: pro `push` a `pull_request` (`cancel-in-progress: false` – běhy se řadí postupně za sebou, aby nevznikaly kolize).
* `pulse4-google-play`: pro `release` (`cancel-in-progress: false` – publikace do Google Play běží vždy jen jedna).
* **Dependabot:** nastaven na `monthly`, `open-pull-requests-limit: 1` a seskupený do společných PR (`groups`), aby nezahltil frontu akcí.

### Ověřovací a bezpečnostní kroky
1. **`verify` job:**
   * `./gradlew test :app:assembleDebug :app:lintDebug detekt koverXmlReportCi koverHtmlReportCi` (unit testy všech 14 JVM modulů a modulu `:app`, debug APK, Android Lint, detekt a pokrytí Kover včetně `:app`).
   * **Poznámka ke stabilitě CI:** testy běží pod instrumentací Kover (zpomaluje těsné kryptografické smyčky). Pravděpodobnostní PoW testy (`RnsStampsTest`) proto používají explicitní `maxAttempts` a `maxDurationMs = 0L` (bez časového limitu) a výchozí `LxmfStamper.defaultMaxAttemptsForCost` používá násobek `16× 2^cost` (místo `8×`), aby vydání náhodně neselhávalo na chvostu rozdělení. Při ručním zvýšení verze v `app/build.gradle.kts` před `gh release create` se commit posílá se `[skip ci]`, aby zbytečně nespouštěl duplicitní `push` běh těsně před `release` workflow.
2. **`publish` job** (pouze pokud `verify` projde a tag je `vX.Y.Z` s názvem `Pulse4 X.Y.Z`):
   * **Google Play Version Guard:** přes OIDC (Workload Identity Federation, bez statických JSON klíčů) ověří nejvyšší nahraný `versionCode` v Google Play a zamítne duplicitní/nižší číslo.
   * **Podpis a ověření AAB:** obnoví upload keystore ze GitHub Secrets do `$RUNNER_TEMP`, sestaví `:app:bundleRelease`, ověří podpis přes `jarsigner -verify` a existenci `mapping.txt`.
   * **Publikace:** nahraje podepsaný `.aab` a `mapping.txt` na track `internal`.

### Vydání bez CI a kontrola před vydáním
* Když CI není k dispozici (například vyčerpané minuty), postupuje se podle [`RELEASE_CHECKLIST.md`](RELEASE_CHECKLIST.md): lokální `bundleRelease`, podpis, ruční nahrání a ruční regresní kontrola.
* Texty a odpovědi pro formuláře Play Console (Bezpečnost údajů, služby v popředí, zdravotní aplikace, Families) a text záznamu v obchodě jsou v [`PLAY_DECLARATIONS.md`](PLAY_DECLARATIONS.md). Co aplikace dělá na pozadí, popisuje [`BACKGROUND_WORK.md`](BACKGROUND_WORK.md).

---

## 2. Withings – Trvalé automatické udržování relace

Veškerá komunikace probíhá přímo mezi telefonem a servery Withings (`account.withings.com`, `scalews.withings.com`) bez jakékoliv vlastní proxy nebo třetí strany.

* **HTTP/2 `Set-Cookie` oprava ([`WebConnector.kt`](../connector-withings/src/main/kotlin/app/pulse4/withings/WebConnector.kt)):**
  * Hlavička `Set-Cookie` se čte bez ohledu na velikost písmen (`ignoreCase = true`), protože HTTP/2 vrací `set-cookie` malými písmeny.
  * `session?action=extend` se nevolá (relaci nejspíš zkracovalo, viz [`withings.md`](withings.md)); každých 30 minut se platnost jen ověří levným čtením.
* **Trvalý šifrovaný Cookie Vault ([`WithingsDirectAuth.kt`](../app/src/main/kotlin/app/pulse4/android/di/WithingsDirectAuth.kt)):**
  * Kompletní cookies (včetně dlouhodobých důvěryhodných cookies zařízení a SSO) se ukládají do `SecretStore` (`withings.web.cookiejar`, šifrováno Android Keystore).
  * Při obnově se maže pouze expirovaný `session_key` a dočasné workflow cookies; důvěryhodné cookies zůstávají zachovány.
* **Vícestupňové tiché obnovení v `renewSession()` ([`WeightServices.kt`](../app/src/main/kotlin/app/pulse4/android/di/WeightServices.kt), [`WithingsSessionCoordinator.kt`](../app/src/main/kotlin/app/pulse4/android/di/WithingsSessionCoordinator.kt)):**
  1. `webClient.checkSession(...)` (levné ověření přes `scalews.withings.com`). Pravidelné ověření tady končí; další kroky dělá jen import nebo tlačítko „Synchronizovat“.
  2. `directAuth.trySilentSsoRefresh()` (tiché SSO přes dlouhodobé cookies na `account.withings.com` – bez odesílání hesla).
  3. Jen když si uživatel zapnul „Pamatovat heslo pro automatické obnovení“ (**ve výchozím stavu vypnuto**): `loginPassword(..., background = true)` se zapamatovaným heslem z `WithingsPasswordVault`, na pozadí nejvýše přibližně jednou za 6 hodin. Heslo tedy v tomto případě odchází na `account.withings.com` i bez otevřené aplikace; zásady ochrany soukromí to uvádějí v oddílu 5.2.
  * Bez zapamatovaného hesla se `loginPassword(...)` na pozadí nevolá. Heslo se neukládá při 2FA (`resumeDirectMfa`). Při selhání obnovy se auto-obnova pozastaví (circuit-breaker), dokud se uživatel nepřihlásí ručně.
  * Udržování relace běží v úloze WorkManageru (`ImportWorker`), ne ve službě v popředí; ve spánku telefonu se odkládá (viz [`BACKGROUND_WORK.md`](BACKGROUND_WORK.md)).
  * Tombstoning (`idsInForAccount`) je omezen jen na aktivní `accountId` a vynechává CSV a rodinné váhy.
  * Celý proces je chráněn zámkem `renewLock` a napojen i do `WithingsWebFetcher.refreshSession()`.

---

## 3. Garmin – SSO přihlášení a synchronizace

* **Robustní SSO & MFA ([`ExtendedGarminApi.kt`](../app/src/main/kotlin/app/pulse4/android/reticulum/ExtendedGarminApi.kt)):**
  * Parser všech `<input type="hidden">` a `<meta name="_csrf">` nezávislý na pořadí atributů.
  * Všechny HTTP odpovědi jsou bezpečně uzavírány přes `.use {}`.
  * Podpora nativních `GarminExtTokens` i Garth Base64 dumpů (`W3...`).
* **Synchronizace metrik a aktivit ([`Services.kt`](../app/src/main/kotlin/app/pulse4/android/di/Services.kt), [`garmin_endpoints.json`](../app/src/main/assets/garmin_endpoints.json)):**
  * `maxRangeDays: 27` u endpointů s 28denním limitem (`STEPS`, `STRESS`, atd.), aby rozsah `{from}..{to}` nikdy nepřekročil 28 kalendářních dní včetně.
  * Spánek a dech (`/sleep-service/sleep/dailySleep?date={from}`) sdílí jednu HTTP odpověď na den a extrahují délku, skóre, fáze (`SLEEP_DEEP`, `SLEEP_LIGHT`, `SLEEP_REM`, `SLEEP_AWAKE`), počet probuzení (`SLEEP_AWAKE_COUNT`), zdřímnutí (`SLEEP_NAP`) a noční dechovou frekvenci (`RESPIRATION`). `ResponseMapper` prefixuje `externalId` názvem metriky a rozbaluje i kořenové `JsonArray`.
  * `smartHttp.get` převádí `404`/`204` na prázdnou odpověď před případným fallbackem a při `429` nespouští duplicitní dotaz.
  * Dvoufázový import aktivit: rychlé uložení až 1000 souhrnů v jedné Room transakci + okamžité stažení FIT tras pro nové aktivity; již uložené ne-GPS aktivity se při inkrementálním syncu nestahují znovu.

---

## 4. Zobrazení verze v aplikaci

* **Nastavení ([`SettingsHubScreen.kt`](../app/src/main/kotlin/app/pulse4/android/ui/SettingsHubScreen.kt)):** verze v hlavičce konzole (`vX.Y.Z`) a karta *O aplikaci · Sestavení* (po klepnutí zkopíruje diagnostiku do schránky). Karta obsahuje také upozornění, že aplikace není zdravotnický prostředek, a odkaz na zásady ochrany soukromí.
* **Hlavní obrazovka ([`PersonalScreens.kt`](../app/src/main/kotlin/app/pulse4/android/ui/PersonalScreens.kt)):** decentní patička `Pulse4 vX.Y.Z (versionCode)` na konci obrazovky *Dnes*.
