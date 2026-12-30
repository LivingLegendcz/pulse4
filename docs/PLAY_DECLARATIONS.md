# Google Play declarations and store-listing text

Status: **proposal for the owner**, written for version 0.2.15 after the design review of December 2026 (findings I-04, G-08, I-06, I-V02, I-V03, I-10). Nothing here has been submitted. The answers are a reading of the Play policies quoted in [PRIVACY_OPEN_ITEMS.md](PRIVACY_OPEN_ITEMS.md), not legal advice, and only a Play review gives the final answer. Rows marked "owner decides" need a documented decision before the form is filled in.

Keep this file, [PRIVACY.md](PRIVACY.md) / [PRIVACY.cs.md](PRIVACY.cs.md) and the Play Console forms in step. The two tables in section 1 are generated from one catalogue (`ui-logic/src/test/kotlin/app/pulse4/ui/PrivacyDocsCatalog.kt`); see section 7.

## 1. Data safety form

Play counts data as **collected** when the app, or a library in it, sends it off the device, whoever receives it. Data processed only on the device and data sent end-to-end encrypted are not counted. **Sharing** is a transfer to a third party; a transfer the user starts themselves and expects, or one that follows a prominent in-app disclosure and consent, is not counted. "The app has no server" therefore does **not** mean "nothing is collected".

### 1.1 What leaves the phone

<!-- BEGIN GENERATED: data-flows -->
| Flow | Destination | What leaves the phone | Trigger and default | Policy section | Data safety treatment |
|---|---|---|---|---|---|
| Garmin Personal API | Garmin (the user's own account) | the user's API key, request metadata, IP address | user connects Garmin; off by default | 5.1 | user-initiated transfer: exempt |
| Garmin Connect sign-in (unofficial) and workout export | Garmin (the user's own account) | e-mail, password, one-time code, tokens; a workout the user chooses to export; name, type, note, effort, feel and length of an activity the user edits | user signs in, exports or saves an edit; off by default | 5.1 | owner decides (conservative answer listed) |
| Withings web sign-in (unofficial) | Withings (the user's own account) | e-mail, password (also in the background if the user turned on "remember password"), session cookies | user signs in; off by default | 5.2 | owner decides (conservative answer listed) |
| Online map tiles | OpenStreetMap by default, or the source the user chose (OpenFreeMap, OpenTopoMap, CyclOSM, Esri with the user's own key or a custom address) | IP address and tile coordinates around the user's routes (a whole fixed square of about 50 km when an OpenFreeMap area is downloaded; nothing for routes in stored areas); for Esri also the user's API key | an adult opens a route; OpenStreetMap is the default, explained under the map, and can be changed or turned off; off by default for minors | 5.4 | declare |
| Reticulum gateway and propagation node | a node the user chose (scanned, picked from a directory or typed); none preconfigured or listed in the app | IP address, the installation's pseudonymous address and public key, timing and size; contents end-to-end encrypted | user picks a gateway while pairing the first contact, in Circles or in Settings; off by default | 5.5 | declare |
| Reticulum gateway directory | directory.rns.recipes (run by the Reticulum community) | IP address and time of the request | user taps "Find a server"; never on its own | 5.5 | user-initiated transfer: exempt |
| Local network (listening port, mDNS) | devices on the same Wi-Fi | a random per-session service name and a port | whenever the network layer runs; advert skipped in manual mode | 5.5 | on device: not collected |
| Peer-to-peer shares, plans, guardian consent | contacts and circles the user chose | the granted fields, activity tracks, plans, consent messages, signed key changes, guardian replacement and coming-of-age notices (no date of birth); to circle members also the members' public keys and pairing names and the signed history of the circle's admins (their identifiers and public keys) | user creates a share grant; off by default; a minor needs a guardian's approval | 5.5, 6, 8 | end-to-end encrypted: exempt |
| Bluetooth handover between two phones | a paired contact's phone nearby; a random session number is visible to devices in range | the same end-to-end encrypted messages as peer-to-peer shares; a random number that changes every time | both users open the handover screen; never in the background | 5.3b | end-to-end encrypted: exempt |
| Supported message types between contacts | every contact, including contacts the user shares nothing with | the protocol version and the list of message types this app version understands (the same for every user of that version) | a contact is added, or the list changes (usually after an app update) | 5.5 | end-to-end encrypted: exempt |
| Diagnostics ZIP | whoever the user sends it to (meant for the developer) | device and app info, decrypted watch Bluetooth log, app log, optionally raw FIT files (health data, GPS tracks) | user builds and shares it after a consent dialog | 5.8 | owner decides (conservative answer listed) |
| Encrypted backup file | a location the user picks in the system file picker | an archive encrypted with the user's passphrase; optionally the identity (private key, contacts, sharing, family links, approvals, data received from others), never the date of birth | user exports a backup | 9 | user-initiated transfer: exempt |
| QR code scanner (camera) | stays on the phone | nothing: camera frames are decoded in memory (CameraX, ZXing) and discarded | user taps the scanner to pair a contact or add a Reticulum node; camera permission asked then | 5.6, 13 | on device: not collected |
| Pairing hello | a contact the user added (from its QR code or by accepting its pairing request) | the user's display name and public key and, when the contact was added from its code, the invitation taken from that code | user adds a contact | 5.5 | end-to-end encrypted: exempt |
| Google Play in-app update | Google Play | device metadata, app version | app start | 5.6 | owner decides (conservative answer listed) |
| Health Connect, Bluetooth watch and heart-rate strap | stays on the phone | nothing | user connects the source | 5.1, 5.3, 5.3a | on device: not collected |
| Links opened in the browser | the linked website, in the user's browser | nothing from the app; the browser makes the request | user taps a link (privacy policy, map copyright, Garmin developer page, Reticulum directories, Health Connect in Play) | - | on device: not collected |
<!-- END GENERATED: data-flows -->

### 1.2 Answers per data type

<!-- BEGIN GENERATED: data-safety-answers -->
| Data type | Collected | Shared | Optional | Purpose | Because of | Status |
|---|---|---|---|---|---|---|
| Personal info: Email address | yes | exempt (user-initiated) | yes | App functionality | Garmin Connect sign-in (unofficial) and workout export; Withings web sign-in (unofficial) | owner decides; conservative answer shown |
| Location: Approximate location | yes | yes | yes | App functionality | Online map tiles | declare |
| Device or other IDs | yes | yes | yes | App functionality | Reticulum gateway and propagation node | declare |
| Health and fitness: Health info | yes | no | yes | App functionality | Diagnostics ZIP | owner decides; conservative answer shown |
| Health and fitness: Fitness info | yes | no | yes | App functionality | Diagnostics ZIP | owner decides; conservative answer shown |
| Location: Precise location | yes | no | yes | App functionality | Diagnostics ZIP | owner decides; conservative answer shown |
| App info and performance: Diagnostics | yes | no | no | App functionality | Diagnostics ZIP; Google Play in-app update | owner decides; conservative answer shown |
<!-- END GENERATED: data-safety-answers -->

Notes on the "owner decides" rows:

- **Email address** (Garmin and Withings sign-in). The e-mail goes only to the vendor whose account the user is signing in to. Declaring it as collected (optional, app functionality) is the conservative answer; relying on the user-initiated exemption and not declaring it is the alternative.
- **Health info, Fitness info, Precise location** (diagnostics ZIP). The package leaves the phone only through the system share sheet or the file picker, after a consent dialog. That is a user-initiated transfer, so the form allows leaving these out. Declaring them as optional collection is the conservative answer and matches the privacy policy, where the provider is the controller of a package it receives.
- **Play in-app update.** It is Google Play's own traffic. Declaring "Diagnostics" (app functionality) for it is the conservative answer; leaving it out relies on it being Google Play's own processing. QR codes are read by the app itself (CameraX and ZXing, on the phone only) and add nothing to these answers.
- Everything else under "Health and fitness", "Personal info" (name), "Messages", "Photos", "Files", "Contacts", "Financial info", "Web browsing" and "App activity": **not collected**. Health data is either on the device or end-to-end encrypted between users.

### 1.3 General questions

| Question | Proposed answer | Why |
|---|---|---|
| Does the app collect or share any of the required user data types? | Yes | Section 1.2 |
| Is all of the collected data encrypted in transit? | **Owner decides.** "Yes" holds for every flow except the Reticulum gateway link | Vendor sign-in, map tiles and Google components use HTTPS. The link to a Reticulum gateway is a plain TCP socket: contents are encrypted by the protocol, but the installation's pseudonymous address in packet headers and announcements is readable on the path. If "Device or other IDs" is declared for that flow, the honest answer for it is "No" |
| Can users request that their data is deleted? | Yes | Data on the device: disconnect, clear storage or uninstall. A diagnostics package sent to the provider: request by e-mail, deleted within 30 days at the latest (privacy policy, sections 5.8 and 11) |
| Account creation and account deletion | Not applicable | The app creates no accounts. Garmin and Withings accounts belong to those vendors |
| Independent security review | No | |

## 2. Foreground service declarations

The app declares two foreground service types. Imports from Garmin, Withings and Health Connect never run in a foreground service; they are WorkManager jobs. Details are in [BACKGROUND_WORK.md](BACKGROUND_WORK.md) (Czech).

### 2.1 `specialUse`: live delivery (`PulseSyncService`)

- **What it does.** Keeps a peer-to-peer (Reticulum/LXMF) connection open so that end-to-end encrypted data shared by family members, and a child's requests for a guardian's approval, arrive without waiting for the next scheduled job.
- **Why no other type fits.** `remoteMessaging` is defined for continuing text messages between the user's devices, `dataSync` is time-limited and not meant for a standing connection, and the work is not a call, media playback, location or a connected device.
- **User control.** Off by default. The user turns it on in Settings (card "Práce na pozadí" / "Background work"). The service runs only while the switch is on, networking is not in manual mode and at least one contact exists. Its notification is visible, shows the connection state and has a "Vypnout" ("Turn off") action that really turns the switch off.
- **What happens if the task is deferred or interrupted.** Nothing is lost: shared data and approval requests arrive with the next scheduled job (about every 15 minutes while the phone is awake, later in Doze) or when the app is opened. The user sees them later.
- **Subtype text** (same as `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` in the manifest): "Opt-in live delivery: keeps a peer-to-peer (Reticulum) link open so that end-to-end encrypted data shared by family members and guardian consent requests arrive without delay. Off by default; the user turns it on in Settings and can turn it off from the notification. It does not run cloud imports."
- **Demo video script** (two phones, A and B, paired, B shares sleep with A): 1. On A open Settings, Reticulum tab, card "Background work"; show that live delivery is off and no notification exists. 2. Turn it on, accept the notification permission, show the notification with the "Turn off" action. 3. Put A's app in the background. On B trigger a new shared value and offer A the administration of a shared circle. Show A's request notification arriving while the app is closed, then open the app from it and show that the shared value has arrived as well. 4. Tap "Turn off" in the notification; show the notification gone and the switch off.

If the owner prefers the first production release without any Play review of a `specialUse` service, the service declaration, its permission and the settings switch can be removed without touching the rest: everything else already runs on WorkManager.

### 2.2 `connectedDevice`: Bluetooth sessions (`BleSessionService`)

- **What it does.** Runs only while a Bluetooth LE session the user started, or the opt-in reading below, is in progress: a manual sync with a paired Garmin watch, sending a workout to that watch, or the morning HRV measurement with a heart-rate strap or watch.
- **Reading alongside Garmin Connect (opt-in).** When the user turns it on for their paired watch, the service stays connected to the watch and stores a copy of the files it sends to the phone. It resumes after a restart of the phone and stops with one tap in the notification or on the watch card.
- **Permanent watch connection without Garmin Connect (opt-in, off by default).** The same service keeps the watch connected: files, phone notifications for the watch and find-my-phone/watch. Turned off with one tap in the notification or on the watch card.
- **User control.** Started by a tap in the app, with a visible notification; a sync or a measurement stops by itself when the session ends. Periodic watch sync does not use it (WorkManager job).
- **Permission.** `BLUETOOTH_CONNECT` (granted before the service starts). The device is chosen in Android's companion-device dialog.
- **Demo video script.** Open the morning HRV test, start the measurement with a strap, show the notification, lock the screen, show that the measurement finishes and the notification disappears.

- **Quiet mode (opt-in, experimental, off by default).** The same reading without a foreground service. The user confirms the watch in Android's companion-device dialog; the system then binds `QuietWatchService` (a `CompanionDeviceService`) only while that watch is connected. Uses `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` and `REQUEST_COMPANION_RUN_IN_BACKGROUND`. No companion device profile is requested, so no access to notifications, calls or contacts comes with it.

### 2.3 Bluetooth handover between phones: no foreground service

The handover ("Předat přes Bluetooth") runs only while its screen is visible and stops when the user leaves the app, so it needs no foreground service. `BLUETOOTH_SCAN` is declared with `neverForLocation`: scan results are matched against the app's own service identifier and used only to connect to a paired contact. `BLUETOOTH_ADVERTISE` makes the phone findable while the screen is open. On Android 10 and 11 the app does not scan by itself (that would require location); the user picks the phone in Android's companion-device dialog.

### 2.4 Notification access (`PhoneNotificationService`) and app list

- **Core purpose.** Showing the phone's notifications on the user's paired watch when Pulse4 is the watch's phone app. Off by default; the user grants the access in Android's settings and then picks the apps, none is preselected.
- **Data handling.** The content stays in memory, goes only to the watch over the encrypted Bluetooth link, and is never stored, logged, shared or sent to the internet. Notifications of apps the user did not pick are ignored.
- **App list.** A `<queries>` entry for launcher apps (no `QUERY_ALL_PACKAGES`), used only to show the picker. The list is not stored, only the picked package names.
- **Play policy, checked 2026-12-28.** The pages read ([sensitive permissions](https://support.google.com/googleplay/android-developer/answer/16558241), [Data safety](https://support.google.com/googleplay/android-developer/answer/10787469), [tests](https://support.google.com/googleplay/android-developer/answer/9845334)) name no separate declaration for notification access. An app that is active only on the internal testing track is exempt from the Data safety form, so an internal release does not wait for it. Before the first closed, open or production release the form must be filled in from section 1 (map tiles: approximate location, shared) and the notification forwarding must be described in the listing.

### 2.5 Not requested

No exemption from battery optimisation (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` was removed), no exact alarms, no `remoteMessaging` or `dataSync` service.

## 3. Health apps declaration and Health Connect

- **Category.** Health and fitness: activity and fitness tracking, sleep, weight and body-composition tracking. The app is **not a medical device** and is not a clinical or disease-management app.
- **Health Connect permissions.** All are read-only and optional; the app works with any subset the user allows. Nothing is written to Health Connect. The data stays in the encrypted database on the phone; it leaves the phone only if the user shares the matching field with a contact they chose (end-to-end encrypted). When a direct source (Garmin, Withings) already reports the same day or activity, the Health Connect copy is not counted. **Every permission below needs its own justification in the Play Console before a release that contains it.** Text for the form:

| Permission | Feature the user sees |
|---|---|
| `READ_WEIGHT`, `READ_BODY_FAT` | Weight and body-fat trend in Metrics, next to data from the user's scale and watch |
| `READ_SLEEP` | Sleep duration, stages and naps on Today and in Metrics; an input of the readiness score |
| `READ_HEART_RATE` | Heart-rate chart of the day; average and maximum heart rate of an activity |
| `READ_RESTING_HEART_RATE` | Resting heart-rate trend; an input of the readiness score |
| `READ_HEART_RATE_VARIABILITY` | Nightly HRV trend; an input of the readiness score |
| `READ_STEPS` | Steps of the day on Today and in Metrics; steps of an activity |
| `READ_EXERCISE` | The user's workouts in the activity list and training overviews |
| `READ_DISTANCE`, `READ_TOTAL_CALORIES_BURNED` | Distance and calories of a workout; read only for the time of that workout, not as daily totals |
| `READ_HEALTH_DATA_IN_BACKGROUND` | Keeps the overview current without opening the app (about once an hour) |

  Not requested: history older than 30 days (`READ_HEALTH_DATA_HISTORY`), exercise routes, any write permission.
- **Rationale screen.** `HealthConnectUi.kt` (activity for `ACTION_SHOW_PERMISSIONS_RATIONALE` and the Android 14+ alias). It explains the use and links the privacy policy.
- **Children.** Health Connect permissions must not be used for features that solely target children. Pulse4 is a general-audience app with a supervised mode for minors; it must not be described as a children's product anywhere in the listing.
- **Disclaimer.** Required in the listing description and shown in the app (Settings, About): see section 6.
- **Still open.** ECG values, QTc and similar readings are shown as the user's devices report them. The wording of thresholds and "attention" states is being reworked separately (review findings F-08, F-10); re-read this section after that change.

## 4. Target audience and Families policy

Owner decision: the app stays usable by children from 6 with a parent's involvement, and complies with the Families policy.

### 4.1 Proposed answers

| Question | Proposed answer |
|---|---|
| Target age groups | 6–8, 9–12, 13–15, 16–17, 18 and over. Not "5 and under" |
| Kind of app | Mixed audience (children and adults). Not in the "Designed for Families" programme; primary audience is adults and families |
| Does the app appeal to children unintentionally? | No child-directed marketing, characters or imagery in the listing |
| Ads | None. No advertising SDK, no advertising ID permission |
| Neutral age screen | Yes: date-of-birth entry at first start (section 4.2) |

### 4.2 How the app meets the requirements

- **Neutral age screen.** At first start the app asks for the date of birth: three empty fields for day, month and year, nothing preset, no "adult/child" buttons and no text announcing what a given answer leads to. The date is confirmed once and then stored only on the phone. The app derives adult (18+) or minor from it. A mistyped date can be corrected once, through the same neutral entry, and only until a guardian has accepted the family link. There is no one-tap "I am an adult" bypass.
- **Adult action before a child exchanges personal information.** This is the core of the design. A minor's phone is locked until a guardian accepts a family link on the guardian's own device. After that, every circle the child wants to join and every new or widened data share is a separate request that a guardian approves or rejects on their own phone. The approval is a signed message that the child's phone verifies; without it the child's phone sends neither circle messages nor shared data. Narrowing or stopping sharing needs no approval. Any guardian can revoke an approval later.
- **No data from children to third-party SDKs.** QR codes are read by the app itself with Android's CameraX library and the open-source ZXing library, on the phone only and the same way for every user: camera frames are decoded in memory and discarded, and nothing reports usage to anyone. The Google code scanner (ML Kit) is no longer part of the app. There is no analytics, crash-reporting or advertising SDK in the app.
- **No third-party map requests by default for children.** In minor mode, and until the age is known, routes are drawn on an offline canvas and the app does not offer online maps; a map source can only be chosen deliberately in settings. For adults the OpenStreetMap map is on by default.
- **No location, microphone or contacts permission.** The camera permission is requested only when the user taps the QR scanner (pairing a contact, adding a Reticulum node); without it the code can be pasted as text.
- **Privacy policy** covers children in section 8, in plain language.

### 4.3 Open risks for the Families review

1. **Unofficial Garmin and Withings connectors remain available to minors** once a guardian has unlocked the app (owner decision I-05: no change now). They send the account e-mail and password to the vendor from the child's phone, and the vendors have their own age rules. A reviewer may object. Mitigation available later: require a guardian's approval before a minor connects a vendor account, or hide the unofficial routes in minor mode.
2. **Google Play in-app update** runs for every user, including minors. It is Google Play's own component; no alternative exists for Play-distributed apps.
3. **Pairing on the child's phone.** The child's phone scans codes with the same local scanner as an adult's phone (camera permission, no third-party SDK). Pairing must work both ways: after the child scans the parent, the parent gets a pairing request with the key fingerprint and accepts it by hand (or scans the child's code; on Wi-Fi only, the reverse scan is the only way). Nothing is paired automatically. Test the whole first-run path of a minor on two phones, with a gateway and on Wi-Fi only, before declaring a child age band.
4. **Self-declared age.** The date of birth is not verified, and clearing the app's data resets the question (privacy policy, section 8, "Limits").
5. **The whole app is blocked for a minor until a guardian accepts.** A child without a guardian's phone sees only the waiting screen. Whether review accepts this is unknown; a three-band age model (under 15, 15–17, adult) was deferred.
6. **Custom map source and custom Reticulum gateway** can be entered in settings in minor mode too. They are deliberate, typed-in choices, not defaults.
7. **Health Connect** for a minor: allowed for a mixed-audience app, but see section 3.

If these risks are not acceptable for the first production release, the fallback is to declare 13 and over and change "from 6" in section 8 of the privacy policy.

## 5. Privacy policy and other App content answers

- **Privacy policy URL** (Play Console and in-app link): Czech `https://github.com/LivingLegendcz/pulse4/blob/main/docs/PRIVACY.cs.md`, English `https://github.com/LivingLegendcz/pulse4/blob/main/docs/PRIVACY.md`. The app opens the one matching its language (`play_privacy_policy_url`). Before publishing: fill in the provider's name and address in section 2 of the policy, and consider a rendered page (GitHub Pages); if the address changes, change the string and the Console together.
- **In-app links:** Settings, About; the diagnostics screen and its consent dialog; the Health Connect rationale screen.
- **Account deletion:** not applicable (no accounts are created).
- **Government app, financial features, news:** no.
- **Content rating:** no user-generated public content; users exchange data only with paired contacts.

## 6. Store-listing text

The sentence about medical devices is required by Play's Health Content and Services policy and must stay in the full description.

### English

Short description (80 characters at most):

> Garmin, Withings and Health Connect in one private place. No Pulse4 server.

Full description:

> Pulse4 brings your activities, sleep, recovery and body-composition data from Garmin, Withings and Health Connect together on your phone.
>
> - Your data is stored in an encrypted database on your phone. Pulse4 has no server of its own, no accounts, no ads and no analytics of its own.
> - To download your data, the app signs in to your own Garmin and Withings accounts directly from the phone.
> - You can share selected values with family or a training group, directly between phones and end-to-end encrypted. Sharing is off until you turn it on.
> - Children can use the app only with a parent: a parent approves on their own phone who the child shares with and what.
> - Routes are shown on an OpenStreetMap map; you can pick another background or turn the map off.
>
> Pulse4 is a wellness and fitness app. It is not a medical device and does not diagnose, treat, cure, or prevent any medical condition. ECG and other readings come from your own devices and are shown for information only. If you have health concerns, see a doctor.
>
> The Garmin Connect and Withings sign-in routes are not official integrations of those companies. Pulse4 is an independent project and is not affiliated with or endorsed by Garmin or Withings.

### Čeština

Krátký popis (nejvýše 80 znaků):

> Garmin, Withings a Health Connect soukromě na jednom místě. Bez serveru Pulse4.

Úplný popis:

> Pulse4 spojuje vaše aktivity, spánek, regeneraci a složení těla z Garminu, Withings a Health Connect ve vašem telefonu.
>
> - Data jsou v šifrované databázi ve vašem telefonu. Pulse4 nemá vlastní server, účty, reklamy ani vlastní analytiku.
> - Pro stažení dat se aplikace přihlašuje k vašim vlastním účtům Garmin a Withings přímo z telefonu.
> - Vybrané hodnoty můžete sdílet s rodinou nebo tréninkovou skupinou, přímo mezi telefony a se šifrováním end-to-end. Sdílení je vypnuté, dokud ho nezapnete.
> - Děti mohou aplikaci používat jen s rodičem: rodič na svém telefonu schvaluje, s kým a co dítě sdílí.
> - Trasy se ukazují na mapě OpenStreetMap; podklad můžete změnit nebo mapu vypnout.
>
> Pulse4 je aplikace pro kondici a životní styl. Není to zdravotnický prostředek a neslouží k diagnostice, léčbě ani prevenci žádného onemocnění. EKG a další hodnoty pocházejí z vašich zařízení a zobrazují se jen pro informaci. Při zdravotních potížích se obraťte na lékaře.
>
> Přihlášení ke Garmin Connect a k Withings nejsou oficiální integrace těchto společností. Pulse4 je nezávislý projekt a není s Garminem ani Withings spojen ani jimi schválen.

## 7. Keeping this file true

- The tables in sections 1.1 and 1.2 and the field table in section 3 of both privacy policies are generated. After changing the catalogue or the share fields run `PULSE4_UPDATE_DOCS=1 ./gradlew :ui-logic:test --tests "*PrivacyDocsConsistencyTest*"`, then read the surrounding text again.
- The same test fails when a new server name appears in the app's code without a row in the catalogue, when the policy header names another app version than `versionName`, when the in-app privacy link and this file disagree, or when the "not a medical device" sentence disappears from the app, the policy, the README or the listing text above.
- The test cannot check the hand-written parts (sections 2 to 6). Re-read them whenever background work, the age entry, pairing or the connectors change.
