# Permissions of the Google Play build

What the bundle for Google Play asks for, and why. The texts are for the health apps declaration in the Play Console: HealthLog Sync brings the user's own readings into the personal health record they run themselves (HealthLog), and each type has a visible use there.

`PlayBuildTest` compares this list with the merged manifest. A permission that is in one and not in the other fails the build.

| Permission | Why |
| --- | --- |
| `android.permission.INTERNET` | Sends the readings to the server the user connected. |
| `android.permission.ACCESS_NETWORK_STATE` | Waits for a network, or for Wi-Fi when the user chose that, before a sync starts. Comes with WorkManager. |
| `android.permission.WAKE_LOCK` | Keeps the phone awake while a sync runs. Comes with WorkManager. |
| `android.permission.RECEIVE_BOOT_COMPLETED` | Schedules the hourly sync again after a restart. Comes with WorkManager. |
| `android.permission.FOREGROUND_SERVICE` | Lets the first import, which begins when the user has connected and chosen the data, go on when the app is closed. The user can pause it in its notification. |
| `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | The type of that service: it uploads the earlier readings to the user's server. |
| `android.permission.POST_NOTIFICATIONS` | One notification for a problem only the user can solve, and the progress of the first import. |
| `android.permission.health.READ_STEPS` | Shown in HealthLog as daily activity with trends. |
| `android.permission.health.READ_DISTANCE` | Distance per day with trends, and the distance of each workout. |
| `android.permission.health.READ_FLOORS_CLIMBED` | Floors per day as part of the daily activity. |
| `android.permission.health.READ_WHEELCHAIR_PUSHES` | Daily pushes, so wheelchair users see their activity the way others see steps. |
| `android.permission.health.READ_ACTIVE_CALORIES_BURNED` | Active energy per day and per workout, compared with the energy eaten. |
| `android.permission.health.READ_BASAL_METABOLIC_RATE` | Resting energy per day, compared with the energy eaten. |
| `android.permission.health.READ_EXERCISE` | Workouts with sport, duration and pauses in the user's training history. |
| `android.permission.health.READ_EXERCISE_ROUTES` | The map of a workout. Only with the user's consent in Health Connect's own dialog, and only when the server keeps routes. |
| `android.permission.health.READ_ELEVATION_GAINED` | The climb of a workout, shown in its details. |
| `android.permission.health.READ_VO2_MAX` | Cardio fitness over time as a trend chart. |
| `android.permission.health.READ_HEART_RATE` | Pulse through the day, and the heart-rate curve of each workout. |
| `android.permission.health.READ_RESTING_HEART_RATE` | Recovery trend, compared with the user's own baseline. |
| `android.permission.health.READ_HEART_RATE_VARIABILITY` | Recovery trend, compared with the user's own baseline. |
| `android.permission.health.READ_BLOOD_PRESSURE` | Blood pressure diary with averages against the user's own target range, and part of the report for a doctor. |
| `android.permission.health.READ_BLOOD_GLUCOSE` | Glucose diary with meal context, charted and part of that report. |
| `android.permission.health.READ_OXYGEN_SATURATION` | Values of the night, shown next to the user's sleep. |
| `android.permission.health.READ_RESPIRATORY_RATE` | Values of the night, shown next to the user's sleep. |
| `android.permission.health.READ_BODY_TEMPERATURE` | Temperature log, for example during an illness the user records. |
| `android.permission.health.READ_SKIN_TEMPERATURE` | Nightly deviation from the wearable's baseline, shown with sleep and recovery. |
| `android.permission.health.READ_WEIGHT` | Weight over time, measured against the user's own goal. |
| `android.permission.health.READ_BODY_FAT` | Body composition over time. |
| `android.permission.health.READ_LEAN_BODY_MASS` | Body composition over time. |
| `android.permission.health.READ_BODY_WATER_MASS` | Body composition over time. |
| `android.permission.health.READ_BONE_MASS` | Body composition over time. |
| `android.permission.health.READ_HEIGHT` | Fills an empty height in the user's profile, which the BMI needs. |
| `android.permission.health.READ_SLEEP` | Sleep duration and stages per night, with trends. |
| `android.permission.health.READ_MINDFULNESS` | Minutes of mindfulness per day. |
| `android.permission.health.READ_HYDRATION` | Water per day against the user's own target. Asked for only with the nutrients module on. |
| `android.permission.health.READ_NUTRITION` | Meals and nutrients per day against the user's targets. Asked for only with the nutrients module on. |
| `android.permission.health.READ_MENSTRUATION` | The user's cycle diary. Asked for only with cycle tracking on in HealthLog and the group switched on in the app. |
| `android.permission.health.READ_INTERMENSTRUAL_BLEEDING` | An entry in the cycle diary. Asked for only like menstruation. |
| `android.permission.health.READ_BASAL_BODY_TEMPERATURE` | A fertility sign on its day of the cycle diary. Asked for only like menstruation. |
| `android.permission.health.READ_OVULATION_TEST` | A fertility sign on its day of the cycle diary. Asked for only like menstruation. |
| `android.permission.health.READ_CERVICAL_MUCUS` | A fertility sign on its day of the cycle diary. Asked for only like menstruation. |
| `android.permission.health.READ_SEXUAL_ACTIVITY` | An optional entry in the cycle diary. Asked for only like menstruation. |
| `android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND` | New readings reach the user's record about once an hour without opening the app. This is the app's purpose. |
| `android.permission.health.READ_HEALTH_DATA_HISTORY` | On the first connection the user's earlier readings move over once, so trends do not start at zero. |

The GitHub build has two more: `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` for the direct system dialog, and `PACKAGE_USAGE_STATS` for screen time, together with the queries that show it the installed apps.
