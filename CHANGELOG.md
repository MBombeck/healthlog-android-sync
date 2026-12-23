# Changelog

What changed for someone who uses the app. The notes for 0.5.1 and older are on the [releases page](https://github.com/MBombeck/healthlog-android-sync/releases).

## 0.6.0 (not released yet)

This version is about trust in the quiet part of the job: that everything Health Connect holds arrives, that it arrives without you opening the app, and that you are told the real reason when it doesn't. The app now also asks before it reads anything.

It works with HealthLog 1.50.2. What needs a newer server is listed at the end. Install it over 0.5.1; the connection stays, and there is nothing to set up again.

**Before anything is read**

- After connecting, a screen names your server, says that the app also sends while it is closed, and that your whole history comes along. Below it you pick groups of data, and only then Health Connect asks you. A connection you already use goes on as it was; you find the screen under "Choose data".
- Cycle and sexual activity are a group of their own, and off in every new connection until you switch it on.
- A pairing link shows the server it leads to and waits for "Connect". On a phone that is already connected it says that the old connection ends.
- The app no longer asks for power, speed, cadence and total energy. It never used them.

**Your data, complete**

- If you allow the history only later, the app reads what is older than 30 days without starting over.
- After a long time without a sync (30 days), it goes through the history once more and also finds readings that were entered late for an earlier day.
- When entries are deleted in Health Connect, the totals of the last 30 days are counted again instead of the last seven. Days your phone no longer has whole keep the total they had.

**Running in the background**

- The first import runs in one piece and no longer drops into short steps after 45 minutes when the app is closed. New readings still go out in between. A "Pause" button in its notification stops it; the hourly syncs then carry it on slowly until you open the app.
- When your server was away for a while, the app is back with the next hourly sync. It could take up to five hours before.
- Long imports no longer make Android start the app less often afterwards.
- An update of the app takes effect in the background without you opening it.
- On Samsung the app leads straight to "Never sleeping apps". It also tells you about Android's pause for apps you don't open for months, which would end the sync and take its permissions away.

**What the app tells you**

- The status names what is holding a sync up: no Wi-Fi, no network, a server that doesn't answer, a certificate the phone doesn't accept, Health Connect being busy. It offers the button that helps, and battery settings only when Android really didn't start the app.
- You get one notification when your server hasn't answered for a day or its certificate has been refused for an hour, and one when permissions you had given are gone.
- The privacy policy in the app names everything it sends, and the app says that it is not a medical device.

**With a newer HealthLog server**

- HealthLog 1.51.0 (2 January 2027) takes the energy, distance, heart rate curve and the rest of each workout, further data types and screen time. Workouts you already synced are read once more by themselves. When you later allow a type that belongs to a workout, they are read again.
- Heart rate and energy often reach Health Connect after the workout itself. The app now looks at each workout again for two days.
- The GPS track of a workout goes out only when you allow it and your server says that it keeps tracks. A card shows how many workouts are waiting for theirs. A server that doesn't say so, and 1.50.2 doesn't, gets none: the tracks stay on the phone.

The file for a release is still a signed APK at the same address. A build for Google Play is prepared but not in the store yet.
