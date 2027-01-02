<h1 align="center">HealthLog Sync for Android</h1>

<p align="center">
  Reads your data from Health Connect and sends it to your own <a href="https://github.com/MBombeck/HealthLog">HealthLog</a> server, in the background.<br />
  <strong>Your Android health data on your server.</strong>
</p>

<p align="center">
  <a href="https://github.com/MBombeck/healthlog-android-sync/releases/latest"><img src="https://img.shields.io/github/v/release/MBombeck/healthlog-android-sync?sort=semver&color=success&cacheSeconds=60" alt="Latest release" /></a>
  <a href="https://github.com/MBombeck/healthlog-android-sync/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/MBombeck/healthlog-android-sync/ci.yml?branch=main&label=CI" alt="CI status" /></a>
  <img src="https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&logoColor=white" alt="Android 9 or later" />
  <img src="https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue.svg" alt="License: Apache-2.0" /></a>
</p>

<p align="center">
  <a href="https://github.com/MBombeck/healthlog-android-sync/releases/latest/download/healthlog-sync.apk"><strong>Download the latest APK</strong></a>&ensp;|&ensp;
  <a href="https://healthlog.dev/">healthlog.dev</a>&ensp;|&ensp;
  <a href="https://github.com/MBombeck/healthlog-android">Full Android app</a>&ensp;|&ensp;
  <a href="https://github.com/MBombeck/HealthLog">Server project</a>&ensp;|&ensp;
  <a href="https://github.com/MBombeck/healthlog-iOS">iOS app</a>&ensp;|&ensp;
  <a href="https://github.com/MBombeck/healthlog-android-sync/issues">Issues</a>
</p>

---

> [!TIP]
> **There is a full app too: [HealthLog for Android](https://github.com/MBombeck/healthlog-android).** It does much more: medications with reminders, charts and scores, documents, doctor reports, the optional coach and a widget with the next dose. The same Health Connect sync is built in, so one of the two is enough.
>
> It is an early version. So far it has only been tested on emulators, and your server cannot send it push messages yet, so please do not rely on it as your only medication reminder. The source and the APK are free; on Google Play it will cost €1.99 later.
>
> Stay with HealthLog Sync if you look at your data in the browser and only want the background sync, if your server is still on 1.50 (the sync in the full app needs 1.51.0), or if you want to send screen time, which the full app does not do.

HealthLog Sync is a small Android app that does one thing: it reads what you allow in Health Connect and sends it to the HealthLog server you run yourself, in a homelab, on a NAS or on a small VPS. There are no charts, no medications and no coach in it. To look at your data you use HealthLog on the web, which works well on a phone too. Think of it as a feeder, not a second HealthLog.

HealthLog Sync is not a medical device and does not diagnose, treat, cure, or prevent any medical condition. Please ask a healthcare professional for medical advice, diagnosis or treatment.

On Android, Health Connect is where Samsung Health, Withings, Oura, Garmin, Fitbit, blood pressure and glucose apps put their data. Reading Health Connect gets you roughly what HealthKit gives the [iOS app](https://github.com/MBombeck/healthlog-iOS).

## Screens

<p>
<img src="docs/screenshots/en/01-pair-scan-light.png" width="200" alt="Pairing">
<img src="docs/screenshots/en/06-status-first-import-light.png" width="200" alt="First import">
<img src="docs/screenshots/en/08-status-battery-dark.png" width="200" alt="Status with battery hint, dark">
<img src="docs/screenshots/en/11-error-token-revoked-dark.png" width="200" alt="Connection revoked, dark">
</p>

Every screen in every state, light and dark, is on the [contact sheet](docs/screenshots/contact-sheet-en.png) ([German](docs/screenshots/contact-sheet-de.png)); the single images are in [`docs/screenshots`](docs/screenshots). CI renders them on each run with [Roborazzi](https://github.com/takahirom/roborazzi) and Robolectric from the samples in `ui/Samples.kt`, which also back the Compose previews, and keeps them as the `screenshots` artifact. The look follows HealthLog on the web and on iOS: monochrome, the ink is the accent, colour only where a state means something.

## Status

This is an early preview, in daily use by a few testers. The server side ships with **HealthLog 1.50.0**; HealthLog 1.51.0 (2 January 2027) adds more data types and the workout detail listed below; everything else works with 1.50. What changed in the app is in the [changelog](CHANGELOG.md). The app checks `GET /api/version` for the feature `health-connect.sync` before it pairs, and says so plainly when a server doesn't offer it yet. The wire shapes follow the server's OpenAPI document under `/api/health-connect/*`; the design notes are in [`docs/KONZEPT.md`](docs/KONZEPT.md) (German).

## Getting the app

The newest build is always at the same address:

**[releases/latest/download/healthlog-sync.apk](https://github.com/MBombeck/healthlog-android-sync/releases/latest/download/healthlog-sync.apk)**, with its checksum next to it ([`healthlog-sync.apk.sha256`](https://github.com/MBombeck/healthlog-android-sync/releases/latest/download/healthlog-sync.apk.sha256)). Check it with `sha256sum -c healthlog-sync.apk.sha256`. [Obtainium](https://github.com/ImranR98/Obtainium) can follow the repository and install updates.

Releases from v0.1.1 on carry a **signed release build**, so a newer release installs over an older one and keeps your pairing. The v0.1.0 preview was a debug build with a throwaway key; if you installed that one, uninstall it once and pair again.

### Help us get HealthLog on Google Play

Google wants at least 12 testers for 14 days before an app can go public. If you have an Android phone, please join the [test group](https://groups.google.com/g/healthlog-android-beta) with the Google account you use in the Play Store. HealthLog Sync comes first. I'll post the install link in the group as soon as Google has approved the test. Until then you can use the APK from the [releases page](https://github.com/MBombeck/healthlog-android-sync/releases/latest). The Play version leaves out screen time, because of Play's rules, and the group hides its member list.

## Requirements

- Android 9 or newer, with Health Connect able to read in the background and the full history (see below).
- A [HealthLog server](https://github.com/MBombeck/HealthLog) from 1.50.0 on, reachable over HTTPS. The public demo is read-only and can't take data.

## Supported Android versions

| Android | Health Connect | What you need |
| --- | --- | --- |
| 14 and newer | Part of the system, updated through Google Play system updates | Nothing extra |
| 9 to 13 | A separate app from the Play Store | The current Health Connect app from the Play Store |
| 8 and older | Not available | Not supported |

The app is the same on every version. At every start and before every sync it asks Health Connect two things: is it installed and current, and can it read in the background and further back than 30 days. If Health Connect is missing or too old, the app opens its page in the Play Store (on Android 14 and newer, the system settings) and shows a screen that says what is missing. If it is installed but lacks one of the two reads, the app asks you to update it and stops there. It does not fall back to syncing only while open, or only the last 30 days; a phone that can't do both is told so instead of getting part of your data.

On Android 9 to 13, Health Connect's permission screen and its settings belong to the Health Connect app (Settings, Apps, Health Connect). On 14 and newer they are in the system settings under Security and privacy. The app opens the right one for you.

Without the Play Store (for example a custom ROM without Google apps) there is no Health Connect on Android 9 to 13, so the app can't work there. How the app is tested on these versions is in [docs/TESTING.md](docs/TESTING.md).

## Connecting

In HealthLog on the web, open Settings, Integrations, and choose to connect an Android device. The server shows a QR code, valid for ten minutes; scan it with the phone's camera and the app opens and asks whether to connect to that server, named by its host. Any web page can open such a link, so check the name; nothing is sent before you tap Connect. On a phone that is already connected it says that the new connection replaces the old one, also for another account on the same server. You can also type the address and the code, once your HealthLog shows them as text; up to 1.50.2 it shows only the QR code. No password ever touches the app. The token the app gets can read the sync state and send batches, nothing else. It lasts a year, and every sync near its end moves that out, so a phone in use never expires. Disconnecting the phone in HealthLog's settings stops it at once.

Then the app says what it will do: which data goes to which server, that it happens about once an hour with the app closed too, and that the first run brings your whole history. Below that you pick the groups: activity and workouts, body and vitals, sleep and mindfulness, food and water, and, on its own and off until you switch it on, cycle and sexual activity. Only what your server takes is offered. "Continue to Health Connect" then opens Health Connect, which asks for the types in the groups you left on and for two extra permissions: reading in the background and reading your history. No health data is read before that button, also when the phone still has the permissions from an earlier connection. "Choose data" in the access card opens the same screen later; a group you switch off there is no longer read, even if Health Connect would still allow it.

## What it syncs

What the server takes, and it says so in its sync state, so the app needs no update when that list grows on the server side: weight, body fat and lean mass, blood pressure, resting heart rate, HRV (RMSSD), oxygen saturation, respiratory rate, blood glucose, body temperature and VO2 max as readings; heart rate as a series; sleep with its stages; exercise sessions; steps, active energy and distance as day totals. From HealthLog 1.50.0 on, also hydration as a day total (litres), menstruation flow and period records, which become cycle days, body water and bone mass, mindfulness sessions, meals with their nutrients, and floors climbed as a day total. From HealthLog 1.51.0 on, also intermenstrual bleeding, basal body temperature, ovulation tests, cervical mucus and sexual activity, which land on the day's cycle log; skin temperature, which becomes the night's deviation from the wearable's baseline; height, which fills an empty profile height; and resting energy and wheelchair pushes as day totals. An older server is not asked for these, so the app reads them only once the server lists them.

Also from HealthLog 1.51.0 on, each workout brings its energy, distance, steps, elevation gained, heart rate (lowest, mean, highest), pause time and heart-rate curve, and its GPS track when your server says it keeps routes and you allow it. Health Connect gives a track to another app only while that app is open, and only with your permission: the app keeps a list of the workouts whose track is still to come, shows a card with their number, and "Allow" opens Health Connect's own dialog, where you can share this one route or all of them. With all allowed, the tracks of workouts synced in the background go out the next time you open the app. Workouts synced before are read once more the first time the app meets such a server, so they get their detail too, and once more when you later allow one of the types that detail is read from. Heart rate, energy and distance often reach Health Connect after the workout itself, so the app looks at each workout again for two days and sends it once more when they have changed. Every reading also says how it was recorded (automatically, by you, or during an activity), and sleep, workouts and mindfulness sessions keep their title and note. Oxygen saturation older than 90 days goes out as hourly means, like heart rate, and batches go compressed.

- The first run reads your full history in small steps that survive restarts. It takes turns: the latest week of every data type first, then the week before for every type, and so on, so recent days are complete long before the oldest data has arrived. The status shows that a sync is running and how many data types are done. It runs as a foreground service with a notification, so it keeps going, in one piece, when you close the app; from Android 15 on the system ends such a service after six hours in a day, and the import goes on in short steps, one after the other. "Pause" in the notification ends the service at once. After that only the hourly syncs carry the import on, for at most seven minutes each, until you open the app or tap "Sync now". With the battery exemption the app also takes the service up again by itself, for instance after a restart.
- If you allow the history only later, the next run reads what is older than the last 30 days, without starting over.
- After that, the app only picks up what changed, using Health Connect's change log, including deletions. When the app was not run for so long that Health Connect dropped its place in that log (30 days), it goes through the history once more and sends what was written since, also readings entered late for an earlier day.
- Steps, active energy, distance, floors, resting energy and wheelchair pushes go out as daily totals computed by Health Connect, so a phone and a watch are never counted twice. Heart rate older than 90 days goes out as hourly means. A deletion in Health Connect does not say which day it was on, so the app then counts the last 30 days again; from HealthLog 1.51.0 on, a day left without any data loses its total on the server too, an older server keeps the last one. A heart-rate recording too long for one request (a workout with a reading every second) goes out in parts.
- Every record says where it came from: the app that wrote it, the kind of device and, when Health Connect knows them, the device's maker and model. Maker and model only go to a server that announces it takes them. Day totals have no single origin, because Health Connect merges the apps.
- Hydration goes out the same way, one total per local day. When a change or a deletion leaves a day without any water, the app sends 0 for it, so the day is cleared on the server too. The server stores it only while its Nutrients module is on, and cycle days only while cycle tracking is on.
- A server only gets what it lists in its sync state, so an older one is never sent a type it can't take. After a server update the next run picks the new types up, history included. A type the server stops listing, for instance while its module is off, is forgotten; when the server lists it again, its history is read from the start.
- If you leave a data type out in Health Connect that the server takes, everything else still syncs. The app tells you once per type, not on every run; the access card counts the types your server takes in the groups you left on. A group switched off in the app is your choice and never reported as missing.
- The server decides how records map into HealthLog. When that mapping changes, the app doesn't need an update.
- The app reads. It never writes to Health Connect. Exercise routes (GPS tracks) are fetched only for a server that says it keeps them, and only once you allow them.

## Screen time

Only in the APK from GitHub. Google Play reserves a view of the installed apps for an app's main purpose, so the Play build has no screen time and asks for neither usage access nor the list of apps.

When the server takes screen time, the app shows a "Screen time" card. It stays off until you allow usage access in Android's settings; everything else syncs without it. Once allowed, each day goes out as one total: minutes in front, minutes after 21:00, unlocks, and minutes per app category. Launchers and the system UI are left out. App names and packages go along only with "Include app names" switched on; switching it off sends the last week again without them.

Android keeps its usage events for about a week, so the first sync brings over the last seven days and no more. Today is sent on every run and overwritten on the server. The figures are counted from Android's usage events and can differ a little from Digital Wellbeing, which has rules of its own.

## Background sync

Android decides when background work runs. The app asks for a run about once an hour, whenever there is a network and the battery isn't low. A phone that charges overnight syncs at least once a day, unless its maker or Android's pause for unused apps stops the app altogether (both below); during the day it depends on how often you use the app, because Android gives rarely opened apps fewer runs. Opening the app always syncs. When your server can't be reached, the app tries again after 15 and 30 minutes and then with every hourly run.

Some makers stop background apps hard, Samsung and Xiaomi in particular. The app shows whether battery optimisation is off for it and asks for the exemption with Android's own dialog. It also says when Android starts it only rarely, and when it finds on opening that Android had not let it sync for a day. On Samsung it opens the list "Never sleeping apps" (in German "Apps, die nie im Standby sind"), on Xiaomi the Autostart list, and otherwise links to the page for your phone on [dontkillmyapp.com](https://dontkillmyapp.com). No app can flip those switches for you. "Only on Wi-Fi" holds every sync until the phone is on an unmetered network, and the status says so while one is waiting.

From Android 12 on, the system also hibernates apps nobody has opened for a few months: no background work, and their permissions are taken back. An app that syncs by itself is exactly the kind you never open, so the app shows a card for it until you switch it off in its App info ("Pause app activity if unused"; the wording differs between versions) or put it off. When Android has taken the permissions back, the app says "No data allowed" as soon as you open it and leads to Health Connect, also when screen time still goes out.

When something only you can fix happens (the server revoked the token, a permission was taken away, background reading is off, Health Connect needs an update), you get one notification for it, not one per hour. Two problems on the server's side are said as well: a certificate the phone doesn't accept, once that has lasted an hour, and a server that has not answered a single call for a day. The two count as one, and the clock starts with the first call that fails, so a phone that was off or without a network doesn't set it off. Everything else the app can retry on its own (no network, a busy server, Health Connect asking it to slow down) stays out of your notifications and shows in the app.

## Privacy

Your data goes from Health Connect to the server you paired with, over HTTPS, and nowhere else. The app has no analytics, no ads, no crash reporting, no Google Play services and no Firebase, and it sends nothing to the developer. [docs/privacy.md](docs/privacy.md) is the full privacy policy and names everything the app sends; a test compares it with the code.

The access token is narrow: it can send Health Connect data and read the sync settings, nothing more. It is stored encrypted with a key that lives in the Android Keystore and never leaves the phone. Revoke it in HealthLog under Settings at any time. Disconnecting in the app deletes the token, its key and the local sync progress on the phone. The server does not hear about it, so remove the phone in HealthLog under Settings as well; that ends the token there. Data already on your server stays.

App data is excluded from Android backups and device transfer. If a phone is set up from a backup anyway and the pairing comes along without its key, the app notices, drops the pairing and asks you to connect again, instead of looking connected and sending nothing.

## Building from source

Builds need JDK 17 and the Android SDK; Gradle fetches the platform it needs once you have accepted the SDK licences. Everything else, including the Gradle version, is pinned in the repository.

```sh
git clone https://github.com/MBombeck/healthlog-android-sync.git
cd healthlog-android-sync
./gradlew testGithubDebugUnitTest   # unit tests
./gradlew lintGithubDebug           # lint
./gradlew assembleGithubDebug       # app/build/outputs/apk/github/debug/app-github-debug.apk
./gradlew bundlePlayRelease         # app/build/outputs/bundle/playRelease/app-play-release.aab
```

There are two builds from the same code. `github` is the APK on the releases page. `play` is for Google Play and leaves out what Play's rules don't allow: screen time and the direct dialog for the battery exemption, for which it opens the system's list. The store listing, texts and images, is in [`fastlane/metadata/android`](fastlane/metadata/android), and [`play/permissions.md`](play/permissions.md) has the reason for every permission.

The debug build installs next to a release build and allows plain HTTP, so an emulator can talk to a local server at `http://10.0.2.2:3000`.

A release build is signed when these environment variables are set, and unsigned otherwise:

```sh
SIGNING_STORE_FILE=/path/to/release.jks SIGNING_STORE_PASSWORD=... \
SIGNING_KEY_ALIAS=... SIGNING_KEY_PASSWORD=... ./gradlew assembleGithubRelease
```

The Gradle wrapper JAR is the official one; CI checks it against Gradle's published checksums on every run.

## Releases

A tag `vX.Y.Z` on `main` starts the [release workflow](.github/workflows/release.yml). It runs everything CI runs, builds and signs the APK without any cache, checks its version and its signer, walks through it on an emulator ([docs/TESTING.md](docs/TESTING.md)), and only then attaches `healthlog-sync.apk` and `healthlog-sync.apk.sha256` to the GitHub release of that tag, which becomes the latest release unless a higher version is out already. The R8 mapping goes along as `mapping-X.Y.Z.txt.gz`, to read a stack trace from that version. The file name stays the same from release to release, so the download link above never changes. The version comes from the tag alone (`scripts/version_code.py`). The workflow needs the signing secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` and stops without them. It also keeps the bundle for Google Play as a workflow artifact; that one is not attached to the release.

## How it works

| Piece | Where |
| --- | --- |
| Wire shapes for pair, state and batch | [`api/Wire.kt`](app/src/main/kotlin/dev/healthlog/sync/api/Wire.kt) |
| Health Connect record to batch item | [`health/RecordEncoder.kt`](app/src/main/kotlin/dev/healthlog/sync/health/RecordEncoder.kt) |
| Change log, backfill, resume | [`sync/SyncEngine.kt`](app/src/main/kotlin/dev/healthlog/sync/sync/SyncEngine.kt) |
| One bad record never blocks the rest | [`sync/RefusalBrake.kt`](app/src/main/kotlin/dev/healthlog/sync/sync/RefusalBrake.kt) |
| Background run (WorkManager) | [`sync/SyncWorker.kt`](app/src/main/kotlin/dev/healthlog/sync/sync/SyncWorker.kt) |

Each run first drains the change log of every allowed type, then continues the history backfill, for a few minutes in the background and until it is done as a foreground service, where it looks for new readings again every 45 minutes. A run that finds another one at work ends at once. A change token only moves forward after the server confirmed the batch, so an interrupted run simply repeats, and the server dedupes by the Health Connect record id. Sync progress belongs to one pairing: a run that is still going when you disconnect or pair with another account can't send under the new one. If the server refuses a batch as malformed, the app splits it until the one bad record is alone and skips only that record; the status screen says how many were skipped. While the first import runs, the status screen lists each data type with a tick once its history is in, or the number of entries sent so far; the list goes away when every type is done.

## History

The History screen, above Privacy, keeps what the app did on the phone: which apps write to Health Connect and when the app last sent something from each, the import per data type with what the server stored and what it skipped and why, and the last 30 syncs that sent anything. If an app that writes every day goes quiet for two days, the status card names it. All of it stays on the phone and goes away when you disconnect.

## Troubleshooting

- **"Sync not offered".** The server is older than HealthLog 1.50.0. Update it; the app checks again when you try to pair.
- **The QR code doesn't open the app.** Scan it with the phone's camera app, or type the address and the code in the app when your HealthLog shows them as text (up to 1.50.2 it doesn't). A code is valid for ten minutes and pairs once; "New code" in HealthLog makes another.
- **No sync for hours, or only when you open the app.** The battery settings of your phone hold the app back. On Samsung: Settings, Battery, Background usage limits, and make sure HealthLog Sync is not under Sleeping or Deep sleeping apps (Never sleeping apps is safest), then App info, Battery, Unrestricted. On Xiaomi: allow Autostart. Other phones: [dontkillmyapp.com](https://dontkillmyapp.com). After a restart the first run can take up to an hour.
- **A data type stays empty.** Check that it is allowed in Health Connect (the app's access card shows how many are left out) and that a source app writes it there (Health Connect, Data and access, the type, See all entries). Meals and water need the Nutrients module in HealthLog, cycle records need cycle tracking; once switched on, the next sync reads their history.
- **Readings are skipped.** The History screen names the reason per type. "Not usable" means HealthLog's plausibility check refused the value, for example a respiratory rate outside 3 to 60 breaths per minute, which is almost always a sensor artefact.
- **"Certificate not valid".** The server's certificate has expired, is for another name, or comes from an authority the app doesn't trust. A private authority installed on the phone by hand does not count; use a certificate from a public one such as Let's Encrypt.
- **"Server refuses the sync".** The server answers, but not to the app: the API is switched off in HealthLog, or a proxy or login page in front of it catches the requests under `/api/health-connect/`.
- **"Connection revoked".** The phone was disconnected in HealthLog, or the token ran out after a year without any sync. Pair again; the import picks up without duplicates.
- **Older rows lack the app or the watch they came from.** Disconnect and pair again once with a current app version. The first import runs again, nothing is stored twice, and existing rows learn their origin. Day totals and heart rate older than 90 days stay without one, because they combine several apps.

## Feedback and contributing

- **Run it** against your own server and tell me where it breaks. Phones from Samsung, Xiaomi and other makers with strict battery rules are the most useful reports right now.
- **Open an [issue](https://github.com/MBombeck/healthlog-android-sync/issues)** with the app version, the phone model and Android version, what you tried and what happened. Please leave out server addresses, tokens and health values.
- **Pull requests** are welcome for small fixes and tests. For larger work please open an issue first. [CONTRIBUTING.md](CONTRIBUTING.md) has the build, the tests and the sign-off.

## Security

Please report vulnerabilities privately, as [SECURITY.md](SECURITY.md) describes, never in a public issue.

## License

Apache License 2.0, see [LICENSE](LICENSE). The HealthLog server and the iOS app are licensed separately, under the PolyForm Noncommercial License 1.0.0.

Support the project: [♥ Sponsor on GitHub](https://github.com/sponsors/MBombeck) or [buy me a coffee](https://buymeacoffee.com/mbombeck)
