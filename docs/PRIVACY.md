# Pulse4 Privacy Policy

*Czech version: [PRIVACY.cs.md](PRIVACY.cs.md)*

*Status: in effect. Last updated: 2 January 2027. Describes the app as of version 0.2.30.*

Pulse4 is a privacy-first Android app that gathers your fitness and health data from Garmin, Withings and Health Connect in one place. It has **no server of its own, no user accounts, no advertising and no analytics of its own**. This policy explains what the app does with your data, in plain terms and without promising more than the code does.

**Pulse4 is a wellness and fitness app. It is not a medical device and does not diagnose, treat, cure or prevent any medical condition.** Values such as ECG results come from your own devices and are shown for your information only. If you are worried about your health, talk to a doctor.

## 1. In short

- Your health and fitness data is stored **only on your phone**, in an encrypted database. The developer cannot see it and has no copy of it. The one exception is a diagnostics package that you decide to send yourself (section 5.8).
- The app talks directly from your phone to **Garmin** and **Withings** (with your own account) to download your data. When an adult opens an activity with a route, it downloads the map under it from **map tile servers** (OpenStreetMap by default); you can turn the map off. On a phone set up for a child no map is loaded by default. These third parties see the technical data described in section 5.
- Sharing with family or friends ("circles") is **optional, off by default and peer to peer**. Messages are end-to-end encrypted. Only the contacts and data fields you choose receive anything.
- The app contains **no advertising, analytics, crash-reporting or tracking components of its own** and never sells data. One Google component (the Play update check) sends technical data to Google (section 5.6). QR codes are read by the app itself, only on the phone.
- For children, sharing and joining circles require **approval from a parent's device** (section 8).
- Once data has been delivered to someone else's phone, the app **cannot guarantee it can be taken back** (section 7).

## 2. Who provides the app and how to contact us

Provider: **LivingLegend**, the developer of Pulse4

Contact for privacy questions: **pepe.kocourek@gmail.com**

Because Pulse4 has no backend, the provider does not receive, store or process your health data and cannot look up, change or delete it for you. The only exception is a **diagnostics package** that you choose to create and send to the provider yourself; for that package the provider is the controller of the data (section 5.8). Questions about how the app works, or about this policy, can be sent to the contact above.

## 3. What data the app handles

All of the following is processed on your phone. Nothing in this table is sent to the provider, unless you put it into a diagnostics package yourself (section 5.8).

| Data | Where it comes from | Can it be shared with circle members? |
|---|---|---|
| Body composition: weight, body fat, fat-free mass, muscle mass, bone mass, body water, visceral fat, vascular age, pulse-wave velocity, basal metabolic rate, metabolic age | Withings, Health Connect (from it only weight and body fat), manual entry, CSV import | Weight and body fat only |
| ECG recordings and derived values (heart rate, QTc, QRS, atrial-fibrillation classification) | Withings | No |
| Heart rate, resting heart rate, heart-rate variability (HRV), respiration, SpO2 | Garmin, Withings, Health Connect (not respiration and SpO2) | **Resting heart rate: yes** (it is what the field "Heart rate: resting heart rate" sends), heart-rate series: yes, HRV: yes. Respiration and SpO2: no |
| Health Snapshots (two-minute measurements started on the watch: heart rate, HRV, respiration, stress, SpO2) | Garmin | No |
| Morning HRV test (RMSSD, average heart rate, beat count, device name) | Your Bluetooth chest strap or watch in heart-rate broadcast mode | No |
| Breathing exercise (pace, how much heart rate moved with the breath, RMSSD and average heart rate before and during, device name) | The same Bluetooth chest strap or watch | No |
| Heart rate recovery test (fall after one and two minutes, heart rate during those two minutes, device name) | Your Bluetooth chest strap or watch; falls are also worked out from your stored activities | No |
| Sleep (duration, stages, score, naps) | Garmin, Withings, Health Connect (no score) | Duration and score: yes. **Sleep stages and naps are not sent in this version**, even though the sharing screen lists a "Sleep: stages" field |
| Skin temperature | Withings watch over Bluetooth | No |
| Body Battery, stress, steps, distance, calories, floors and metres climbed, altitude, intensity minutes | Garmin; steps also Withings and Health Connect | Body Battery and steps: yes. The others: no |
| Activities: sport, time, distance, laps, charts and **GPS tracks** | Garmin (including original FIT files), FIT import, Withings; Health Connect (no route, laps or charts) | Yes, in several detail levels, optionally with a privacy zone that hides the area around a place such as your home |
| Training plans and workouts | Created in the app | Yes, with a view, copy, propose or edit right |
| Withings family profiles (names, birth dates) and your Withings e-mail address | Your Withings account | No (see below for the parent-to-child weight feature) |
| Your display name, your contacts (display name, public key, address) and your circle memberships | Entered by you, exchanged by QR code | Display name is shared with contacts you pair with |
| Sharing settings, family links, guardian approvals (section 8) | Created in the app | Exchanged with the other party where needed |
| Garmin and Withings credentials and sessions | Entered by you | Never |
| Date of birth entered at first start (section 8) | Entered by you | Never. It stays on this phone and is not part of the backup |
| Illness you mark on the training card (only the first day and the day you felt well again; the app uses it to rest and return to training gradually) | Entered by you | Never. It stays on this phone and is included in the encrypted backup |
| Your maximum heart rate, if you enter it in Settings (the app uses it to estimate heart-rate zones for activities whose zones the watch did not provide; without it the app estimates the maximum from your age) | Entered by you | Never. It stays on this phone and is included in the encrypted backup |

The complete list of fields that a share can contain is generated from the app's code:

<!-- BEGIN GENERATED: share-fields -->
| Field in the sharing screen | Sent in this version? |
|---|---|
| Sleep: duration | yes |
| Sleep: score | yes |
| Sleep: stages | **no** (the field currently sends nothing) |
| Body Battery: day maximum | yes |
| Body Battery: min/max | yes |
| Body Battery: series | yes |
| Heart rate: resting heart rate | yes |
| Heart rate: detailed series | yes |
| HRV: daily summary | yes |
| HRV: detailed series | yes |
| Activity: summary | yes, according to the chosen activity detail level |
| Activity: selected charts | yes, according to the chosen activity detail level |
| Activity: route | yes, according to the chosen activity detail level |
| Activity: full record | yes, according to the chosen activity detail level |
| Activity: exact time | yes, according to the chosen activity detail level |
| Weight (off by default) | yes |
| Body fat (off by default) | yes |
| Steps: daily count | yes |
<!-- END GENERATED: share-fields -->

The app does **not** request location permission and does not read your phone's location. The GPS tracks come from your Garmin activities. The Android location permissions that the map library would normally add are explicitly removed in the app manifest.

## 4. Where data is stored and how it is protected

- **Database.** Health data, settings, contacts and sharing records live in a local database encrypted with SQLCipher (AES-256). The database key is 32 random bytes generated on your phone and sealed with a key held in the **Android Keystore** (hardware-backed where your phone supports it). While the app is running, the opened database key is held in the app's memory.
- **Secrets.** Garmin tokens or API key, the Withings session (cookies, e-mail, family profile list), the key of a Withings watch you added, the optional remembered Withings password and your private Reticulum identity key are kept in a separate store that is also sealed with an Android Keystore key. They are never written to the database or the logs. Only the private identity key can end up in a backup file, and only when you choose to include your identity in the backup (section 9).
- **Original activity files.** Downloaded Garmin FIT files are stored on the phone as individually encrypted files (sealed with the Keystore key).
- **Not in Android backups.** The app sets `allowBackup=false`, disables full-backup content and excludes all files, databases and preferences from both cloud backup and device-to-device transfer. Your data is therefore not copied to Google Drive or transferred to a new phone by Android. Moving to a new phone requires the app's own encrypted backup (section 9).
- **Home screen widget.** Only if you add it. It shows the summary of your night and day and today's training suggestion, and the text is handed to your phone's home screen app to draw. Until you choose otherwise it also contains numbers, reasons to rest and a marked illness, so anyone looking at your home screen can see them; in Settings → Units, charts and maps you can choose words only, without numbers, reasons or mention of illness, or only the training suggestion. On Android versions that support it, the widget asks not to be offered for the lock screen.
- **Network.** The app does not allow unencrypted (HTTP) internet traffic.

Encryption protects the data on a lost or switched-off phone. It does not protect against someone who can unlock your phone, against malware running as your user, or against a rooted or compromised device.

## 5. What leaves your phone, and to whom

### 5.1 Garmin

If you connect Garmin, the app contacts Garmin servers directly from your phone, using your own credentials, to download your data (sleep, heart rate, HRV, Body Battery, stress, steps, Health Snapshots, activities and original FIT files). Two connection methods exist:

- **Garmin Personal API key** (`personal.connectapi.garmin.com`): you enter an API key issued to you by Garmin.
- **Garmin Connect sign-in** (`sso.garmin.com`, `diauth.garmin.com`, `connectapi.garmin.com`): you sign in with your Garmin e-mail and password (and a one-time code if you use multi-factor authentication). The app uses these only to obtain tokens, does not store the password, and keeps the tokens in the Keystore-sealed store. This method is also used when you choose to send a training workout from Pulse4 to your Garmin account, which creates or updates a workout in your Garmin Connect account. Your edits of an activity downloaded from Garmin (name, type, note, effort, feel and a trimmed start or end) are sent the same way: when you save them in Pulse4, the same activity in your Garmin account changes. When you turn on sending weigh-ins to Garmin in the Withings settings (off by default), the app writes your Withings weigh-ins to your Garmin account: time, weight, body fat, water, muscle and bone, including the last 30 days when you turn it on. Before writing it reads from the account which weigh-ins are already there. Turning it off stops the sending; weigh-ins already written can be deleted in Garmin Connect. When you turn on sending watch data to your Garmin account in the Garmin settings (off by default), the app uploads the original FIT files it downloaded from your Garmin watch to your Garmin account, including those stored on the phone from the last 30 days: activities with their GPS route, daily steps and heart rate, stress, sleep, HRV and performance metrics, together with the serial number of the watch. Turning it off stops the sending; data already sent can be deleted in Garmin Connect.

Garmin receives the requests the app makes, your IP address and the usual technical request data. Garmin's own privacy policy applies to what Garmin does with it. The Garmin connection relies on interfaces that Garmin does not fully document for third-party apps. Pulse4 is not affiliated with or endorsed by Garmin.

If you pair the watch directly (experimental "Garmin directly from the watch" feature), the app reads FIT files **directly from the watch over Bluetooth**. Nothing is sent to the internet or to Garmin in the process, unless you turn on sending watch data to your Garmin account (see above). Downloaded FIT files are stored encrypted on the phone. When you choose to send a workout to the watch, the app writes it there over Bluetooth together with other workouts for the next few days (those in your Garmin calendar, if an account is connected, and those you sent from Pulse4 earlier); if you have a Garmin account connected, the workout is also saved to its calendar (see above). The optional diagnostic traffic recording stays on the phone until you explicitly save and send it.

When you use the watch without Garmin Connect, you can turn on **passing phone notifications to the watch**. It is off by default. You grant notification access yourself in the phone settings and pick the apps it applies to. The text of a notification is held only in the phone's memory, goes to the watch over encrypted Bluetooth, and the app does not store it, write it to diagnostics or send it to the internet.

You can also let **Do Not Disturb on the watch follow the phone**. It is off by default. The app then reads from Android only whether notifications are being limited right now, not which mode is on, and switches Do Not Disturb on the watch over encrypted Bluetooth. Nothing is sent to the internet.

**Finding a lost watch.** While the "Find the watch" screen is open, the app measures the strength of the watch's Bluetooth signal and shows how it changed over the last minute. This works for every watch you added, including Withings, Polar, Suunto and COROS; a COROS watch is recognised only by its name. Nothing is stored or sent, and the app does not determine your location.

### 5.2 Withings

If you connect Withings, the app contacts Withings servers directly (`account.withings.com`, `scalews.withings.com`, `app.withings.com`) to download measurements, including body composition, heart rate and ECG, and the list of profiles on your account.

- You sign in with a Withings e-mail code or e-mail and password. The app keeps the resulting session cookies and your e-mail in the Keystore-sealed store.
- "Remember password for automatic renewal" is **off by default**. If you turn it on in the login dialog, the password is also kept in the Keystore-sealed store on the phone and used only to re-establish the session when it expires. This also happens in the background, without the app being open, at most about once per 6 hours. The password is deleted when you disconnect, when you turn the option off, or when Withings rejects it.
- A Withings account can hold family profiles. For a child profile, a parent can connect a second session and, if the parent turns it on, the app forwards that child's weight to the child's own Pulse4 over the encrypted peer-to-peer channel (section 6).

**Reading the watch over Bluetooth (experimental, off by default).** If you add your Withings watch in the app, the app first downloads the watch's key from your Withings account (or you type it in) and then reads steps, sleep, heart rate, SpO2, HRV, respiration and skin temperature **directly from the watch**, about every 15 minutes, when you open the app and when you ask for it. The watch data read this way is not sent to the internet or to Withings by the app, and nothing on the watch is deleted. If you turn on "Do Not Disturb follows the phone", the app turns the watch's display of phone notifications off and on again with your phone's mode; it changes nothing else on the watch. You can also turn on **phone notifications on the Withings watch** (off by default); the same rules apply as for a Garmin watch in section 5.1: you grant the access and pick the apps, and the text is held only in the phone's memory and goes to the paired watch over encrypted Bluetooth. The phone then stays connected to the watch until you turn it off. If you look for the watch, the app measures the strength of its Bluetooth signal and can make it vibrate; the measurements are not stored. The key is kept in the Keystore-sealed store and is never part of a backup or diagnostics. The last days of raw readings are kept encrypted on the phone. To find the watch, the app searches for nearby Withings devices for a short time; other devices found are not stored. You can remove the watch at any time, which deletes the key and the raw readings.

Withings receives your requests, your IP address and the usual technical request data. Withings' privacy policy applies to what Withings does with it. The Withings connection by e-mail sign-in imitates Withings' web sign-in and is not an officially supported integration. Pulse4 is not affiliated with or endorsed by Withings.

### 5.2a COROS

If you connect a COROS account, the COROS sign-in page opens in your browser. You enter the password there, **Pulse4 never sees it**. The app then downloads steps, calories, sleep, heart rate, HRV, stress, SpO2, respiration and activities, including the original FIT files with the route, directly from your phone (servers `*.coros.com`): in the background at most about once an hour, when you open the app and when you ask for it.

- The access keys are kept in the store sealed with a Keystore key and never go to the logs or to a backup. When you disconnect the account, the app deletes them and asks COROS to revoke them. Already downloaded data stays in the app.
- COROS offers no read-only access. The app writes only one thing to the account: a workout you send to the COROS calendar yourself.

COROS receives your requests, your IP address and the usual technical request data. Its own policy applies to what it does with them. The connection is the official COROS interface for other apps; Pulse4 is still not affiliated with or endorsed by COROS.

### 5.3 Health Connect

The app reads from Android Health Connect only what you allow; each item has its own permission: **weight, body fat, sleep, heart rate, resting heart rate, heart-rate variability, steps and activities**, and for activities also their **distance and calories**. If you grant the separate background permission, it reads them in the background too. The app does not ask for activity routes and does not write anything to Health Connect. Data from before you granted access can be read about 30 days back.

If you also connect Garmin or Withings, their data takes priority and the same data from Health Connect is not counted. Health Connect data is stored in the encrypted database on your phone and handled as described in section 4. It leaves the phone only if you share the matching field with a contact (section 6).

### 5.3a Bluetooth heart-rate sensors

For the optional morning HRV test, breathing exercise and heart rate recovery test the app connects directly to a chest strap or watch over the standard Bluetooth Heart Rate profile. On Android 12 and newer the app looks for the device itself while the device list is open, with the "Nearby devices" permission marked as never used for location; the list also shows devices already connected to or paired with the phone. On Android 11 and older the device is chosen in Android's own companion-device dialog, so no location permission is needed there either. If the chosen device is a Garmin watch paired with the phone, the app reads the beat-to-beat intervals directly from the watch over its own Bluetooth channel, and uses the standard profile only when that does not work. Found devices are not stored; only the one you pick is remembered. Beat-to-beat intervals are processed only in memory on your phone; only the result (RMSSD, average heart rate, beat count, duration and the device's name; for a breathing exercise also the breathing pace and the heart's response to it) is saved locally. The recovery test saves the falls, the heart rate at the end of the effort and its course for two minutes, and the device's name, also only locally. Nothing is sent to the device maker or anyone else.

### 5.3b Handing data over between phones via Bluetooth

When you and your contact both open "Hand over via Bluetooth", the phones find each other and pass the data directly, without internet or Wi-Fi.

- **What is passed on.** Only what you already share with that contact (section 6), with the same end-to-end encryption as on every other route. On a phone set up for a child the same guardian approvals apply.
- **What others nearby can see.** While the screen is open, the phone broadcasts that it offers a Pulse4 handover, plus a random number that changes with every handover. It does not broadcast your name, a permanent address or any health data. A phone you are not paired with receives no data and does not learn who you are.
- **When.** Only when you start it and only while the screen is open. The app never broadcasts or searches this way in the background.
- **Location.** The app does not derive your location from the devices it finds and does not store a list of them.

### 5.3c Watches of other brands

If you add a Polar watch in the app, Pulse4 reads it directly over Bluetooth: steps, calories, sleep, heart rate, nightly recovery, skin temperature, SpO2 and activities with their routes. It needs no account with the maker and sends nothing to the internet. It deletes and changes nothing on the Polar watch. A Suunto watch is read the same way, also without an account or the internet: steps, active calories, heart rate, energy reserve, sleep, night HRV and activities with their routes. To hand over sleep, the watch writes a temporary file on request, which Pulse4 deletes after reading. The data is stored in the encrypted database on your phone and is shared the same way as the other data in the table in section 3. After you remove the watch, data already read stays in the app.

### 5.4 Map tile providers

**For adults the map is on by default and comes from OpenStreetMap.** The first time, the app explains under the map what the map server learns and offers to turn the map off. You can pick another source or no map at any time above the route or in settings. On a phone set up for a child, and until the date of birth is entered, routes are drawn on a plain canvas, no map server is contacted and no such offer is shown; a map source can only be chosen deliberately in settings.

While a map is on, the map library downloads map tiles over the internet when you open a route, and only for the area in view. Tiles already downloaded are kept on the phone and reused for as long as the provider allows. The request carries the name and version of the app and nothing else about you or the phone. The tile server sees your **IP address**, the technical request data and **which tiles you request, which reveals the approximate area of your routes (often the area where you live)**. It does not receive your exact GPS track, which is drawn on the phone.

| Map source in the app | Tile server contacted |
|---|---|
| No map background (offline canvas, the default on a phone set up for a child) | None. The route is drawn without any network request |
| OpenStreetMap (**the default for adults**) | OpenStreetMap tile servers (`tile.openstreetmap.org`) |
| OpenFreeMap | OpenFreeMap (`tiles.openfreemap.org`). Only for routes whose area is not stored on the phone, and while you download an area to the phone |
| OpenTopoMap | OpenTopoMap (`*.tile.opentopomap.org`) |
| CyclOSM | CyclOSM (`*.tile-cyclosm.openstreetmap.fr`) |
| Satellite (Esri, only with your own key) | Esri (`ibasemaps-api.arcgis.com`). Esri also receives your API key with every tile. The key is stored encrypted on the phone and is not part of backups |
| Custom source | The server whose address you enter (a MapLibre style or a tile address). If the field is empty, the route is drawn without a map |

**Map stored on the phone.** With the OpenFreeMap background you can tap under the map to download the area around a route to the phone. The app always asks for a whole square of a fixed grid (about 50 × 50 km in central Europe), so during the download the server sees your IP address and this square, not where the route leads inside it. Routes that lie entirely in stored areas are then drawn only from files on the phone and no map server is contacted. Stored maps are not part of backups, can be deleted in settings and are deleted together with all your data.

The name of the map source and its copyright notice are shown inside every map. Each provider has its own privacy policy. Earlier versions offered Esri and CARTO backgrounds without a key; they were removed, and a phone that had one of them selected uses the default until you choose again.

### 5.5 Reticulum / LXMF peer-to-peer network

Sharing between Pulse4 users uses the Reticulum network and its LXMF messaging layer. There is no central Pulse4 server. How this works in practice:

- **Your address.** Your phone creates a long-term cryptographic identity. Your network address is derived from its public key; it contains no phone number or e-mail. When connected to a gateway, the app publishes an announcement containing this address and your public key, with empty application data (your name is not included). People you pair with by QR code also receive your display name.
- **Changing your key, and a contact's new identity.** You can change your identity key (Settings → Privacy and backup). Your contacts then receive a message signed with the old key that names your new public key and address; their phones switch to the new key only after verifying that signature, and move sharing, circles and family links to the new address. The messages leave your phone two minutes after you start the change; until then you can cancel it, afterwards you cannot. Before the key is changed, and before a backup that carries your identity is created, the app asks for your phone's screen lock (when one is set); Android does the check and the app never sees your PIN, pattern or biometrics. Someone who lost their phone without a backup pairs with you again in person, and you confirm on your phone that this is the new identity of the earlier contact.
- **Nearby (same Wi-Fi).** While its network layer is running, the app opens a listening port on the local network, **even if you have no contacts yet**. In the *Automatic* and *Same Wi-Fi only* connection modes, it also advertises itself on the local network (service type `_pulse4._tcp`) and discovers other Pulse4 phones there. The advertised service name is random, changes with every session and does not contain your address or name. Other devices on the same Wi-Fi network can see that a Pulse4 phone is present. Messages exchanged this way are the same end-to-end encrypted messages as below.
- **Gateway (optional).** To reach contacts who are not on the same Wi-Fi, you can connect to a Reticulum gateway node (a plain TCP connection; message contents are encrypted by the protocol, addresses in packet headers are not). **No gateway is preconfigured.** The app contains no list of gateways and connects to none until you confirm one. When you add your first contact, it asks where you want to send data; you can scan a gateway from someone close, pick one from a public directory, type your own host, stay with local Wi-Fi only, or decide later. Before saving, the app opens a short test connection to the gateway you picked. If you use a gateway, your pairing QR code contains its address, so that the other person can choose to use the same one. Gateways are run by third parties, not by the Pulse4 provider.
- **Gateway directory (optional).** Only when you tap “Find a server”, the app downloads the public list from directory.rns.recipes, run by the Reticulum community. The directory sees your IP address and the time of the request; the app sends it nothing else about you.
- **Propagation node (optional).** To deliver messages while the recipient is offline, you can enter an LXMF propagation node (a mailbox). **None is preconfigured.** Messages are stored there until the recipient collects them. The app gives up on a stored message after about 14 days; the node operator's own retention rules apply to the copy on the node.
- **What a gateway or propagation node can see.** Your IP address, when and how often you connect, the pseudonymous destination address of each message, the approximate size and the timing. They can also see the announcements (address and public key) that pass through them. **They cannot read the contents.** Message contents are encrypted end to end (E2EE v3: per-message ephemeral X25519 key agreement and AES-256-GCM, with the sender, recipient and signature hidden inside the ciphertext and messages padded to blocks of 256 bytes), and the Reticulum/LXMF layer adds its own encryption to the recipient. A relay can infer patterns, for example that two addresses communicate regularly. Anyone who knows which address belongs to which person can draw the same conclusion.
- **A gateway for a single contact and finding a mailbox.** You can agree on a different gateway with an individual contact. Your phone connects to a gateway a contact proposed only after you agree, and that gateway learns only of the contacts you use it with. At most 4 such gateways besides the main one; each sees the same as the main gateway. While you have no mailbox, the phone remembers the addresses of up to 4 mailboxes that announced themselves on the network and offers them to you. A mailbox that runs directly on a gateway you added is noted with that gateway even if you already have one, and its address is included when you share that gateway's connection. When you choose a gateway, the screen says that a mailbox running directly on it will be set up with it: the app first tests that mailbox and then starts using it, also later if it announces itself only then, unless you remove it or already have another one. It never sets any other mailbox by itself. When you test a mailbox, the phone stores a short encrypted message to itself there, checks that it comes back and deletes it.
- **Introducing two contacts.** An adult can introduce two of their contacts to each other. Both first receive only the other's name and the name of the person introducing them. Only when a person agrees does their phone send the introducer their display name, public key and the address of their gateway and mailbox, if they use one. Once both have agreed, the introducer's phone passes these details to each of them and both are saved as contacts. No health data and no sharing permissions are passed on. Nobody is told about a refusal; an introduction that not both agree to ends after 30 days. A contact passed on this way is marked as not checked until you compare the key fingerprint with them: until then it cannot be used for a family link and the app warns you before you share data. A phone set up for a child does not offer introductions and silently discards requests for them.
- **Pairing a contact.** When you add someone from their QR code, your phone sends them an end-to-end encrypted pairing hello with your display name, your public key and the invitation from their code, so that their phone can offer to pair back once they have compared the key fingerprint. When you accept someone's pairing request, your phone answers with the same hello (your display name and public key, without an invitation), so that their phone knows the pairing is mutual. The invitation is a random value their phone put into its own QR code; it tells their phone that you really saw their code, and only such a request raises a notification there. Nothing is paired automatically. Messages from phones you are not paired with are discarded; this phone only keeps a short list of pairing requests and of unpaired phones that tried to reach you (address, the name and key from a pairing hello, the type of message; at most 16 requests and 5 traces) until you accept, decline or hide them, for at most a month after their last message. So that a handled request is not shown again, the phone remembers the addresses whose request you declined (at most 64) and, for about a month, the time of a hello you accepted. So that it does not prompt you about messages from someone you removed from your contacts or whose trace you hid, it also remembers those addresses for three months (at most 64); a pairing request from them is still shown. When you remove a contact or decline a request made with your code, the invitation in your code is replaced. The list and the invitation of your own code stay on this phone and are not part of the backup.
- **Recipients.** Your contact receives exactly the fields you have granted, in a newly built sanitised form (not a copy of your records). Activity routes can hide a privacy zone; precise start time is a separate option.
- **Every contact: which message types your app understands.** So that newer and older versions of the app can work together, your app tells each of your contacts which protocol version and which message types its version understands (a technical message called `peer.capabilities`). The list is the same for everyone who runs the same version of the app and contains no health data. It is sent after you add a contact and again whenever the list changes, usually after an app update, **also to contacts you share nothing with**. A contact can tell from it roughly which version of the app you use and that your phone was online at that time.

You can run the app in **local-only** mode (no gateway connection) or in **own node** mode: the app then connects only to the gateway node you chose and neither advertises itself nor looks for other phones on the local network.

**In the background.** Imports and sharing run as short scheduled jobs that Android may delay. The app keeps no permanent connection to your contacts in the background.

### 5.6 Google Play and Google Play services

The app is distributed through Google Play. Google processes information about the installation, updates and (if you opted in on your device) usage and diagnostics under its own policies; the Pulse4 provider receives only the aggregate statistics that Google Play Console provides to developers. The app uses one Google component, and it sends technical data to Google:

- **Google Play in-app update** to check for and install new versions of the app. According to Google, it sends device metadata and the app version to Google Play. The check runs each time you open the app or return to it, and when you tap Check for updates.

**QR codes are not read by a Google component.** To scan a pairing code or a Reticulum node configuration, the app uses the phone's camera through Android's CameraX library and decodes the code itself with the open-source ZXing library. Camera frames are processed only in the phone's memory and discarded straight away; nothing is stored or sent to anyone, and the scanner contains no analytics. The camera permission is requested only when you tap the scanner (section 13); without it you can paste the code as text. The scanner works the same way for adults and children.

### 5.7 What the app does not do

- It has no advertising, no analytics of its own, no crash-reporting service (no Firebase, Crashlytics or similar) and no "phone home" to the provider. None of its data flows is used for analytics (section 5.6).
- It does not sell, rent or trade data.
- It does not use your location and does not request location permission.
- It does not link data from different services into a profile held anywhere outside your phone.

### 5.8 Diagnostics you send to us

The diagnostics screen (used mainly for the experimental direct Garmin watch connection) can build a ZIP package for the developer. **Nothing is sent automatically.** The package is created only when you ask for it, and it leaves the phone only when you share or save it yourself, after a consent dialog that lists its contents.

- **What it can contain** (you choose the parts): device and app information (phone model, Android version, app version), a record of Bluetooth communication with your watch without the content of the messages (only their kind, time and size, and live values: heart rate, steps, Body Battery, respiration, calories, floors and intensity minutes), a list of files received from the watch, the app log if you had turned it on, and, **only if you tick it, original FIT files from your watch (up to 60)**. FIT files contain health data (heart rate, sleep, HRV, stress) and activities **including GPS tracks**, which can reveal where you live. The app removes the serial number of your watch from the package. The package also contains a short note recording your consent.
- **Who receives it.** Whoever you send it to. If you send it to the provider (contact in section 2), the provider becomes the controller of the personal data in it.
- **Purpose and legal basis.** Finding and fixing faults in the app. The legal basis is your **explicit consent** (GDPR Article 6(1)(a) and, for health data, Article 9(2)(a)), given in the consent dialog. Sending diagnostics is voluntary and the app works without it.
- **Retention.** The provider deletes a received package once the fault is resolved, and **no later than 30 days after receiving it**. It is not passed on to anyone else and is not used for any other purpose.
- **Withdrawal and deletion.** You can withdraw consent and ask for deletion at any time by writing to the contact in section 2; the package is then deleted without delay.
- **On your phone.** The unencrypted copy prepared for sharing is deleted from the app's cache right after saving, or within about 15 minutes after sharing, and again at every start of the app. A copy you saved yourself, or one kept by the app you shared it with (for example your e-mail), is yours to delete.

## 6. Sharing with family and circles

- **Off by default.** Nothing is shared until you create a share grant. You choose recipients, the data fields (for example sleep duration only), the time scope (once, from a date, or continuously from today) and for activities the level of detail, a privacy zone and whether exact start time is included. A new continuous share also sends a short recent history: the last 7 days for direct sharing and the last 60 days in a circle. A recipient added later to an existing share receives everything from the start of that share; the app shows this date range before you confirm.
- **Circles.** A circle is a named group with an admin. Being in a circle does not by itself give anyone access to your data. Only a grant that names you as a recipient does. Circle membership messages are exchanged between members' phones. So that members can share although each of them paired only with the admin, the admin's phone passes each member's public key, and the name the member paired with the admin under, to the other members. A key passed on this way is used for the circle only: the app takes no family-link or consent request from a member you have not paired with yourself. With membership messages the admin's phone also sends the signed history of the circle's admins (the identifiers and public keys of those who founded and administered the circle); a new member's phone uses it to check that the invitation comes from a real admin of the circle, and members keep it. A circle that cannot be checked this way (it was created in an older version of the app, another member took it over, or no history came) appears on an adult's phone only after you confirm the invitation; whoever invites you learns that you have not confirmed yet, joined, or declined. When a member leaves the circle, the app removes its key and what it shared with you in the circle within 14 days. When a member has not heard from any of a circle's admins for 30 days (for example because they lost their phone), the member can take the circle over: every member sees this, the admins have 14 days to keep their role, and the former admins then stay in the circle as members. An admin can ask the members to share chosen kinds of data with the circle. The request contains only the kinds of data; it turns nothing on, each member picks and confirms what to send, and the app tells nobody that something was left out. An admin can set a shared goal for the circle (for example 100 km or 100,000 steps together in a week). The admin's phone sends the members only the goal itself, no measured values. How much of it is done is calculated by each phone on its own, from the activities or daily step counts the members share with it and from your own that you share in the circle. If the goal needs data the circle does not ask for yet, the admin's phone also sends the members a request to share it; nothing is sent because of the goal unless you confirm it. An only admin who erases all their data hands the circle to another member instead of dissolving it for everyone.
- **Parent-to-child weight.** If a parent has connected a Withings child profile and turned on forwarding, that child's weight is sent to the child's phone over the same encrypted channel. The child's phone stores it only if the child has turned on receiving it.
- **Training plans.** Sharing a plan lets a recipient view, copy, propose changes to or edit it, according to the right you give.
- **Praise for an activity.** You can praise an activity somebody shares with you with one tap. The message goes only to the activity's owner, not to the other members of the circle, and contains only the activity's identifier, the order of the change and whether the praise stands or was taken back. No text can be written. A minor can praise only in a circle a parent approved, or their own verified parent directly.
- **Narrowing is immediate.** You can stop or reduce sharing at any time. Queued messages for a stopped grant are cancelled before they leave your phone.

## 7. Limits of taking data back

When you stop sharing, remove someone from a circle, or (for a child) a parent withdraws an approval, the app stops sending, cancels what is still queued and asks the recipient's app to remove the data it already received. Be aware that:

- Data **already delivered** to a recipient's phone cannot be forcibly erased. The request to remove it is carried out by the recipient's app and cannot be enforced. A recipient could also have copied, photographed or screenshotted what they saw.
- A recipient who is **offline** learns about the change only when they next connect.
- A copy of an undelivered message may remain on a **propagation node** operated by a third party until it expires or is collected.
- The app tells you about these limits where you revoke sharing.

## 8. Children and parental approval

*This section applies from version 0.2.4.*

Pulse4 is designed so that it can also be used by children from 6 years of age with a parent's involvement. These are the rules the app applies.

**Date of birth.** When the app is first opened after installation, it asks for the user's **date of birth** (day, month and year, typed in; nothing is pre-filled). From it the app works out only whether the user is an adult (18 or older) or a child. This is a **self-declaration**. The app cannot verify it. **The date of birth is stored only on this phone**, is not included in the backup and is never sent to the provider or to other users. Phones that already had the app before this feature was added are **not** asked: they are treated as adult automatically, unless the phone already had a verified link to a parent or had been set up as a child, in which case it stays a child phone. The question is only shown on a new installation.

**Adult.** The app works normally.

**Child.** The app marks this phone as belonging to a child immediately. The first required step is to **add a parent**: the child pairs with the parent's phone (by QR code) and sends a family-link request. **Until the parent has accepted this request on the parent's device, the app is blocked.** In that state the child can only pair, send or resend the request, cancel it, or correct a mistyped date of birth (once, and only until a parent has accepted the link, see below). The child cannot sign in to Garmin or Withings, see metrics or join circles.

**What is different on a child's phone.** Routes are drawn without an online map unless a map source is deliberately chosen in settings. Exchanging any personal data with other people (circles and sharing) always needs a prior action by an adult, as described below. The one exception is pairing itself, which works as on an adult's phone: the person whose code the child scans, or whose pairing request the child accepts, receives the child's display name and public key (section 5.5). The QR code scanner is the same as on an adult's phone: it runs only on the phone and sends nothing anywhere (section 5.6).

**More than one parent or guardian.** A child can be linked to more than one parent or guardian (for example both parents; the app sets a small upper limit). The app unlocks as soon as **one** guardian has accepted the link. Adding a further guardian later needs two things: the new guardian accepts the child's link request, **and** an existing guardian approves adding that person with a signed approval. This prevents a child from appointing a "guardian" of their own to approve things. Every request for approval is sent to **all** linked guardians, and each guardian's phone announces it with a notification (if notifications are allowed; the notice names the child but contains no health data and no details of the request). **Any one** of them can approve or reject it. The first valid decision counts, and the other guardians then see that it has already been decided and by whom.

**Parent approves each step separately.** After the link is accepted:

- Every **circle the child wants to join or create** is a separate request that the parent approves or rejects. The parent sees the circle's name, its admins and members, and what is being asked. Members an admin adds later need no new approval, but the child's phone tells the parent who joined (the member's name and identifier), and the parent can then revoke the circle's approval.
- The parent approves what the child **shares with others** and which circles it joins. Data that others send to the child (paired contacts and members of an approved circle) is not approved separately.
- Every **new or widened data sharing** (new recipient, additional data fields, additional plan rights, a wider time scope or a new data source) is a separate request that the parent approves or rejects. The parent sees the recipients, the fields and the scope, compared with what was approved before.
- The child's phone does not send circle-membership messages or start the sharing until the approval has arrived.
- **Narrowing or switching off sharing never needs approval.**

**How approval is checked.** An approval is a digitally signed message created on the parent's phone with the parent's private key. The child's phone verifies the signature against the parent's public key (the one it received when the link was set up), checks that the approval answers one of its own outstanding requests, has not expired and has not been used before, and that it matches exactly what was requested. Each approval can be used once and has an expiry time. The approval is sent over the same end-to-end encrypted channel.

**A parent can withdraw at any time.** Any linked guardian can revoke a specific data-sharing approval or a circle approval (the child's phone then leaves that circle and revokes its sharing to it), including approvals that another guardian gave. The approval that added another guardian cannot be revoked by a guardian. A guardian leaves the family only by removing their own family link; no guardian can remove another guardian's link. Approvals belong to the family: they stay valid when one guardian leaves, as long as at least one guardian remains linked. The revocation is signed and is applied on the child's phone as soon as it is received. When the **last** guardian link is removed, all approvals are revoked and the app returns to the blocked "waiting for parent" state. A child cannot remove a family link to a parent once the parent has accepted it: a link can be removed only by the parent of that link (each parent only their own), because otherwise a child with two parents could drop the stricter one. A child can only cancel its own request that the parent has not yet accepted, and reject an incoming request. A mistyped date of birth can be corrected on this phone once, and only until a parent has accepted the link; the correction opens the same neutral date entry again. After that, returning to adult is possible only with a signed release from a linked guardian.

**When a guardian loses their phone.** The child's phone can replace a guardian who lost their phone without a backup by that guardian's new phone, which the child pairs with in person. The other guardians and the old phone get a notice with the names under which the child's phone knows both identities; the notice is repeated every day and any of them can refuse the replacement. If there is another guardian, adding the new phone also needs that guardian's usual approval, and their refusal ends the replacement. The new phone takes over the place and the approvals of the old guardian, and the old link ends, only after 7 days without a refusal, counted from the moment a guardian's phone confirmed that it shows the notice; as long as no guardian's phone has confirmed it, the child's phone waits four weeks from the old phone's last sign of life instead. The child's phone counts time that really passed, so moving its clock does not shorten the wait. After a refusal the same guardian cannot be proposed for replacement again for 30 days. A guardian whose link was removed cannot come back this way. When a child has only one guardian, the app suggests adding a second one.

**End of the supervision by date of birth.** When, by the date of birth stored on the child's phone, the child turns 18, the phone tells the guardians, **without the date itself**, and repeats the message every week. On a phone that has ever been supervised the date cannot be changed. Each guardian can object within 30 days, counted from the moment that guardian's phone confirmed that it shows the message. The supervision ends by itself only when every guardian's phone has confirmed the message and none objected in that time; the phone then becomes an adult's phone. An objection is final: after it only a guardian can release the child. A guardian can also release the child at any time. A phone that became a child's phone by accepting a parent's link, although an adult's date of birth had been entered, is released only by a guardian. If the child never had a linked guardian, the date of birth alone decides; if all guardians have left, the phone waits the 30 days and then ends the supervision.

**What is stored and where.** The date of birth, the resulting age declaration, the family link and the approvals are stored **only on the phone, in the encrypted database**, and are not sent to the provider. **The date of birth is never part of a backup.** The age declaration, family links and approvals are in a backup only if you include your identity in it (section 9): the new phone then continues as the same family member and the supervision of a child goes on. The date of birth stays on the old phone, so on a child's new phone the supervision does not end by date by itself; a guardian can end it by releasing the child. They are visible to the other parties in the link only to the extent needed for it to work (for example each guardian sees the child's requests, and the decisions and approvals of the other guardians).

**Limits you should know about.**

- Enforcement happens **on the devices**. There is no server that can verify or enforce it. Someone with full control of a phone (for example a rooted phone or a modified app) can bypass it.
- **Clearing the app's data or reinstalling resets the date-of-birth question.** A child who does this and enters an adult's date of birth removes the restrictions on that phone. Parents should keep that in mind.
- The app cannot tell whether the person who accepts the family link really is the child's parent or legal guardian. Parents should pair in person with their own child. Any single linked guardian can approve, so every guardian should be someone you trust.
- Data **already delivered** to other phones cannot always be recalled (section 7).
- If you have a child profile on Withings or Garmin, those services have their own age rules and terms. Parents are responsible for choosing whether to connect them.

## 9. Backup and export

The app can export an **encrypted backup file** that you create and save yourself using Android's file picker, to any location you choose.

- It contains: your measurements (observations), your activities, GPS tracks and training plans.
- **Optionally your identity.** When you include your identity ("move to a new phone" or "backup in case of loss"), it also contains your private Reticulum identity key, your contacts, sharing grants, circles, family links, guardian approvals, the age declaration, data that other people shared with you, the record of what was sent and received, and messages not delivered yet. The new phone then continues as you: contacts, circles and family links keep working without new pairing.
- **Two phones must never use one identity.** When moving, this phone stops using the identity before the file is written: it sends and receives nothing until you take the identity back. A backup in case of loss keeps this phone running, and restoring it asks you to confirm that the old phone is gone. Such a backup still holds sharing you ended after it was written, so after the restore the app sends your data to nobody until you have seen whom the backup shares with and confirmed it (Settings, your identity). An identity can be taken over only on a phone where nothing is set up yet (no contacts, sharing, circles or family links).
- It does **not** contain: Garmin or Withings tokens, passwords, the date of birth, or the keys the network uses to protect single messages (ratchets). Without the identity it also does not contain your Reticulum private identity, contacts, sharing grants, family links, guardian approvals or the age declaration.
- It is encrypted (AES-256-GCM) with a key derived from a passphrase you choose (at least 12 characters) using PBKDF2. If you lose the passphrase, the file cannot be opened. The provider cannot help recover it.
- **Restoring.** After you pick a file and enter its passphrase, the app first shows what the file holds and what a restore would add; nothing is written until you confirm. A restore only adds what is missing: it does not overwrite or delete records on the phone. The one exception is shown in the preview: measurements that the backup lists as "not mine" are hidden on this phone too.
- Restoring without the identity creates a new network identity on the new phone: contacts and sharing have to be set up again, and a child has to go through the parent pairing again.
- Whoever has a file with the identity and its passphrase can act as you towards your contacts. Protect it like the phone itself. If the file or the old phone got into the wrong hands, change your identity key (section 5.5).
- If you save the file in a cloud-synced folder, that provider will hold the (encrypted) file.

## 10. Logging

- **Release builds** (the version from Google Play) keep logging to a minimum: informational and debug messages do not go to Android's system log, warning and error messages are cleaned of e-mail addresses, tokens, cookies, session identifiers, passwords and host names with ports, shortened, and stripped of stack traces. Logs stay on the phone in Android's system log and are not sent anywhere by the app. The separate in-app log is off unless you turn it on. While it is on it also records informational messages: the progress of imports and of deliveries to your contacts with times and message kinds, with contact addresses shortened to their first characters. It leaves the phone only as part of a diagnostics package you send yourself (section 5.8).
- **Debug builds** (developer builds that are not distributed through Google Play) log more verbosely without this cleaning and include a developer command receiver. Do not use debug builds with real data on a phone you share with others.
- The Withings login diagnostic screen shows a redacted record of recent sign-in attempts (up to 30 entries). It is stored locally and is copied out only if you press the copy button.
- Your pairing code and the Withings diagnostic record are copied to the clipboard marked as sensitive, and the app removes them from the clipboard again after about two minutes. It recognises them by its own mark on the clipboard entry and does not read the clipboard content for this. While the app is in the background Android does not let it look at the clipboard, so it then clears the clipboard without checking; something else you copied during those two minutes can disappear with it.
- Settings, About can copy a **status report** to the clipboard: app version, the time and error code of the last sync per data area, the state of one-off data maintenance, the number of your contacts with how many of them announced their app version or use an older one, the number of messages waiting for a contact to update the app, the reasons Android recorded for recent app exits and the app's own record of its recent crashes. It contains no measurements, names or credentials and the app does not send it anywhere; you paste and send it yourself if you want to.
- When the app crashes, it writes a short record on the phone: the time, the app version, the type of error and where in the app's code it happened, without the error text. It keeps the last five records outside the backup, and they leave the phone only in a status report you copy yourself.

## 11. Retention and deletion

The provider holds no data about you, except a diagnostics package you sent (section 5.8), so retention is under your control.

### How to delete your data in Pulse4

- **Data on your phone.** Clear the app's storage in Android settings, or uninstall the app. Delete backup files you saved separately.
- **Data in your Garmin and Withings accounts.** Delete it directly with those services. This includes workouts, activity edits, weigh-ins and watch data that Pulse4 wrote to your Garmin account at your request.
- **A diagnostics package you sent us.** Ask for its deletion at **pepe.kocourek@gmail.com**; you do not need the app for this. We delete the whole package, including any files from your watch. Without a request we delete it no later than 30 days after receiving it.

The table shows what each step does. Section 7 covers data other people have already received.

| What you do | What happens |
|---|---|
| **Disconnect Garmin or Withings** in the app | The related tokens, sessions and remembered password are deleted from the phone; with Withings also the key and raw readings of an added watch. Already downloaded measurements stay in the app. |
| **Remove a child profile / revoke sharing / leave a circle** | Forwarding or sharing stops. See section 7 for what cannot be recalled. |
| **Clear the app's storage** in Android settings, or **uninstall** the app | The database, secrets, original activity files, settings, identity key, date of birth, age declaration and approvals are deleted from the phone. Data already delivered to other phones, and data at Garmin, Withings, relays and map providers, is not affected. |
| **Delete the backup file** | You delete it yourself where you saved it. The app cannot reach it afterwards. |
| **Send a diagnostics package to the provider** | The provider deletes it once the fault is resolved, at the latest 30 days after receiving it, or earlier at your request (section 5.8). |

Data sent to a propagation node is kept by that node under its operator's rules. The app stops retrying undelivered messages after a limited time (about 7 days for superseded summaries and 14 days for messages stored on a propagation node).

## 12. Your rights

Depending on where you live, you may have rights over personal data, such as access, correction, erasure, restriction, portability and objection, and the right to complain to your local data-protection authority. Because the provider holds no copy of your data, these rights are exercised mainly **locally and with the services you choose to use**:

- **Access.** Everything the app holds about you is visible in the app. The encrypted backup lets you export your measurements, activities and plans (section 9).
- **Correction.** Correct data at its source (Garmin, Withings) or by entering new values. Measurements from those services are re-downloaded from the source.
- **Erasure.** Disconnect accounts, revoke sharing, then clear the app's storage or uninstall (section 11).
- **Portability.** The encrypted backup is the app's own container and is meant for moving between phones running Pulse4. It is not a general-purpose export format.
- **Withdrawing consent.** Disconnecting an account, turning off a data source or revoking a share stops further processing at once.
- **Third parties.** For data held by Garmin, Withings, map providers, relay operators or the people you shared with, exercise your rights with them.
- **Parents and children.** A parent can withdraw individual approvals at any time and leave the family by removing their own link; a child cannot remove a link the parent has accepted (section 8).

For a diagnostics package you sent to the provider (section 5.8) you can exercise all of these rights directly with the provider, including withdrawing consent and having the package deleted.

If you write to the contact in section 2, the provider will tell you what it can and cannot do. Apart from such a package, it cannot look up data that it does not have.

## 13. Permissions the app uses

| Permission | Why |
|---|---|
| Internet, network state | Download from Garmin and Withings, map tiles (unless the map is turned off), Reticulum gateways |
| Wi-Fi state, multicast, local network | Find and reach other Pulse4 phones on the same Wi-Fi |
| Health Connect read: weight, body fat, sleep, heart rate, resting heart rate, heart-rate variability, steps, exercise, distance, total calories, background read | Optional import of these data from other apps on the phone; distance and calories only for the time of an activity |
| Nearby devices (Bluetooth connect, scan and advertise; on Android 11 and older the legacy Bluetooth permission) | Optional morning HRV test, breathing exercise and heart rate recovery test with a Bluetooth chest strap or watch, optional experimental direct Garmin BLE sync, optional experimental reading of a Withings watch, and handing data over between phones via Bluetooth. Scanning is used only while the handover screen, the heart-rate device list or the screen for finding or adding a watch is open and, if you added a Withings watch, briefly also in the background to find it; advertising only on the handover screen, never to determine location |
| Camera | Only while the QR scanner is open (pairing a contact, adding a Reticulum node); it is requested the first time you tap the scanner. The image is decoded on the phone and discarded at once; nothing is stored or sent. Without it you can paste the code as text |
| Notification access (granted in the phone settings) | Only if you want notifications of the apps you pick on your watch (Garmin without Garmin Connect, or Withings). The content goes only to the watch and is not stored |
| Notifications | Notices about requests that wait for your decision (pairing, family link, a child's approval request, a circle invitation or a new circle member, a circle admin handover or takeover, a proposed change to your training plan, a contact's offer of another relay server, an introduction to another contact, a circle's request to share data, the replacement of a guardian and a coming of age reported by a child's phone), about messages you should see (new members in a child's circle, the end of a supervision, a refused guardian replacement, a guardian's objection to the end of a supervision, a contact that moved to a new key, praise for your activity) and the notification of a running service (a Bluetooth session, a one-time data optimisation after an update). A notice names the person or circle but never contains health data; on a lock screen that hides sensitive content it says only that a new request or message is waiting. So that the same request is not announced twice, the phone remembers the labels of the requests it announced (at most 528; on this phone only, not in the backup). Each group of notices has its own channel that you can turn off in Android settings |
| Foreground service (connected device) | Only while a Bluetooth session you started is running: a manual watch sync, sending a workout to the watch, the morning HRV test, a breathing exercise or the heart rate recovery test; and while the permanent watch connection is turned on |
| Run at boot | Re-plan the scheduled background jobs after a restart |
| Wake lock | Finish a transfer from a watch, a morning HRV measurement, a breathing exercise or a heart rate recovery test while the phone is asleep |
| Vibration | Mark breathing in and out during a breathing exercise, so that you can keep your eyes closed; you can turn it off there. Also a short buzz when the heart rate recovery test detects the end of the effort and when it finishes |

Location, microphone, contacts and storage-wide permissions are **not** requested. The app does **not** ask to be exempted from battery optimisation.

## 14. Security

Beyond the protections above, the app aims to keep peer-to-peer messages authenticated (sender checked, content hash verified, replays rejected). No system is perfectly secure. Please keep your phone updated and locked, choose a strong backup passphrase and report vulnerabilities to the contact in section 2.

## 15. Changes to this policy

When the app changes in a way that affects your data, this policy will be updated and the "last updated" date changed. Material changes will also be mentioned in the app's release notes. Earlier versions can be found in the project's repository history.

## 16. Third-party names

Garmin, Withings, Polar, COROS, Suunto, Google, OpenStreetMap, OpenTopoMap, CyclOSM and Reticulum are the property of their respective owners. Pulse4 is an independent project and is not affiliated with or endorsed by them.

---

## Deployment notes (not part of the policy)

- Google Play requires a **public, non-editable URL** for the privacy policy, reachable without sign-in, and the same policy must also be linked inside the app. The app links to the repository file view of this file (string `play_privacy_policy_url`; the link is in Settings, About, in the diagnostics screen and on the Health Connect rationale screen). If the policy moves to **GitHub Pages** or another address, change that string in both languages and the URL in Play Console together.
- The header names the app version the policy describes. `PrivacyDocsConsistencyTest` fails when it differs from `versionName` in `app/build.gradle.kts`: re-read the policy against the code before raising it. The same test keeps the generated field table in section 3 in step with the code (`PULSE4_UPDATE_DOCS=1 ./gradlew :ui-logic:test --tests "*PrivacyDocsConsistencyTest*"` rewrites it).
- Section 5.8 promises deletion of received diagnostics within 30 days. Whoever receives such packages must actually do this.
- Items that still need verification against official sources are listed in [PRIVACY_OPEN_ITEMS.md](PRIVACY_OPEN_ITEMS.md). Do not describe this policy as compliant with any law or store policy until they are resolved.
- Keep the Play Console "Data safety" answers consistent with this document. The proposed answers are in [PLAY_DECLARATIONS.md](PLAY_DECLARATIONS.md), together with the Health apps, Families and foreground-service declarations and the store-listing text.
