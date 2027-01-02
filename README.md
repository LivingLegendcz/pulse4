<div align="center">

# Pulse4

**Privacy-first, serverless personal fitness, biometric & activity hub for Android**

[![English](https://img.shields.io/badge/English-0284C7?style=for-the-badge)](README.md)
[![Čeština](https://img.shields.io/badge/Čeština-232A3B?style=for-the-badge)](README.cs.md)
[![Deutsch](https://img.shields.io/badge/Deutsch-232A3B?style=for-the-badge)](README.de.md)
[![Español](https://img.shields.io/badge/Español-232A3B?style=for-the-badge)](README.es.md)
[![Français](https://img.shields.io/badge/Français-232A3B?style=for-the-badge)](README.fr.md)
[![简体中文](https://img.shields.io/badge/简体中文-232A3B?style=for-the-badge)](README.zh.md)

---

[![Android](https://img.shields.io/badge/Platform-Android%209%2B%20(minSdk%2028)-3DDC84.svg?style=flat&logo=android&logoColor=white)](https://android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-7F52FF.svg?style=flat&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/UI-Jetpack%20Compose%20M3-4285F4.svg?style=flat&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![Tests](https://img.shields.io/badge/Unit%20Tests-283%20JVM%20%2B%20110%20App-10B981.svg?style=flat)](app/src/test)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg?style=flat)](LICENSE)

</div>

Pulse4 is an open-source, private Android application designed to unify body metrics, workouts, and autonomic recovery signals from the **Garmin** and **Withings** ecosystems. It has **no server of its own**: no Pulse4 accounts, tracking, or subscription fees. Health observations live in an encrypted database (Room with SQLCipher) on the user's phone. To download your data the app signs in to your own Garmin and Withings accounts directly from the phone, so those vendors' clouds see your sign-in; the credentials and sessions it keeps are stored only on the phone. Details are in the [privacy policy](docs/PRIVACY.md).

> **Not a medical device.** Pulse4 is a wellness and fitness app. It is not a medical device and does not diagnose, treat, cure, or prevent any medical condition. ECG and other values come from your own devices and are shown for information only.

Voluntary sharing of selected biometrics and workouts between family members or training groups is handled in a decentralized fashion using the cryptographic **Reticulum Mesh / LXMF** network.

---

## Core Highlights

### 1. Withings Ecosystem (Smart Scales & Health Sensors)
- **Direct Web Connectivity:** Direct sync through Withings web session endpoints without requiring paid corporate developer accounts or hosting public OAuth callbacks.
- **Full Body Composition Suite:** Total weight, muscle mass, body fat, total body water (hydration), bone mineral mass, and visceral fat index.
- **Segmental Body Analysis:** Segmental muscle and fat distribution across extremities and trunk (right/left arm, torso, right/left leg), percentage breakdown, and bilateral limb symmetry analysis (% discrepancy).
- **Electrocardiogram (ECG):** 1-lead and 6-lead ECG recordings from Withings Body Scan and ScanWatch devices, sinus rhythm classification vs. Atrial Fibrillation (AFib), recorded heart rate, and corrected QTc interval measurement in milliseconds.
- **Automated Silent Session Keepalive:** Background session extension and one-click rapid session renewal without multi-profile picker confusion.

### 2. Garmin Ecosystem (Activities & Recovery)
- **Deep Biometric Telemetry:** Overnight Heart Rate Variability (HRV / rMSSD), nocturnal resting heart rate (RHR), Garmin Body Battery (0–100), all-day stress scores, SpO2, and respiration rate.
- **Advanced Running & Endurance Analytics:** Real-time & potential Stamina metrics, complete Running Dynamics (cadence, vertical oscillation, vertical ratio, ground contact time GCT, ground contact time balance L/R), heart rate zones, and Performance Condition baseline tracking.
- **Structured Workout Engine (Experimental):** Visual step & interval workout planner with experimental export to Garmin Connect.
- **Garmin directly from the watch (experimental):** Reads FIT files (activities, monitoring, sleep, HRV) straight from the watch over its own Bluetooth LE link, without Garmin Connect or any cloud. See [docs/garmin-ble.md](docs/garmin-ble.md) (Czech).

### 3. High-Resolution Modern UI (Jetpack Compose Material 3)
- **High-Granularity Curve Scaling (±100g to 500g):** Multi-series line charts (`MultiSeriesLineChart`) feature independent dynamic scaling with a minimum 0.80 kg window, ensuring small ±200 g fluctuations occupy 25% of the chart canvas rather than flattening into invisible single-pixel ribbons.
- **Physical Gram Delta Readout:** Precise day-to-day changes formatted in grams (`+200 g`, `-500 g`, `±0 g`) with touch-scrubbing interactive HUD tooltips.
- **Stacked Weight Composition Area Chart:** Layered area chart showing total body mass stacked with muscle and fat strata under the curve, with quick toggles to expand individual metric cards.
- **Compact Multi-Select Dropdowns:** Unified filter bar featuring multi-checkbox metric selection, preset combinations (*Recovery*, *Heart & ECG*, *Body Comp*), and time window selection (7 to 365 days).
- **Clean Clutter-Free Visuals:** Technical metric explanations and physiological interpretations are placed inside dedicated dialogs triggered via `ⓘ` info buttons.
- **Atmospheric Visual Motifs:** Photorealistic thematic background cards for Today dashboard singlestats and activity types (running, walking, hiking, swimming, strength, cycling).

### 4. Decentralized Mesh Sharing (Reticulum Mesh & LXMF)
- **Serverless P2P Architecture:** Zero external application servers or third-party cloud aggregators.
- **End-to-End Cryptography (E2EE v3):** Curve25519/Ed25519 identity keys with a per-message ephemeral sender X25519 key (ephemeral-static ECIES, protecting past messages if sender's key is compromised) and metadata-minimized inner envelopes ensure message authenticity and confidentiality.
- **Granular Field Permissions:** Users selectively grant specific metric visibility on a per-contact basis (e.g. sharing only recovery metrics with a coach, while sharing full telemetry with family).

---

## Modular Architecture

Pulse4 is designed as a clean modular monorepo isolating business rules from Android-specific SDKs:

```
pulse4/
├── domain/                      # Pure Kotlin domain entities, units, timezones, import deduplication
├── analytics/                   # Running dynamics, stamina algorithms, elevation hysteresis, P25/P75 bands
├── connector-garmin-personal/   # Garmin Connect sync engine, session management, FIT download
├── garmin-ble/                  # Direct BLE link to Garmin watches (GFDI, FIT transfer), simulator, capture decoder
├── suunto-ble/                  # Direct BLE link to Suunto watches (workouts, sleep, daily data), simulator in tests
├── connector-withings/          # Withings Web sync engine, body composition, segmental values, ECG
├── connector-coros/             # COROS account: browser sign-in, data import, scheduled workouts
├── sync-protocol/               # Reticulum / LXMF encrypted envelope, idempotence, outbox queue, ACK
├── sharing-policy/              # Granular permissions engine, privacy zones, sharing projections
├── ui-logic/                    # Framework-independent screen logic and viewmodels (JVM testable)
├── app/                         # Android application (Compose M3, Room SQLCipher, Keystore, native RNS)
└── pulse4-vault/                # Developer logs, Obsidian knowledge base, architectural records
```

---

## Knowledge Vault (`pulse4-vault/`)

The project's living documentation is an Obsidian vault written in Czech: requirements, architecture, development logs per release, dead ends (rejected approaches) and audits. **Read it before changing anything non-trivial, and update it after every release.**

- **Location:** `pulse4-vault` is a symlink to `../pulse4-vault`, a separate git repository (branch `master`). It is ignored by this repo's `.gitignore`, so commit vault changes inside the vault itself.
- **Start here:** `00 - Přehled & Rozcestník/00 - INDEX (MOC).md` (map of content and maintenance rules), then `01 - Stav Projektu a Přejímací Brány.md` (current version, test results, open risks).
- **Before you start:** read the latest log in `03 - Historie & Evoluce Změn/` and check `04 - Slepé Uličky & Zamítnutá Řešení/` so you don't repeat rejected solutions.
- **After each release (`vX.Y.Z`):** add a log `03 - Historie & Evoluce Změn/NN - Vývojový Deník - … (Verze X.Y.Z).md`, link it from the INDEX, and refresh the current status note.

---

## Prerequisites & Building

- **Android Studio:** Ladybug / Meerkat or later
- **JDK:** OpenJDK 17
- **Android SDK:** minSdk 28 (Android 9+), targetSdk 36, compileSdk 37.1
- **Target Device:** 64-bit ARM (`arm64-v8a`) required for native cryptography libraries.

### Command Line Build:

```bash
# Configure paths for JDK 17 and Android SDK
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

# Execute comprehensive test suite
./gradlew test :app:testDebugUnitTest

# Assemble debug APK
./gradlew assembleDebug

# Deploy to connected physical device
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## Security & Privacy Architecture

1. **At-Rest Encryption:** Local SQLite database is encrypted via **SQLCipher** (AES-256). Cryptographic keys are generated with secure random entropy and sealed inside the hardware-backed **Android Keystore** (TEE / StrongBox).
2. **Zero Tracking:** No telemetry, Firebase, Crashlytics, or analytics SDKs are incorporated into the codebase.
3. **Decentralized Networking:** Reticulum peer-to-peer communications use no phone numbers, emails, or static IP addresses.

### Known, accepted risk: Garmin Connect access

The official Garmin Personal API does not expose everything Pulse4 shows (for example detailed activity data and workout export), so Pulse4 uses it **together with** the same Garmin Connect endpoints as Garmin's own mobile app. That second path signs in with the OAuth consumer key and DI client IDs of the Garmin Connect mobile app (`ExtendedGarminApi.kt`, the publicly known values also used by the `garth` library). This is a deliberate choice, not a leaked project secret. Consequences:

- Garmin can rotate or block these values at any time; the extended Garmin features then stop working until the app is updated, while the official Personal API keeps working.
- Using the mobile-app client identity may conflict with Garmin's terms of use; users enable it knowingly by signing in to Garmin Connect in the app.
- The Garmin password is never stored; only the session tokens are kept, sealed in the Android Keystore.

See the full [Privacy Policy](docs/PRIVACY.md) ([Czech](docs/PRIVACY.cs.md)) and the [open legal and distribution items](docs/PRIVACY_OPEN_ITEMS.md).

---

## License

Pulse4's own source code is licensed under the [Apache 2.0 License](LICENSE).

Third-party dependencies remain under their respective licenses (including Apache 2.0, MIT, BSD, and the proprietary **Garmin FIT SDK License** for `com.garmin:fit` and the **Polar SDK Limited License** for `polar-ble-sdk`, full text in `app/src/main/assets/licenses/`). A full in-app attribution list is available under **Settings → Soukromí & Záloha → Open-source licence**.
