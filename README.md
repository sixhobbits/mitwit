# MitWit

An open-source Android app that reads your data straight from a Withings ScanWatch 2 over
Bluetooth and shows it on your phone, without the Withings app or Withings servers.

Nothing it reads or records ever leaves the phone. Its only network access is downloading
an offline map you pick (see Runs) and, when you tap "Check for updates", asking GitHub for
the latest release. It never
deletes data on the watch, so the official Withings app keeps working alongside it if you
still use it. The only things it changes on the watch are the clock and what you set yourself
(alarms, language, units, step goal), unless
you pair a reset watch with it (see Connecting your watch), which also gives the watch new keys.

Not affiliated with or endorsed by Withings.

## What it shows

- Activity: steps, distance and active calories per day, week, month and year, steps by
  hour, workouts, goal tracking.
- Sleep: time asleep, deep/light/REM/awake stages with a hypnogram, bedtime and wake-up,
  wake-ups and sleeping heart rate, with week/month/year summaries.
- Vitals: heart rate, sleeping heart rate, HRV (RMSSD), body temperature, respiratory
  rate and SpO2.
- Every summary compares the period with the one before it and with the same period a
  year earlier.
- Each tab shows a day, week, month, year, 5 years or 10 years. Longer ranges can be
  charted by day, week, month or year (years and longer default to monthly averages); the
  choice is remembered per range. Vitals charted by week or longer shade the spread of
  daily averages rather than raw extremes, so outlier readings don't flatten the trend.

## Runs

The Runs tab records runs with the phone's own GPS (Android's GPS provider, not Google's
location service), once a second, while a notification shows it's recording. The route is
stored only in the app; nothing is shared with Withings, Strava or anyone else.

After a run it shows a map of the route coloured by pace, distance, moving and elapsed time,
average pace, km splits, pace and elevation charts, and heart rate from the watch (sync the
watch after the run). Runs can be exported as GPX files.

Maps are drawn on the phone from a Mapsforge `.map` file. On the Watch tab, search for
your country or region and download either the 100 × 100 km square around you or the
whole map (South Africa and Lesotho is 560 MB), or pick a `.map` file you already have.
Without one, the route is drawn on its own.

The square around you is cut out of the country map on the fly (`MapCrop.kt`): a map file
is an index of self-contained blocks laid out row by row, so the app downloads the header,
the index, and one byte range per row of blocks inside the square, and writes them as a
smaller map file. `MapCropTest` checks a crop against Mapsforge's own reader (run it with
`-Pmitwit.testMap=/path/to/berlin.map`).

The searchable list is `app/src/main/assets/maps.tsv`, made from the
download.mapsforge.org listings by `tools/map_index.py`. Downloads come from the Hochschule
Esslingen mirror of that server over 8 connections at once, since a single connection is
slow from South Africa. The download only sends the server the name of the map file.

GPS noise is handled when stats are computed, from the raw fixes kept in the database:
fixes worse than 20 m and impossible jumps are dropped, positions are smoothed, distance
only accrues after moving 4 m, and slower than 0.8 m/s counts as paused.

## Syncing

Opening the app syncs with the watch if the last sync is more than an hour old, Bluetooth is
on and the watch's secret is saved. The Sync button does it at any time.
Also syncs daily when closed.

## What it controls

- Clock: every sync sets the watch to the phone's time and time zone (including the next
  daylight-saving change); "Set time now" in the watch settings does only that.
- Language, distance unit, 12/24-hour clock and daily step goal: under ⚙ on the Watch tab.
  They start from the phone's settings and are only sent when you tap "Save to watch".
- Hands: "Align hands" in the same place turns them to 12 and, if they're off, lets you
  correct each one with the crown.
- Alarms: each sync reads the alarms from the watch. On the Watch tab you can add, remove,
  turn on or off, retime and set the repeat days of alarms, then "Save to watch". Saving
  replaces the watch's whole alarm list, so the app only lets you edit after it has read
  the current list. An alarm with no repeat days rings once.

It can also import your full history from a Withings data export (Withings account →
Settings → Download my data → the `data_….zip` file).

Tested with a ScanWatch 2 (HWA10) on Android 16. Other recent Withings watches that use
the same protocol may work.

## Install

Download the APK from [Releases](../../releases) on your phone and open it (allow
installing from your browser when Android asks). Updates install over the top and keep
your data.

After that, the App card at the bottom of the Watch tab shows the installed version and
has a "Check for updates" button. If a newer release exists it downloads the APK from
GitHub and Android asks you to confirm the update (the first time, Android asks you to
allow MitWit to install apps).

Releases must be tagged `vX.Y` with the APK attached as `mitwit-X.Y.apk`, and
`versionName` in `app/build.gradle.kts` must match. The app reads the newest tag from the
`releases/latest` redirect rather than the GitHub API, whose limit of 60 requests an hour
per IP is easy to exhaust on shared networks.

## Connecting your watch

Until a watch is set up, the button at the top right reads "Pair a watch" and opens the Watch
tab, which offers two ways:

- **Pair a watch**: for any watch, without the Withings app, but it needs a factory reset.
- **I already have its secret**: for a watch linked to the Withings app, without a reset.

You can also use the app without a watch, to browse an imported Withings export or record runs.

MitWit handles one watch at a time. "Replace watch" under ⚙ on the Watch tab pairs another
one: your history stays, the new watch's data is added to it, and the previous watch can no
longer be synced unless you kept a copy of its secret.

### Pairing a reset watch

Tap "Pair a watch", follow the steps to reset it, hold it next to the phone and pick it.
MitWit generates a secret, gives it to the watch and runs a first sync. It then offers to
align the hands and set your step goal, along with the phone's language and units.

The Bluetooth link isn't encrypted for a watch paired this way: someone nearby with the
right equipment could capture the secret during pairing, and your health data during every
sync.

### Using the secret of a watch linked to the Withings app

The watch only talks to a phone that knows the secret the Withings app set when you paired
it. The Withings app sends it to the watch in plain text on every sync, so you can read it
from Android's Bluetooth log:

1. Enable Developer options on the phone, then turn on "Enable Bluetooth HCI snoop log"
   (set it to "Enabled"), and turn Bluetooth off and on.
2. Open the Withings app and sync the watch.
3. Take a bug report: `adb bugreport bugreport.zip` (or Developer options → Take bug report).
4. Unzip it and run the decoder on the log
   (`FS/data/misc/bluetooth/logs/btsnoop_hci.log` in the bug report):

   ```
   python3 tools/withings_secret.py btsnoop_hci.log
   ```

   It prints `AccountKey: account_id=… klSecret='…'`.
5. In MitWit, open the Watch tab, tap "I already have its secret", paste the klSecret and tap
   "Save and sync". Turn the snoop log off again.

The secret changes if you remove and re-add the watch in the Withings app.

## Build

Needs JDK 17 and the Android SDK (platform 36).

```
./gradlew assembleRelease   # or installDebug
```

Release signing reads `signing.properties` (not in git):

```
storeFile=/path/to/keystore
storePassword=…
keyAlias=…
keyPassword=…
```

## How it works

- `WatchClient.kt`: finds the watch by the identity in its 0xFD77 advertisement (it uses a
  random Bluetooth address), connects over BLE, and authenticates with
  SHA1(challenge ‖ MAC ‖ secret).
- `Wpp.kt`: the Withings framing (`01 | cmd | len | [type | len | data]*`);
  `WppSession.kt`: requests, replies and login on top of it.
- `Pairing.kt`: pairs a reset watch (cmds 273, 308, 1281, 275).
- `Settings.kt`: set time (cmd 1281), language (282), units (274), step goal (1290), align the hands (286, 284, 287), read alarms (326), write alarms (325) and the
  overall alarm switch (2331); formats follow Gadgetbridge's Withings support.
- `Sync.kt`: sets the time, reads alarms, battery, activity/sleep, heart rate, SpO2, temperature, HRV and
  respiratory-rate time series since the last sync.
- `SyncJob.kt`: the daily sync.
- `RunService.kt`, `RunStats.kt`, `RunScreen.kt`, `RouteMap.kt`: run recording, filtering
  and stats, the Runs tab, and the offline map.
- `MapService.kt`: map search and download.
- `Db.kt`: one SQLite database; daily totals and sleep sessions are derived from the
  minute data.
- `Importer.kt`: the Withings export importer.
- `Period.kt`: ranges, their chart buckets (`buckets(grain)`) and comparisons.
- `Updater.kt`: the update check and in-app install through `PackageInstaller`.

## License

MIT
