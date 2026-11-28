# HealthLog Sync for Android

A small Android app that reads your data from Health Connect and sends it to your own [HealthLog](https://github.com/MBombeck/HealthLog) server, in the background.

It does one thing. There are no charts, no medications, no coach. To look at your data you use HealthLog on the web, which works well on a phone too. Think of this app as a feeder, not a second HealthLog.

> **Status:** early preview. It needs a HealthLog server with the `health-connect.sync` preview enabled (HealthLog 1.50.0 or later). The server contract is still settling, see [`docs/KONZEPT.md`](docs/KONZEPT.md) and the open questions in the code marked `ASSUMPTION`.

## What it does

- Pairs with your server through a QR code (or by typing the address and a one-time code). No password ever touches the app.
- Reads every data type Health Connect offers: weight and body composition, blood pressure, heart rate and HRV, sleep with stages, exercise, steps and energy, blood glucose, oxygen saturation, temperature, nutrition, hydration, cycle tracking, mindfulness and more.
- Reads your full history on the first run, newest first, in small steps that survive restarts.
- After that it only picks up what changed, using Health Connect's change log.
- Steps, energy, distance and floors go out as daily totals computed by Health Connect, so a phone and a watch are never counted twice.
- The server decides how records map into HealthLog. When that mapping changes, the app doesn't need an update.

## Limits

- Android 14 or newer. Health Connect is part of the system there.
- Background sync is best effort. Android decides when background work runs, and a phone that never opens the app gets fewer runs. Expect at least one sync a day while charging, and more often during the day depending on how you use the phone. Opening the app always triggers a sync.
- Some manufacturers stop background apps aggressively. If syncing stalls, exempt the app from battery optimisation (there's a button for that).
- The app reads, it never writes to Health Connect.
- Exercise routes (GPS tracks) are not read.

## Privacy

Your data goes from Health Connect to the server you paired with, over HTTPS, and nowhere else. The app contains no analytics, no ads, no crash reporting, no Google Play services and no Firebase. The developer receives nothing.

The access token is narrow: it can write Health Connect data and read the sync settings, nothing more. It is stored encrypted with a key that lives in the Android Keystore. Revoke it in HealthLog under Settings at any time. Disconnecting in the app deletes the token and the local sync progress; data already on your server stays there.

App data is excluded from Android backups and device transfer.

## Building from source

Builds need a JDK 17 and the Android SDK (platform 36). Everything else, including the Gradle version, is pinned in the repository.

```sh
git clone https://github.com/MBombeck/healthlog-android-sync.git
cd healthlog-android-sync
./gradlew testDebugUnitTest   # unit tests
./gradlew assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
```

The debug build installs next to a release build (its package name ends in `.debug`) and also allows plain HTTP, so an emulator can talk to a local server at `http://10.0.2.2:3000`.

A release build is signed when these environment variables are set, and unsigned otherwise:

```sh
SIGNING_STORE_FILE=/path/to/release.jks SIGNING_STORE_PASSWORD=... \
SIGNING_KEY_ALIAS=... SIGNING_KEY_PASSWORD=... ./gradlew assembleRelease
```

The Gradle wrapper JAR is the official one for Gradle 8.14.3; CI checks it against Gradle's published checksums on every run.

## Releases

Tagged versions (`v*`) get a signed APK on [GitHub Releases](https://github.com/MBombeck/healthlog-android-sync/releases), with a SHA-256 checksum. A Play Store version follows. The two are signed with different keys, so you can't update one with the other; pick one.

## How it works

| Piece | Where |
| --- | --- |
| Wire shapes for pair, state and batch | `app/src/main/kotlin/dev/healthlog/sync/api/Wire.kt` |
| Health Connect record to batch item | `health/RecordEncoder.kt` |
| Change log, backfill, resume | `sync/SyncEngine.kt` |
| Background run (WorkManager) | `sync/SyncWorker.kt` |

The background job runs about once an hour when there is a network and the battery isn't low. Each run first drains the change log of every allowed type, then continues the history backfill for a few minutes. A change token only moves forward after the server confirmed the batch, so an interrupted run simply repeats; the server dedupes by record id.

## License

Apache License 2.0, see [LICENSE](LICENSE). The HealthLog server is licensed separately.
