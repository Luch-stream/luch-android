# Building

JDK 17 and the Android SDK (platform 36, build-tools 36, with the NDK and CMake for the native audio code (Opus); `.forgejo/workflows/build.yml` names the exact versions):

```sh
cd android
./gradlew assembleFdroidRelease                    # unsigned, as F-Droid builds it (no self-update)
./gradlew assembleGithubRelease -PluchDebugSign    # signed with the debug key, for adb install
./gradlew assembleGithubDevRelease -PluchDev       # the same, as ru.toxblh.luch.dev beside a release (timing)
```

There are three builds: `github` (the APK on the Releases page, which updates itself), `fdroid` and `play` (the store
updates them; no self-update code or permission in them).

## Reports to the developers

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

## Test tools

The decoder benchmark clips in `android/app/src/main/assets/bench` are made by `tools/gen_bench.sh` (ffmpeg's test
pattern); `tools/testsend.py <tv ip>` sends a test pattern to a receiver without luch-linux.
