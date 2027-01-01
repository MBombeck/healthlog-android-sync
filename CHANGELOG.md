# Changelog

What changed for someone who uses the app. The notes for 0.5.1 and older are on the [releases page](https://github.com/MBombeck/healthlog-android-sync/releases).

## 0.6.1 (2 January 2027)

Comes out with HealthLog 1.51.0 and works with 1.50.2 and newer. If you come from 0.5.1, everything under 0.6.0 is new for you too. Install it over the version you have; the connection stays, and there is nothing to set up again.

- A night, a heart-rate series, a weight or another reading that its app revises no longer disappears from HealthLog. Such an app deletes the record in Health Connect and writes it again under the same id, and HealthLog up to 1.50 then deleted the new version too. From this version on the new one stays, with a 1.50 server as well.
- What was lost this way earlier comes back once your server runs 1.51.0. The server asks for it, and the app sends what Health Connect still holds. Without access to your history, that is the last 30 days (MBombeck/HealthLog#2358).
- Update the server first. As long as this version talks to a 1.50 server, a revised night can keep old sleep stages beside the new ones and read too long; in our test 510 minutes instead of 330. With 1.51.0 the app sends such a night once more and it is right again. Without access to your history, a night older than 30 days stays as it is.
- If your server ran a nightly build before 1.51.0, some nights or readings you deleted in HealthLog right after they arrived, or that their app revised after you deleted them, can show up again, a night sometimes only in part. Delete them once more.
- When you pause the first import, the app says so at once, and what goes on meanwhile.
- With HealthLog 1.51.0, a phone that knows only part of a day or a meal, a new one for instance, no longer replaces what a fuller phone has sent.
- With HealthLog 1.51.0, a day you emptied in Health Connect loses its total in HealthLog too, for steps, distance and energy as already for water.
- With HealthLog 1.51.0, an entry its database refuses costs only that entry, and the app no longer sends it again for nothing. The start screen and the history say how many entries were not saved.
- With HealthLog 1.51.0, readings your server lost with a restored backup, or left out until you removed an exclusion, come over again by themselves. The server asks, and the app reads just that type once more.
- A long heart-rate series of which the server refused a part is no longer counted as stored, but as partly stored.
- With HealthLog 1.51.0, the same goes for a blood pressure, a night or a day of phone use of which the server refused a part, and for a workout stored without its track or its heart rate curve. The history says so for every sync.
- You can type the one-time code with the gaps HealthLog shows it in, and in capitals. A mistyped code is called not valid; the app used to show "error 422".
- When your server fails on the days of phone use, the first import and everything else go on. Those days are sent again with the next sync. If Health Connect could not read a type in the same sync, the start screen names both.

## 0.6.0 (25 December 2026, test on Google Play only)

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
- One entry Health Connect cannot read no longer stops everything else. The app syncs the rest, tries that type again with the next sync and says that it is still missing.
- Resting energy arrives for every day, and for the whole day. It used to arrive only for days with a new entry, up to the hour of that sync.
- When your server has trouble storing an entry, the app sends it again instead of ticking it off.
- What the app sends goes to the address you entered and to no other. It no longer follows a server that points it elsewhere.

**Running in the background**

- The first import runs in one piece and no longer drops into short steps after 45 minutes when the app is closed. New readings still go out in between. A "Pause" button in its notification stops it. After that each hourly sync brings over a few minutes' worth, until you open the app or tap "Sync now".
- When your server was away for a while, the app is back with the next hourly sync. It could take up to five hours before.
- An update of the app takes effect in the background without you opening it.
- A long history needs fewer reads from Health Connect, which allows an app only so many.
- On Samsung the app leads straight to "Never sleeping apps". It also tells you about Android's pause for apps you don't open for months, which would end the sync and take its permissions away.

**What the app tells you**

- The status names what is holding a sync up: no Wi-Fi, no network, a server that doesn't answer, a certificate the phone doesn't accept, Health Connect being busy. It offers the button that helps, and battery settings only when Android really didn't start the app.
- You get one notification when your server hasn't answered for a day or its certificate has been refused for an hour, and one when permissions you had given are gone. If your notifications were off at the time, you get it once they are on.
- When the connection was lost on the phone, for instance after restoring it, the app says so and asks you to connect again.
- The bar of the first import shows how far back the app has read. Hints go away once their reason is gone, and screen readers get headings, buttons and answers.
- The privacy policy in the app names everything it sends, and the app says that it is not a medical device.

**With a newer HealthLog server**

- HealthLog 1.51.0 (2 January 2027) takes the energy, distance, heart rate curve and the rest of each workout, further data types and screen time. Workouts you already synced are read once more by themselves. When you later allow a type that belongs to a workout, they are read again.
- Heart rate and energy often reach Health Connect after the workout itself. The app now looks at each workout again for two days.
- The GPS track of a workout goes out only when you allow it and your server says that it keeps tracks. A card shows how many workouts are waiting for theirs. A server that doesn't say so, and 1.50.2 doesn't, gets none: the tracks stay on the phone.

The file for a release is still a signed APK at the same address.
