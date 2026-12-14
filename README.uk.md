<p align="center">
  <img src="https://raw.githubusercontent.com/Luch-stream/luch-linux/main/assets/luch.png" width="128" height="128" alt="Luch">
</p>

<h1 align="center">Luch для Android</h1>

<p align="center">
  <b>Будь-що на будь-який екран.</b><br>
  Android TV, приставка з Google TV або проєктор стають екраном, на який можна показувати, а телефон стає відправником.
</p>

<p align="center"><a href="README.md">English</a> · <a href="README.ru.md">Русский</a> · <b>Українська</b></p>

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

## Завантажити

<p align="center">
  <a href="https://github.com/Luch-stream/luch-android/releases/latest/download/luch-release.apk"><img src="https://img.shields.io/badge/%D0%97%D0%B0%D0%B2%D0%B0%D0%BD%D1%82%D0%B0%D0%B6%D0%B8%D1%82%D0%B8-APK-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Завантажити APK"></a>
  <a href="https://github.com/Luch-stream/luch-android/releases/latest"><img src="https://img.shields.io/github/v/release/Luch-stream/luch-android?style=for-the-badge&label=%D0%9E%D1%81%D1%82%D0%B0%D0%BD%D0%BD%D1%96%D0%B9%20%D1%80%D0%B5%D0%BB%D1%96%D0%B7&color=555" alt="Останній реліз"></a>
</p>

<p align="center">
  <a href="https://chromewebstore.google.com/detail/luch-%E2%80%94-send-videos-to-a-t/ekjbcgaelnobmdedabnbedpflgphhdfk"><img src="https://img.shields.io/badge/%D0%94%D0%BE%D0%B4%D0%B0%D1%82%D0%B8%20%D0%B2-Chrome-4285F4?style=for-the-badge&logo=googlechrome&logoColor=white" alt="Додати в Chrome"></a>
  <a href="https://addons.mozilla.org/firefox/addon/luch-send-videos-to-a-tv/"><img src="https://img.shields.io/badge/%D0%94%D0%BE%D0%B4%D0%B0%D1%82%D0%B8%20%D0%B2-Firefox-FF7139?style=for-the-badge&logo=firefoxbrowser&logoColor=white" alt="Додати в Firefox"></a>
</p>

На телевізорі все встановлюється однією командою з комп’ютера, де є adb:

```sh
curl -LO https://github.com/Luch-stream/luch-android/releases/latest/download/luch-release.apk \
  && adb install luch-release.apk \
  && adb shell am start-foreground-service -n ru.toxblh.luch/.LuchService \
  && adb shell appops set ru.toxblh.luch SYSTEM_ALERT_WINDOW allow
```

На телефоні просто відкрийте APK і встановіть. Там цей самий застосунок уміє й надсилати.

Luch сам запускається після кожного ввімкнення. APK раз на день перевіряє, чи є нова версія. Перше оновлення треба
підтвердити, наступні встановлюються самі, коли нічого не відтворюється. Докладніше: [встановлення](docs/install.md),
[оновлення](docs/updates.md).

## Що вміє

**📤 Звідки показувати**
- 📱 З телефона на Android: екран зі звуком (Android 10 і новіші), фото та відео з галереї або **«Показати на телевізорі»** в меню «Поділитися» будь-якого застосунку.
- 💻 З комп’ютера на [Linux](https://github.com/Luch-stream/luch-linux), [macOS](https://github.com/Luch-stream/luch-mac), [Windows](https://github.com/Luch-stream/luch-win) або зі [Steam Deck](https://github.com/Luch-stream/luch-deck).
- 🌐 З Chrome або Firefox: відео зі сторінки.

**📺 Де показувати**
- 📽️ Android TV, Google TV і проєктори: Android 5.0 і новіші, один APK на всіх. [Чого немає на старих версіях](docs/android-versions.md).
- 🔁 З телефона також на телевізорах без Luch: Google Cast, DLNA та AirPlay.
- 🤳 На іншому телефоні: він теж може бути приймачем.

**⚡ Швидко**
- ⏱️ Близько 13 мс від захоплення до декодування на проєкторі з MediaTek, із HEVC.
- 🎯 Без буфера джитера. Кадр виводиться, щойно його декодовано, а телевізор вмикає ігровий режим, якщо він є.
- 🧪 Після встановлення сам перевіряє свої декодери й повідомляє відправнику, який найшвидший. AV1, якщо він апаратний з обох боків.
- 🛡️ Працює, навіть коли на комп’ютері ввімкнено VPN.

**🗂️ Будь-які файли**
- 🎬 Відео 4K так і відтворюється в 4K, з оригінального файлу. Субтитри, звукові доріжки, швидкість.
- 🖼️ Фото в роздільності телевізора, HEIC також. Слайд-шоу та збільшення без втрати чіткості.
- 📄 PDF, музика й посилання.

**🎮 Керування**
- 🕹️ Пульт телевізора: **OK** показує статистику, **«Назад»** завершує показ, стрілки гортають фото.
- 👆 З телевізора можна керувати телефоном, екран якого на ньому показано: дотики, гортання та набір тексту.
- 🔔 Пауза та гортання сторінок зі сповіщення на телефоні.

**🔒 Приватно**
- 🔑 На новому телефоні чи комп’ютері треба один раз ввести код з екрана телевізора.
- 🏠 Екран і файли йдуть лише вашою локальною мережею. Без сервісів Google і без аналітики. У простої займає близько 6 МБ пам’яті.
- 🩹 У звітах про збої немає журналу, адрес та імен, а вимикаються вони одним перемикачем. [Докладніше](docs/crash-reports.md).

## Знімки екрана

<p align="center">
  <img src="https://altlinux.space/Luch/luch-site/raw/branch/main/static/img/luch-projector-poster.webp" width="720" alt="Ноутбук і проєктор показують те саме відео, у кутку статистика Luch">
</p>

## Документація

Документація поки що англійською.

- 🌐 [luch-stream.github.io](https://luch-stream.github.io/): як встановити Luch, як ним користуватися і як вбудувати його у свій застосунок
- 📦 [Встановлення на телевізор](docs/install.md) та [оновлення](docs/updates.md)
- 🧭 [Як користуватися](docs/usage.md): разом із luch-linux і з телефона на Android
- 🤖 [Версії Android](docs/android-versions.md) та [Android від 5.0 до 7.x](docs/older-android.md)
- ⚙️ [Як це влаштовано](docs/how-it-works.md)
- 🔊 [Звук](docs/audio.md)
- 🩹 [Звіти про збої](docs/crash-reports.md)
- 🛠️ [Збирання](docs/build.md)
- 📡 [Протокол](PROTOCOL.md): пошук у мережі, канал керування на JSON, формат медіа поверх UDP, апаратні можливості та тест декодерів, а також його [схеми](protocol/README.md)
- 🏪 [Google Play і служба спеціальних можливостей](docs/play-accessibility.md)
- 🇬🇧 [English version](README.md)
- 🇷🇺 [Русская версия](README.ru.md)

## Участь і подяки

Помилки та ідеї: [issues](https://github.com/Luch-stream/luch-android/issues). Дякуємо всім, хто допомагав:

<a href="https://github.com/Luch-stream/luch-android/graphs/contributors"><img src="https://contrib.rocks/image?repo=Luch-stream/luch-android" alt="Учасники"></a>

## Спільнота

- Чат: [Discord](https://discord.gg/RSQ4tMJY9W) · [чат у Telegram](https://t.me/luch_linux) · новини в [каналі Telegram](https://t.me/luch_stream)
- Питання та ідеї: [GitHub Discussions](https://github.com/orgs/Luch-stream/discussions)
- Подобається Luch? [Підтримайте його](https://toxblh.com/support/)

## Ліцензія

[GPL-3.0-or-later](LICENSE). Підхід до декодування з малою затримкою взято з
[moonlight-android](https://github.com/moonlight-stream/moonlight-android) (GPL-3.0).
