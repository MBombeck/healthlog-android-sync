# Privacy policy: HealthLog Sync for Android

Applies to the app HealthLog Sync (`dev.healthlog.sync`), from GitHub and from Google Play. In short, the same is in the app under "Privacy policy" and behind the link on Health Connect's permission screen.

HealthLog Sync reads health data from Health Connect on your phone and sends it to the HealthLog server you connected, so you can see it there. That server is yours, or belongs to whoever runs it for you; they are responsible for the data on it. The maintainer of the app runs no server that takes health data and receives nothing from the app.

## What the app reads and sends

You choose twice: first in the app, by group, then in Health Connect, by type. The app offers only what your server takes. In a new connection the cycle group is off until you switch it on. What you leave out is not read. A connection made with an earlier version of the app, which did not ask by group, goes on with what you had allowed in Health Connect, the cycle included, until you switch a group off.

- **Activity and workouts:** Steps, Distance, Flights climbed, Active energy, Elevation gained with a workout, VO₂ max, Wheelchair pushes, and Workouts with the sport, their time and their energy, distance, steps, elevation gained, heart rate and pauses.
- **Body and vitals:** Weight, Body fat, Blood pressure, Heart rate, Resting heart rate, Heart rate variability, Blood glucose, Blood oxygen, Respiratory rate, Body temperature, Skin temperature, Height, Lean body mass, Body water, Bone mass and Resting energy (Health Connect calls it basal metabolic rate). A workout also brings its heart-rate curve, unless this group is off.
- **Sleep and mindfulness:** Sleep with its stages, and Mindfulness.
- **Food and water:** Hydration, and Nutrition: the name of a meal, the kind of meal, and its energy and nutrients.
- **Cycle and sexual activity:** Menstruation with how heavy it is, Menstrual periods, Spotting, Basal body temperature, Ovulation tests with their result, Cervical mucus, and Sexual activity with whether protection was used.

Each entry goes with its value, its time and time zone, when it was last changed and how it was recorded (by hand or by a device), the app that wrote it, the kind of device that measured it, and that device's maker and model when Health Connect knows them. Sleep, workouts and mindfulness sessions keep the title and note they have in Health Connect. When an entry is deleted in Health Connect, its ID goes to the server, so it can be deleted there too. Some types go out as totals per day or averages per hour instead of single entries. A total goes with the one the phone last sent for the same day, and a meal with the mark the server gave it.

**Workout routes.** The GPS track of a workout (time, latitude, longitude and altitude of each point) goes out only when you allow it in Health Connect, for one workout or for all, and only to a server that says it keeps routes (HealthLog 1.51 or newer, with route storage switched on). The app itself never uses the phone's location.

**In the background.** The app reads and sends about once an hour, also when it is closed or not in use. Health Connect asks you for this separately.

**History.** The first sync sends your whole history. Without that permission in Health Connect it is the last 30 days.

**Your phone.** When you connect, the server gets the maker and model of the phone, the version of the app and a random ID the app made up for this installation, so you can tell your devices apart in HealthLog. With every request it also sees the version of the app and, as with any connection, the IP address the phone calls from.

**Screen time, GitHub build only.** When you allow usage access in Android's settings and your server takes it, the app sends per day the minutes in front, the minutes after 21:00, the number of unlocks and the minutes per app category. The name and package name of each app and the minutes per app go along only with "Include app names" switched on. The build for Google Play has no screen time and does not ask for usage access.

## What it is for, and who gets it

The data is there so that you see your readings in your own HealthLog. It goes to your server and to nobody else. It is not sold, not used for advertising, and not shared with anyone by the app. There are no analytics, no ads, no crash reports and no Google Play services in the app. When you install it from Google Play, Google counts installations and may show the maintainer crash reports from phones that share them with developers; that is Google's doing, holds no data from the app's screens or from Health Connect, and you can switch it off in Android's settings.

## How it is protected

Data travels over HTTPS. The app's token can only send Health Connect data and read what the server takes; it is stored encrypted with a key in the Android Keystore. App data is left out of Android's backups. The app never writes to Health Connect.

## How long it is kept, and how to delete it

On the phone the app keeps the connection, how far it has read, counts, which apps write to Health Connect, the IDs of recent workouts and of those whose route is still to come with their start, and the last total it sent for each day (steps or water, for instance) with a mark for each meal, so that only the phone that sent a value can lower it later. It keeps all that until you disconnect or uninstall the app. The content of a meal stays only until the server has confirmed it, and single readings are not kept at all. The random ID stays until you uninstall the app. GPS tracks you shared are held in memory only, until the server has them.

On your server the data stays until you delete it there: single entries, or your whole account, in HealthLog. Disconnecting the phone deletes nothing on the server. You can take permissions back in Health Connect at any time, switch groups off in the app, and revoke the connection in HealthLog under Settings.

## Not a medical device

HealthLog Sync is not a medical device and does not diagnose, treat, cure, or prevent any medical condition. Please ask a healthcare professional for medical advice, diagnosis or treatment.

## Children

The app is not directed at children under 16.

## Contact and changes

Questions about privacy: [privacy@healthlog.dev](mailto:privacy@healthlog.dev). Questions about the data on a particular server go to whoever runs it. This file is part of the app's repository; its history shows every change.
