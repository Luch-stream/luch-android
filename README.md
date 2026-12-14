<p align="center">
  <img src="https://raw.githubusercontent.com/Luch-stream/luch-linux/main/assets/luch.png" width="128" height="128" alt="Luch">
</p>

<h1 align="center">Luch for Android</h1>

<p align="center">
  <b>Project anything, anywhere.</b><br>
  Turns an Android TV, a Google TV box or a projector into a screen you can cast to, and your phone into a sender.
</p>

<p align="center"><b>English</b> · <a href="README.ru.md">Русский</a> · <a href="README.uk.md">Українська</a></p>

<p align="center">
  <a href="https://github.com/Luch-stream/luch-android/releases/latest"><img src="https://img.shields.io/github/v/release/Luch-stream/luch-android?style=flat-square&label=release" alt="Latest release"></a>
  <a href="https://github.com/Luch-stream/luch-android/releases"><img src="https://img.shields.io/github/downloads/Luch-stream/luch-android/total?style=flat-square&label=downloads" alt="Downloads"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square" alt="License: GPL-3.0"></a>
  <a href="https://github.com/Luch-stream/luch-android/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/Luch-stream/luch-android/build.yml?branch=main&style=flat-square&label=CI" alt="CI"></a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-FF9F43?style=flat-square&logo=android&logoColor=white" alt="Android (this repository)">
  <a href="https://github.com/Luch-stream/luch-win"><img src="https://img.shields.io/badge/Windows-555?style=flat-square&logo=data:image/svg%2Bxml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHZpZXdCb3g9IjAgMCAyNCAyNCI%2BPHBhdGggZmlsbD0iI2ZmZiIgZD0iTTEgMWgxMC41djEwLjVIMXpNMTIuNSAxSDIzdjEwLjVIMTIuNXpNMSAxMi41aDEwLjVWMjNIMXpNMTIuNSAxMi41SDIzVjIzSDEyLjV6Ii8%2BPC9zdmc%2B&logoColor=white" alt="Windows"></a>
  <a href="https://github.com/Luch-stream/luch-mac"><img src="https://img.shields.io/badge/macOS-555?style=flat-square&logo=apple&logoColor=white" alt="macOS"></a>
  <a href="https://github.com/Luch-stream/luch-linux"><img src="https://img.shields.io/badge/Linux-555?style=flat-square&logo=linux&logoColor=white" alt="Linux"></a>
  <a href="https://github.com/Luch-stream/luch-deck"><img src="https://img.shields.io/badge/Steam%20Deck-555?style=flat-square&logo=steamdeck&logoColor=white" alt="Steam Deck"></a>
  <a href="https://github.com/Luch-stream/luch-obs"><img src="https://img.shields.io/badge/OBS-555?style=flat-square&logo=obsstudio&logoColor=white" alt="OBS"></a>
  <a href="https://github.com/Luch-stream/luch-linux/tree/main/browser-extension"><img src="https://img.shields.io/badge/Browser%20extension-555?style=flat-square&logo=googlechrome&logoColor=white" alt="Browser extension"></a>
  <a href="https://luch-stream.github.io/"><img src="https://img.shields.io/badge/Docs-555?style=flat-square&logo=readthedocs&logoColor=white" alt="Docs"></a>
</p>

## Download

<p align="center">
  <a href="https://github.com/Luch-stream/luch-android/releases/latest/download/luch-release.apk"><img src="https://img.shields.io/badge/Download-APK-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Download the APK"></a>
  <a href="https://github.com/Luch-stream/luch-android/releases/latest"><img src="https://img.shields.io/github/v/release/Luch-stream/luch-android?style=for-the-badge&label=Latest%20release&color=555" alt="Latest release"></a>
</p>

<p align="center">
  <a href="https://chromewebstore.google.com/detail/luch-%E2%80%94-send-videos-to-a-t/ekjbcgaelnobmdedabnbedpflgphhdfk"><img src="https://img.shields.io/badge/Add%20to-Chrome-4285F4?style=for-the-badge&logo=googlechrome&logoColor=white" alt="Add to Chrome"></a>
  <a href="https://addons.mozilla.org/firefox/addon/luch-send-videos-to-a-tv/"><img src="https://img.shields.io/badge/Add%20to-Firefox-FF7139?style=for-the-badge&logo=firefoxbrowser&logoColor=white" alt="Add to Firefox"></a>
</p>

On a TV, one command from a computer with adb:

```sh
curl -LO https://github.com/Luch-stream/luch-android/releases/latest/download/luch-release.apk \
  && adb install luch-release.apk \
  && adb shell am start-foreground-service -n ru.toxblh.luch/.LuchService \
  && adb shell appops set ru.toxblh.luch SYSTEM_ALERT_WINDOW allow
```

On a phone, open the APK and install it. The same app is the sender there.

Luch starts by itself at every boot. The APK checks for a new release once a day; after you confirm the first update,
the next ones install by themselves while nothing is playing. More: [install](docs/install.md), [updates](docs/updates.md).

## What it can do

**📤 Send from**
- 📱 Your Android phone: its screen with sound (Android 10 and later), photos and videos from its gallery, or **Show on TV** in any app's share sheet.
- 💻 A computer with [Linux](https://github.com/Luch-stream/luch-linux), [macOS](https://github.com/Luch-stream/luch-mac), [Windows](https://github.com/Luch-stream/luch-win) or a [Steam Deck](https://github.com/Luch-stream/luch-deck).
- 🌐 Chrome or Firefox: the video on a page.

**📺 Show on**
- 📽️ Android TV, Google TV and projectors, Android 5.0 and later, one APK. [What older versions miss](docs/android-versions.md).
- 🔁 From the phone, TVs without Luch too: Google Cast, DLNA and AirPlay.
- 🤳 Another phone: it can be a receiver as well.

**⚡ Fast**
- ⏱️ About 13 ms from capture to decode on a MediaTek projector with HEVC.
- 🎯 No jitter buffer. Each frame is drawn the moment it is decoded, with the TV in game mode where it has one.
- 🧪 Tests its own decoders after install and tells the sender which one is fastest. AV1 when both ends have it in hardware.
- 🛡️ Works while your computer is on a VPN.

**🗂️ Any file**
- 🎬 A 4K video plays as 4K, the original file. Subtitles, sound tracks, speed.
- 🖼️ Photos at the TV's resolution, HEIC included. Slideshow, and zoom that stays sharp.
- 📄 PDFs, music and links.

**🎮 Control**
- 🕹️ The TV remote: **OK** shows the stats, **Back** ends the show, the arrows turn photos.
- 👆 Let the TV control the phone it shows: touch, scroll and type from the TV.
- 🔔 Pause and turn pages from the phone's notification.

**🔒 Private**
- 🔑 A new phone or computer types a code shown on the TV, once.
- 🏠 Your screen and files go over your local network only. No Google services, no analytics. About 6 MB of memory when idle.
- 🩹 Crash reports carry no log, addresses or names, and one switch turns them off. [Details](docs/crash-reports.md).

## Screenshots

<p align="center">
  <img src="https://altlinux.space/Luch/luch-site/raw/branch/main/static/img/luch-projector-poster.webp" width="720" alt="A laptop and a projector show the same video, with Luch's stats in the corner">
</p>

## Documentation

- 🌐 [luch-stream.github.io](https://luch-stream.github.io/): install, use and integrate Luch
- 📦 [Install on a TV](docs/install.md) and [updates](docs/updates.md)
- 🧭 [Using Luch](docs/usage.md): with luch-linux, and from an Android phone
- 🤖 [Android versions](docs/android-versions.md) and [Android 5.0 to 7.x](docs/older-android.md)
- ⚙️ [How it works](docs/how-it-works.md)
- 🔊 [Sound](docs/audio.md)
- 🩹 [Crash reports](docs/crash-reports.md)
- 🛠️ [Build](docs/build.md)
- 📡 [Protocol](PROTOCOL.md): discovery, the JSON control channel, the UDP media format, hardware capabilities and the benchmark; its [schemas](protocol/README.md)
- 🏪 [Google Play and the accessibility service](docs/play-accessibility.md)
- 🇷🇺 [Русская версия](README.ru.md)
- 🇺🇦 [Українська версія](README.uk.md)

## Contributing & thanks

Bugs and ideas: [issues](https://github.com/Luch-stream/luch-android/issues). Thanks to everyone who helped:

<a href="https://github.com/Luch-stream/luch-android/graphs/contributors"><img src="https://contrib.rocks/image?repo=Luch-stream/luch-android" alt="Contributors"></a>

## Community

- Chat: [Discord](https://discord.gg/RSQ4tMJY9W) · [Telegram chat](https://t.me/luch_linux) · news in the [Telegram channel](https://t.me/luch_stream)
- Questions and ideas: [GitHub Discussions](https://github.com/orgs/Luch-stream/discussions)
- Like Luch? [Support it](https://toxblh.com/support/)

## License

[GPL-3.0-or-later](LICENSE). The approach to low-latency decoding follows
[moonlight-android](https://github.com/moonlight-stream/moonlight-android) (GPL-3.0).
