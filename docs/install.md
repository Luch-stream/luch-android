# Installing the receiver on a TV

Download the APK from [Releases](https://github.com/Luch-stream/luch-android/releases) (or build it:
[build.md](build.md)) and install it with adb:

```sh
adb install luch-release.apk
# start it now (it starts by itself at every boot):
adb shell am start-foreground-service -n ru.toxblh.luch/.LuchService
# let it open a show by itself when a sender starts one (where the TV has no settings page for it):
adb shell appops set ru.toxblh.luch SYSTEM_ALERT_WINDOW allow
```

## Opening shows by itself

Android 10+ lets an app in the background open its screen only with "display over other apps". Luch's settings on
the TV say whether it has it ("Open shows by itself") and open Android's page for it where the TV has one, or show
the adb line above for that very build: a development build is `ru.toxblh.luch.dev` and needs its own. Without it a
cast shows only a toast "… is showing a video: open Luch"; opening Luch then opens the show, and the sender is told
`screen_not_shown`.

## The status screen

Opening **Luch** from the TV's app list shows the TV's name and address, the connected senders and the senders
seen on the network.

## Updates

The APK from Releases updates itself: it checks GitHub once a day and offers a newer release on that screen. After
the first update, which Android asks you to confirm (and to allow Luch to install apps), later ones install by
themselves while nothing is playing. Builds from F-Droid or an app store are updated by the store instead.
Details: [updates.md](updates.md).

Which Android versions get what: [android-versions.md](android-versions.md).
