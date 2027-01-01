# OffRoad Command for Android

The Android version, for the 12.3" head unit (1920 x 720, Android API 33).
It has the offline map, GPS, waypoints, trip recording and music controls. It
does not need the internet. The Raspberry Pi app in the rest of this repository is unchanged.

## Install

1. Copy the APK to a USB stick and open it with the unit's file manager.
2. Open OffRoad Command and allow location.
3. Tap **LOAD MAP FILE** and choose a raster `.mbtiles` file, such as the Pi's
   `maps/active.mbtiles`. The app keeps its own copy.
4. To bring waypoints over, tap **SETUP**, then **IMPORT WAYPOINTS**, and choose
   the Pi's `data/waypoints.json`.

Uninstalling the app deletes its map, waypoints and trips. Use **EXPORT
WAYPOINTS** first. Trips cannot be exported yet.

## Trips

Recording starts by itself above 3 mph and the trip is saved after 5 minutes
stopped, as on the Pi. It carries on while another app is on the screen, and
Android shows a notification for it. Closing the app from the recent apps list
stops it. Trips shorter than 100 meters are dropped.

## Media

Shows and controls whichever music app is playing. Song details need
notification access: tap **MEDIA**, then **ALLOW SONG INFO**. Android 13 may
block that for an app installed from a file. The page says how to unblock it.

**CONNECT PHONE** opens the unit's own Bluetooth app, which you pick the first
time. Android does not let other apps connect a phone for music.

## Build

Needs JDK 17, Gradle 8.9 and the Android SDK (API 34):

    gradle -p android assembleDebug

Android only installs an update signed with the same key as the installed app,
so a build from another computer will not install over this one.

## Layout

- `assets/web/`: the whole interface, one page (Leaflet, no other libraries)
- `MainActivity`: shows the page and serves its files and map tiles
- `GpsSource`: reads the unit's GPS
- `MapFile`: the offline map
- `WaypointStore`: waypoints, in the same JSON format as the Pi app
- `TripRecorder`: when a trip starts and ends, and the saved trips
- `TripService`: feeds GPS to the recorder, also in the background
- `MediaSource`: the music app that is playing, its buttons and the volume
- `MediaListener`: empty, but Android needs it to give song details
