# Testing

## What CI covers

Every pull request runs the unit tests, lint, and a debug and a release build of both flavours, for Google Play as a bundle (`.github/workflows/ci.yml`). The unit tests include Robolectric runs on Android 9 (API 28), 13 (API 33) and 14 (API 34) in `HealthConnectPlatformTest`:

- the merged manifest: minimum Android 9, a read permission for every type the app uses and for no other, plus background, history and routes, the privacy policy reachable through both entry points (`ACTION_SHOW_PERMISSIONS_RATIONALE` for the Health Connect app on 9 to 13, the `VIEW_PERMISSION_USAGE` alias for the system on 14+), and the Health Connect package in `<queries>`;
- the permission request going to the Health Connect app on 9 to 13 and to the system on 14+, and the settings action for each;
- the Health Connect check on 9 and 13: no Health Connect app, one too old to bind, one too old for background and history reads, and a current one.

### The release APKs on an emulator

The unit tests run on the compiled classes, before R8 shrinks and renames them. The smoke job (`.github/workflows/smoke.yml`) therefore installs both release APKs as they are on an Android 16 emulator and walks through them with `scripts/smoke.py`:

- first start: the pairing screen appears;
- a pairing link: the card names the server, and nothing goes out before "Connect";
- "Choose your data", then a first import with real Health Connect: weight, blood pressure, sleep, heart rate, a workout and steps from 40 days ago arrive at the server with the values that were written;
- a cold start: what was written since goes out by itself, and nothing a second time.

The server is a stub in the script. The first APK meets one that answers as 1.50 does and refuses the fields that version does not know, the second one that answers as 1.51. It is behind HTTPS with a certificate from an authority the emulator is told to trust. The data comes from the small app in `seed/`, which writes to Health Connect as any other app would. A release goes through the same job with its signed APKs before it is published. The last screen and the log of every run are kept as the artifact `smoke`.

On your own computer, with an emulator running (a Google APIs image, not a Google Play one, Android 15 or newer) and a signed release APK:

```sh
./gradlew :seed:assembleDebug
python3 scripts/smoke.py --seed seed/build/outputs/apk/debug/seed-debug.apk --out smoke app/build/outputs/apk/github/release/app-github-release.apk
```

The permissions are given with `adb`, so Health Connect's own dialog is not part of it. Neither are Android 9 to 13, where Health Connect is an app from the Play Store, and a real phone's background limits. That is the manual plan below.

## Manual test plan for Android 9 to 13

Run it on a real phone on Android 13 or older (or an emulator with a Google Play image, API 33). Use the release APK, and a HealthLog server from 1.50.0 on.

### Health Connect missing or old

1. On a phone without the Health Connect app, open HealthLog Sync. Expected: the Play Store opens on Health Connect by itself, once. Back in the app, a screen says Health Connect is missing, with a button to get it. Nothing else is reachable except privacy (and disconnect, if paired).
2. Install Health Connect and return. Expected: the screen is gone and pairing (or the status screen) appears.
3. If an older Health Connect version is at hand (for example a phone that has not updated it in a long time): open the app. Expected: either the same Play Store step, or a screen saying Health Connect is too old for background and history reads, with an update button. In both cases no sync runs; the status never shows a partial first import.

### Permissions

4. Pair with the QR code. Expected: the app names the server and waits for "Connect". After that, by itself, the screen "Choose your data" opens. It names the server, says that the app sends with the app closed too and that the whole history goes along, and offers only the groups the server takes; "Cycle and sexual activity" stands apart and is off. Press back: the status asks for the data, and nothing has been read. Open it again and tap "Continue to Health Connect". Expected: the Health Connect app's permission screen opens (not the system settings), lists the data types of the groups left on and no other, and offers "Access data in the background" and "Access past data".
5. From that screen, open the app's privacy policy link. Expected: HealthLog Sync's privacy page.
6. Allow everything. Expected: the Access card shows all types (the total counts only the types this phone's Health Connect has, the server takes and the groups left on hold, so it is reached on Android 13 too), background on, history on. The first import starts without tapping anything, and no error was shown on the way.
7. Tap "Open Health Connect". Expected: the Health Connect app opens on its settings (Settings, Apps, Health Connect on the phone). Revoke one data type there and return. Expected: the count drops by one. Tap "Choose data", switch "Food and water" off and go on. Expected: the total drops by its types, and new meals no longer arrive on the server.
8. Deny all twice in a row from a fresh install. Expected: the status says "No data chosen yet", not an error, and there is no problem notification. Health Connect stops showing its request; "Continue to Health Connect" then opens its settings instead, and so does "Open Health Connect" in the Access card.

### Sync

9. Tap "Sync now" after allowing everything. Expected: the first import starts with its notification and works through the full history, not only the last 30 days. While it runs, the status says "Syncing" and the count of finished data types moves. After a few minutes the last week is on the server for every type, heart rate included, while older data is still arriving. At the end, check on the server that the oldest entries are older than 30 days, and that a workout with heart rate every second is complete (no "refused" line in the status).
10. Close the app and leave the phone for a few hours on the charger, then a day off the charger. Expected: the status shows recent syncs without opening the app. Note the maker's battery setting (on Samsung: Settings, Apps, HealthLog Sync, Battery, Unrestricted) and whether it mattered.
11. Notifications: on 13 the app asks once for permission; on 9 to 12 it does not ask, and a problem notification (for example after revoking all access in Health Connect and waiting for a background run) still arrives.
12. Disconnect in the app, pair again. Expected: "Choose your data" opens although the permissions are still there, with "Cycle and sexual activity" off again, and nothing arrives on the server before you go on. Then the first import runs again from the start. Then scan a new code of the same server. Expected: the card says that the phone is already connected there and that the code decides whose account gets the data. Tap "Cancel".
13. Switch on "Only on Wi-Fi", turn Wi-Fi off, tap "Sync now". Expected: "Waiting for Wi-Fi". Switch the setting off again. Expected: the waiting run starts at once.
14. Stop the server and tap "Sync now". Expected: "Server not reachable" with the time of the last sync, not "Synced".

### Unused apps and makers' lists (Android 12 and newer)

15. With the battery exemption given, the background card says "Unused apps". Tap "App info", switch the pause for unused apps off, return. Expected: the card is gone.
16. Leave it on and hibernate the app from a computer: `adb shell device_config put permissions auto_revoke_unused_threshold_millis2 1000`, then run the permission controller's job (`adb shell cmd jobscheduler run -u 0 -f com.google.android.permissioncontroller 2`), then `adb shell cmd app_hibernation get-state dev.healthlog.sync`. Open the app. Expected: if the Health Connect permissions went, "No data allowed" with the button to them, before any run has ended. When the last sync is more than a day old, the card below says why and leads to App info, also after an earlier "Later". Note how many permissions are left. Delete the threshold afterwards (`adb shell device_config delete permissions auto_revoke_unused_threshold_millis2`).
17. On a Samsung phone, tap "Never sleeping apps" (in German "Nie im Standby"). Expected: that very list opens. Return: the card is gone. If the battery page or the app info opened instead, the card stays; please report the One UI version.

### The first import in one piece

18. Pair with a server that holds a long history back for more than 45 minutes (a slow one, or several years of data), start the import, close the app. Expected: one notification stays until the import is done or, from Android 15 on, for six hours. Take a reading meanwhile. Expected: it is on the server within about 45 minutes, not only at the end.
19. During the import, tap "Pause" in the notification. Expected: the notification goes at once and does not come back on its own, not even with the battery exemption. `adb shell dumpsys jobscheduler dev.healthlog.sync` lists only the hourly job. The next hourly run carries the import on without a notification, for about seven minutes, and nothing follows it before the next hour. Open the app. Expected: the notification is back.
20. After an import of more than an hour, look at `adb shell dumpsys jobscheduler dev.healthlog.sync`. Expected: no pile of hourly jobs that timed out, and the app is not in the restricted bucket (`adb shell am get-standby-bucket dev.healthlog.sync` is not 45).
21. With the app paired and not opened since, install a newer build with `adb install -r`. Expected: `dumpsys jobscheduler` lists the hourly job without the app having been opened.

### Report

Phone model, Android version, Health Connect app version (Settings, Apps, Health Connect), the steps that did not match, and for step 10 the times of the last syncs. Leave out server addresses, tokens and health values.
