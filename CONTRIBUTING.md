# Contributing to Luch

Thank you for helping. Luch is GPL-3.0-or-later; what you contribute is under the same licence.

## How

1. For anything bigger than a small fix, open an issue first and say what you want to change and why. The repository is
   on GitHub (https://github.com/Luch-stream/luch-android) and mirrored on ALT Linux Space
   (https://altlinux.space/Luch/luch-android); either is fine for issues and pull requests.
2. Read [AGENTS.md](AGENTS.md): the layout, how to build and test, and what is easy to get wrong. It is written for
   people and coding agents alike.
3. Tests first: a test that fails without your change, then the change. A change to the wire protocol goes into
   luch-android's [PROTOCOL.md](https://github.com/Luch-stream/luch-android/blob/main/PROTOCOL.md) and its JSON Schemas
   before any code, and every feature gets a [parity scenario](https://luch-stream.github.io/integrate/parity/).
4. Build and test as [AGENTS.md](AGENTS.md#build-and-test) says (`cd android && ./gradlew assembleFdroidRelease`, the JVM tests, and the instrumented tests on an emulator with `ANDROID_SERIAL` set).
5. In the pull request, say what you tested and on which devices, and what you could not test.

Contributions written with the help of an AI coding agent are welcome. You are responsible for them as for your own
code: read every line, and test it for real. Never put real host names, IP addresses, user names, tokens or keys in
code, tests, docs, screenshots or logs.

## Parked work that needs hardware

Some Luch work is parked until someone with the device does it and verifies it live: game consoles as a source on a
receiver (Xbox, PlayStation, Switch), and features built but never checked on real TVs, GPUs and phones. See
https://luch-stream.github.io/integrate/needs-hardware/. Don't start it unless the person you work for has the
device; never claim it works without the live checks listed there.
