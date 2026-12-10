# Luch — low-latency screen receiver for Android TV and projectors

[Русская версия](README.ru.md)

Luch ("ray" in Russian) turns an Android TV, a Google TV box or a projector into a screen your computer can cast
to, the way AirPlay and Chromecast work, but open and built for the lowest delay. This repository is the
**receiver** (Android). The sender for Linux is [luch-linux](https://github.com/Toxblh/luch-linux).

- **Push, like AirPlay and Cast.** The receiver is always on and announces itself on the local network
  (`_luch._tcp`); a sender finds it and starts a session.
- **Latency like Moonlight.** UDP shards with no jitter buffer, a frame goes to the hardware decoder the moment it
  is complete and is drawn the moment it is decoded; lost frames are recovered with an IDR request; the decoder is
  set up with every known low-latency key and the display is asked for its game mode. On a projector with a MediaTek
  (MStar) chip, capture to decode takes about 13 ms with HEVC.
- **Knows its hardware.** After install it measures each hardware decoder (H.264, HEVC, VP9, AV1) and tells senders
  which one decodes fastest, along with sizes, frame rates, 10-bit, HDR and audio formats. Mirroring takes H.264,
  HEVC and AV1; AV1 is chosen wherever both ends have it in hardware and its decoder is not clearly slower (an Android
  phone with a hardware AV1 encoder, a Pixel 10 for one, sends its screen in AV1).
- **Works next to a VPN.** Everything goes over the interface the TV was found on, never the default route.
- **Small.** About 6 MB of memory when idle; no Google services, no analytics, nothing beyond the local network.

## Install

Download the APK from [Releases](https://github.com/Luch-stream/luch-android/releases) (or build it, below) and install
it with adb:

```sh
adb install luch-release.apk
# start it now (it starts by itself at every boot):
adb shell am start-foreground-service -n ru.toxblh.luch/.LuchService
# let it open a show by itself when a sender starts one (where the TV has no settings page for it):
adb shell appops set ru.toxblh.luch SYSTEM_ALERT_WINDOW allow
```

Android 10+ lets an app in the background open its screen only with "display over other apps". Luch's settings on
the TV say whether it has it ("Open shows by itself") and open Android's page for it where the TV has one, or show
the adb line above for that very build: a development build is `ru.toxblh.luch.dev` and needs its own. Without it a
cast shows only a toast "… is showing a video: open Luch"; opening Luch then opens the show, and the sender is told
`screen_not_shown`.

Opening **Luch** from the TV's app list shows the TV's name and address, the connected senders and the senders
seen on the network.

The APK from Releases updates itself: it checks GitHub once a day and offers a newer release on that screen. After
the first update, which Android asks you to confirm (and to allow Luch to install apps), later ones install by
themselves while nothing is playing. Builds from F-Droid or an app store are updated by the store instead.
Details: [docs/updates.md](docs/updates.md).

## Android versions

Android 5.0 and later, one APK. Android 8.0 and later get everything; older versions work with less, and the receiver
tells the sender what (`limits` in its welcome, [PROTOCOL.md](PROTOCOL.md) section 5), so the sender can say so:

| Android | What is worse |
|---|---|
| 11+ | nothing |
| 8.0–10 | no low-latency decoder mode and no game mode on the display (Android 11); Wi-Fi low-latency mode needs 10 |
| 7.x | the same |
| 5.0–6.0 | **sound lags the picture** by the system's audio buffer (about 50–150 ms; Android 7 lets it be cut to 20 ms). The sender can leave the sound out, let it lag, or have the picture held back to match it (`sync`) |
| 5.x | no list of the display's modes; the decoder gets no low-latency keys at all |

## Use with luch-linux

Install [luch-linux](https://github.com/Toxblh/luch-linux) on the computer, then:

```sh
luchctl list                       # receivers on the network
luchctl mirror "<TV name>"          # mirror a monitor (also: window, virtual, fast)
luchctl stop "<TV name>"
```

On the TV, **OK** shows or hides the statistics (latency, bitrate, frames, decoder) and **Back** ends the session. The latency
lab (luch-linux, `docs/latency-lab.md`) measures the whole way from the computer's screen to the TV's with a phone
filming both at 240 fps; the receiver then draws its own pattern in the corner (PROTOCOL.md, section 4j).

## From an Android phone

The same APK on a phone is also a sender. It opens on three pages under a bar (a rail on a tablet), dark or light as
the system is:

- **TVs**: the TVs around, each with **Show screen** (the phone's screen, with its sound on Android 10+) and its
  photos, the way it is reached and what that can do; **Other ways…** lists every way to it and what each is for.
  What this phone shows now, with Stop.
- **Gallery**: the phone's own photos and videos by day and by album. A tap shows the original file on the chosen TV
  (a 4K video plays as 4K, a photo at the TV's resolution); a swipe in the full screen view turns the TV, and the TV's
  remote turns the phone's view. A video has play, pause, ±10 s, seek, speed, sound track and subtitles on the phone;
  photos have a slideshow and zoom (two fingers on the phone, OK and the arrows on the remote; the TV draws the part
  seen sharp from the original, and a HEIC goes as it is to a TV that reads it). A long press picks several to show together. The github and F-Droid builds read the
  library with Android's photo and video permission (on Android 14 the person may allow only some); the Play build,
  and anyone who would rather not give it, chooses files in the system's photo picker instead.
- **Settings**, with the phone as a receiver itself. **Quit Luch** at their end, and on the receiver's notification,
  stops everything (what is shown, the receiver and its notification) until Luch is opened again, or until the next
  start of the phone where *Receive in the background* is on.
- **Show on TV** in any app's share sheet sends photos, a video or a sound, a PDF or a link to the TV in its own
  quality (the TV fetches the file from the phone over the local network); the notification turns photos and pages
  and pauses a video.

A TV that was never paired shows a code to type on the phone, once.

## Crash reports

When the receiver crashes or a session fails on an error (no decoder, no sound), it keeps a short report on the TV:
what failed, the stack trace, the Android version, the TV model and the session's settings. No logs, no addresses,
no names. It gives the reports only to a sender that asks for them, which shows them to you and lets you file them as
an issue; nothing is sent anywhere by the receiver itself. Details: [PROTOCOL.md](PROTOCOL.md), section 6.

## Build

JDK 17 and the Android SDK (platform 34):

```sh
cd android
./gradlew assembleFdroidRelease                    # unsigned, as F-Droid builds it (no self-update)
./gradlew assembleGithubRelease -PluchDebugSign    # signed with the debug key, for adb install
./gradlew assembleGithubDevRelease -PluchDev       # the same, as ru.toxblh.luch.dev beside a release (timing)
```

There are three builds: `github` (the APK on the Releases page, which updates itself), `fdroid` and `play` (the store
updates them; no self-update code or permission in them).

`-PluchReportDsn=https://<key>@<host>/<project>` (a GlitchTip project's DSN) adds "Send to the developers" to
"Report a problem": the person says or types what went wrong and sends it with one press, no account; the log, the
device and the versions go with it. Where the device has no speech to text, a press records up to a minute of voice,
sent inside the report to the developers only (never in the shared file) and deleted from the device once sent.
Without the DSN (the default, and F-Droid's build) there is no such button, no recording, and Luch sends nothing
anywhere.

A build with the DSN also sends its crashes and failures by itself (the player refusing a link, a show that breaks off,
audio that stops, a crash, sent on the next start): what failed, the stack, the TV's model and chip, Android's and Luch's
versions. No log, no addresses, links or names; one GlitchTip issue per failure, a repeat at most once an hour, at most
30 a day. "Send crash reports by themselves" on the status screen turns it off.

The decoder benchmark clips in `android/app/src/main/assets/bench` are made by `tools/gen_bench.sh` (ffmpeg's test
pattern); `tools/testsend.py <tv ip>` sends a test pattern to a receiver without luch-linux.

## Protocol

[PROTOCOL.md](PROTOCOL.md): discovery, the JSON control channel, the UDP media format, hardware capabilities and the
benchmark.

## License

[GPL-3.0-or-later](LICENSE). The approach to low-latency decoding follows
[moonlight-android](https://github.com/moonlight-stream/moonlight-android) (GPL-3.0).
