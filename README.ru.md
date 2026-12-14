<p align="center">
  <img src="https://raw.githubusercontent.com/Luch-stream/luch-linux/main/assets/luch.png" width="128" height="128" alt="Луч">
</p>

<h1 align="center">Луч для Android</h1>

<p align="center">
  <b>Что угодно на любой экран.</b><br>
  Android TV, приставка с Google TV или проектор становятся экраном, на который можно показывать, а телефон становится отправителем.
</p>

<p align="center"><a href="README.md">English</a> · <b>Русский</b> · <a href="README.uk.md">Українська</a></p>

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

## Скачать

<p align="center">
  <a href="https://github.com/Luch-stream/luch-android/releases/latest/download/luch-release.apk"><img src="https://img.shields.io/badge/%D0%A1%D0%BA%D0%B0%D1%87%D0%B0%D1%82%D1%8C-APK-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Скачать APK"></a>
  <a href="https://github.com/Luch-stream/luch-android/releases/latest"><img src="https://img.shields.io/github/v/release/Luch-stream/luch-android?style=for-the-badge&label=%D0%9F%D0%BE%D1%81%D0%BB%D0%B5%D0%B4%D0%BD%D0%B8%D0%B9%20%D1%80%D0%B5%D0%BB%D0%B8%D0%B7&color=555" alt="Последний релиз"></a>
</p>

<p align="center">
  <a href="https://chromewebstore.google.com/detail/luch-%E2%80%94-send-videos-to-a-t/ekjbcgaelnobmdedabnbedpflgphhdfk"><img src="https://img.shields.io/badge/%D0%94%D0%BE%D0%B1%D0%B0%D0%B2%D0%B8%D1%82%D1%8C%20%D0%B2-Chrome-4285F4?style=for-the-badge&logo=googlechrome&logoColor=white" alt="Добавить в Chrome"></a>
  <a href="https://addons.mozilla.org/firefox/addon/luch-send-videos-to-a-tv/"><img src="https://img.shields.io/badge/%D0%94%D0%BE%D0%B1%D0%B0%D0%B2%D0%B8%D1%82%D1%8C%20%D0%B2-Firefox-FF7139?style=for-the-badge&logo=firefoxbrowser&logoColor=white" alt="Добавить в Firefox"></a>
</p>

На ТВ всё ставится одной командой с компьютера, где есть adb:

```sh
curl -LO https://github.com/Luch-stream/luch-android/releases/latest/download/luch-release.apk \
  && adb install luch-release.apk \
  && adb shell am start-foreground-service -n ru.toxblh.luch/.LuchService \
  && adb shell appops set ru.toxblh.luch SYSTEM_ALERT_WINDOW allow
```

На телефоне просто откройте APK и установите. Там это же приложение умеет и отправлять.

Луч сам запускается при каждом включении. Раз в день Луч проверяет, нет ли новой версии. Первое обновление нужно
подтвердить, следующие ставятся сами, когда ничего не играет. Подробнее: [установка](docs/install.md),
[обновления](docs/updates.md).

## Что умеет

**📤 Откуда показывать**
- 📱 С телефона на Android: экран со звуком (Android 10 и новее), фото и видео из галереи или **«Показать на ТВ»** в меню «Поделиться» любого приложения.
- 💻 С компьютера на [Linux](https://github.com/Luch-stream/luch-linux), [macOS](https://github.com/Luch-stream/luch-mac), [Windows](https://github.com/Luch-stream/luch-win) или со [Steam Deck](https://github.com/Luch-stream/luch-deck).
- 🌐 Из Chrome или Firefox: видео со страницы.

**📺 Где показывать**
- 📽️ Android TV, Google TV и проекторы: Android 5.0 и новее, один APK на всё. [Чего нет на старых версиях](docs/android-versions.md).
- 🔁 С телефона и на ТВ без Луча: Google Cast, DLNA и AirPlay.
- 🤳 На другом телефоне: он тоже может принимать.

**⚡ Быстро**
- ⏱️ Около 13 мс от захвата до декодирования на проекторе на MediaTek, с HEVC.
- 🎯 Без джиттер-буфера. Кадр выводится сразу, как только декодирован, а ТВ включает игровой режим, если он есть.
- 🧪 После установки сам проверяет свои декодеры и сообщает отправителю, какой самый быстрый. AV1, если он аппаратный на обеих сторонах.
- 🛡️ Работает, даже когда на компьютере включён VPN.

**🗂️ Любые файлы**
- 🎬 Видео в 4K так и играет в 4K, из исходного файла. Субтитры, звуковые дорожки, скорость.
- 🖼️ Фото в разрешении ТВ, HEIC тоже. Слайд-шоу и увеличение без потери чёткости.
- 📄 PDF, музыка и ссылки.

**🎮 Управление**
- 🕹️ Пульт ТВ: **OK** показывает статистику, **«Назад»** завершает показ, стрелки листают фото.
- 👆 С ТВ можно управлять телефоном, экран которого на нём показан: касания, прокрутка и ввод текста.
- 🔔 Пауза и перелистывание из уведомления на телефоне.

**🔒 Приватно**
- 🔑 На новом телефоне или компьютере нужно один раз ввести код с экрана ТВ.
- 🏠 Экран и файлы идут только по вашей локальной сети. Без сервисов Google и без аналитики. В простое занимает около 6 МБ памяти.
- 🩹 В отчётах о сбоях нет журнала, адресов и имён, и они выключаются одним переключателем. [Подробнее](docs/crash-reports.md).

## Скриншоты

<p align="center">
  <img src="https://altlinux.space/Luch/luch-site/raw/branch/main/static/img/luch-projector-poster.webp" width="720" alt="Ноутбук и проектор показывают одно и то же видео, в углу статистика Луча">
</p>

## Документация

Документация пока на английском.

- 🌐 [luch-stream.github.io](https://luch-stream.github.io/): как установить Луч, как им пользоваться и как встроить его в своё приложение
- 📦 [Установка на ТВ](docs/install.md) и [обновления](docs/updates.md)
- 🧭 [Как пользоваться](docs/usage.md): вместе с luch-linux и с телефона на Android
- 🤖 [Версии Android](docs/android-versions.md) и [Android с 5.0 по 7.x](docs/older-android.md)
- ⚙️ [Как это устроено](docs/how-it-works.md)
- 🔊 [Звук](docs/audio.md)
- 🩹 [Отчёты о сбоях](docs/crash-reports.md)
- 🛠️ [Сборка](docs/build.md)
- 📡 [Протокол](PROTOCOL.md): поиск в сети, управляющий канал на JSON, формат медиа по UDP, возможности железа и замер декодеров и [схемы](protocol/README.md) к нему
- 🏪 [Google Play и служба специальных возможностей](docs/play-accessibility.md)
- 🇬🇧 [English version](README.md)
- 🇺🇦 [Українська версія](README.uk.md)

## Участие и благодарности

Ошибки и идеи: [issues](https://github.com/Luch-stream/luch-android/issues). Спасибо всем, кто помогал:

<a href="https://github.com/Luch-stream/luch-android/graphs/contributors"><img src="https://contrib.rocks/image?repo=Luch-stream/luch-android" alt="Участники"></a>

## Сообщество

- Чат: [Discord](https://discord.gg/RSQ4tMJY9W) · [чат в Telegram](https://t.me/luch_linux) · новости в [канале Telegram](https://t.me/luch_stream)
- Вопросы и идеи: [GitHub Discussions](https://github.com/orgs/Luch-stream/discussions)
- Нравится Луч? [Поддержите его](https://toxblh.com/support/)

## Лицензия

[GPL-3.0-or-later](LICENSE). Подход к декодированию с низкой задержкой взят из
[moonlight-android](https://github.com/moonlight-stream/moonlight-android) (GPL-3.0).
